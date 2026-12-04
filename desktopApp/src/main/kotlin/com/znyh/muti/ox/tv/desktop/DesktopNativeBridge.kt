package com.znyh.muti.ox.tv.desktop

import android.app.ActivityThread
import com.googlecode.d2j.dex.Dex2jar
import com.googlecode.d2j.smali.Baksmali
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import okhttp3.OkHttpClient
import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes
import org.objectweb.asm.Type
import org.objectweb.asm.tree.ClassNode
import org.objectweb.asm.tree.FrameNode
import org.objectweb.asm.tree.InsnList
import org.objectweb.asm.tree.InsnNode
import org.objectweb.asm.tree.JumpInsnNode
import org.objectweb.asm.tree.LabelNode
import org.objectweb.asm.tree.LdcInsnNode
import org.objectweb.asm.tree.MethodInsnNode
import org.objectweb.asm.tree.TypeInsnNode
import java.io.File
import java.io.IOException
import java.net.URL
import java.net.URLClassLoader
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.HexFormat
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream

internal class DesktopNativeBridge(
    private val directory: File,
    parent: ClassLoader,
    network: DesktopNetwork,
) : AutoCloseable {
    private val worker = Executors.newSingleThreadExecutor { task ->
        Thread(task, "oxtv-android-jni").apply { isDaemon = true }
    }
    private val loader = BridgeLoader(parent, directory, this)
    private val runtimeLoaders = ConcurrentHashMap.newKeySet<URLClassLoader>()
    private val goProxy = DesktopGoProxy(network)
    private val facade by lazy { loader.loadClass("com.winbox.nativebridge.NativeBridgeMain") }
    private var temporaryWork: File? = null

    fun convert(source: File, target: File) {
        convertDex(source, target, copyAssets = true) { converted ->
            loader.loadClass("com.winbox.nativebridge.DexJarRepair").getMethod(
                "repair", File::class.java, File::class.java, String::class.java, String::class.java,
            ).invoke(null, source, converted, "", "")
            repairDexConstructors(converted)
        }
    }

    fun open(paths: List<File>, archive: File): URLClassLoader {
        check(System.getProperty("os.name").startsWith("Mac") && System.getProperty("os.arch") in setOf("aarch64", "arm64")) {
            "当前 Android JNI 兼容仅支持 Apple Silicon"
        }
        val prepared = directory.resolve("classes").apply { mkdirs() }
        val usesTemporaryJar = ZipFile(archive).use { it.getEntry("assets/ftyshinidie.guard") != null }
        val work = if (usesTemporaryJar) {
            // The guard deletes its read-only staging JAR after init succeeds.
            // An interrupted init can leave it behind and block the next run's write.
            Files.createTempDirectory("oxtv-fty-jni-").toFile().also { temporaryWork = it }
        } else directory.resolve("work").apply { mkdirs() }
        var result: URLClassLoader? = null
        try {
            val urls = paths.map { it.toURI().toURL() }.toTypedArray()
            URLClassLoader(urls, loader).use { temporary ->
                facade.getMethod("prepare", File::class.java, File::class.java, File::class.java, ClassLoader::class.java)
                    .invoke(null, archive, work, prepared, temporary)
            }
            val actual = URLClassLoader(arrayOf(prepared.toURI().toURL(), *urls), loader)
            result = actual
            facade.getMethod("rebind", File::class.java, File::class.java, ClassLoader::class.java)
                .invoke(null, archive, work, actual)
            return actual
        } catch (failure: Throwable) {
            result?.close()
            throw failure
        }
    }

    fun <T> run(action: () -> T): T {
        val pending = worker.submit<T>(action)
        return try {
            pending.get()
        } catch (failure: InterruptedException) {
            pending.cancel(true)
            throw failure
        } catch (failure: ExecutionException) {
            throw failure.cause ?: failure
        }
    }

    fun legacyProxy(params: Map<String, String>): Array<Any>? {
        for (runtime in runtimeLoaders) {
            val entry = try {
                runtime.loadClass("com.github.catvod.spider.ProxyOrigin")
            } catch (_: ClassNotFoundException) {
                continue
            }
            @Suppress("UNCHECKED_CAST")
            return entry.getMethod("proxy", Map::class.java).invoke(null, params) as? Array<Any>
        }
        return null
    }

    private fun runtimeArchive(file: File): List<File> {
        val digest = sha256(file.readBytes())
        val cache = directory.resolve("runtime-dex").apply { mkdirs() }
        val product = cache.resolve("$digest.v$DEX_CONVERSION_VERSION.jvm.jar")
        val payload = if (hasDex(file)) {
            synchronized(this) {
                if (!product.isFile) convert(file, product)
            }
            product
        } else file
        val overlay = facade.getMethod("patchRuntimeJar", File::class.java).invoke(null, payload) as File?
        return if (overlay?.isDirectory == true) listOf(overlay, payload) else listOf(payload)
    }

    override fun close() {
        try {
            run {
                val type = loader.loadClass("com.winbox.nativebridge.NativeBridge")
                for (name in listOf("payloadEmulator", "emulator")) {
                    val field = type.getDeclaredField(name).apply { isAccessible = true }
                    (field.get(null) as? AutoCloseable)?.close()
                    field.set(null, null)
                }
            }
        } finally {
            goProxy.close()
            worker.shutdownNow()
            runtimeLoaders.forEach { runCatching { it.close() } }
            runtimeLoaders.clear()
            temporaryWork?.deleteRecursively()
        }
    }

    private class BridgeLoader(parent: ClassLoader, val directory: File, val bridge: DesktopNativeBridge) :
        ClassLoader(parent) {
        override fun findClass(name: String): Class<*> {
            val bytes = bridgeClasses[name] ?: throw ClassNotFoundException(name)
            val reader = ClassReader(bytes)
            val repair = name == "com.winbox.nativebridge.DexJarRepair"
            val writer = ClassWriter(reader, 0)
            reader.accept(object : ClassVisitor(Opcodes.ASM9, writer) {
                override fun visitMethod(
                    access: Int, name: String, descriptor: String, signature: String?, exceptions: Array<out String>?,
                ): MethodVisitor? {
                    val method = super.visitMethod(access, name, descriptor, signature, exceptions)
                    if (repair && name == "baksmali" &&
                        descriptor == "(Ljava/io/File;Ljava/io/File;Ljava/lang/String;Ljava/lang/String;)Z"
                    ) {
                        // Keep the legacy repair algorithm, with in-process disassembly.
                        method.visitCode()
                        method.visitVarInsn(Opcodes.ALOAD, 0)
                        method.visitVarInsn(Opcodes.ALOAD, 1)
                        method.visitMethodInsn(Opcodes.INVOKESTATIC, Type.getInternalName(DesktopNativeBridge::class.java),
                            "disassemble", "(Ljava/io/File;Ljava/io/File;)Z", false)
                        method.visitInsn(Opcodes.IRETURN)
                        method.visitMaxs(2, 4)
                        method.visitEnd()
                        return null
                    }
                    return object : MethodVisitor(Opcodes.ASM9, method) {
                        override fun visitMethodInsn(opcode: Int, owner: String, name: String, descriptor: String, itf: Boolean) {
                            if (opcode == Opcodes.INVOKESTATIC && owner == "java/lang/System" && name == "getProperty") {
                                super.visitMethodInsn(opcode, Type.getInternalName(DesktopNativeBridge::class.java), name, descriptor, false)
                            } else if (opcode == Opcodes.INVOKESTATIC && owner == "com/winbox/nativebridge/NativeBridge" &&
                                name == "warnNullGuardResult" && descriptor == "(Ljava/lang/String;Ljava/lang/String;Ljava/lang/Object;)V"
                            ) {
                                super.visitMethodInsn(opcode, Type.getInternalName(DesktopNativeBridge::class.java),
                                    "requireNativeGuardResult", descriptor, false)
                            } else {
                                super.visitMethodInsn(opcode, owner, name, descriptor, itf)
                            }
                        }
                    }
                }
            }, 0)
            val adapted = writer.toByteArray()
            return defineClass(name, adapted, 0, adapted.size)
        }
    }

    companion object {
        private const val GO_PROXY_CLASS = "com.github.catvod.spider.GoProxy"
        private const val WEX_FILE_CLASS = "com.github.catvod.spider.merge.y0.e"
        private const val WEX_CONFIG_PROXY_CLASS = "com.github.catvod.spider.merge.f.c"
        private const val WEX_BACKUP_CLASS = "com.github.catvod.spider.merge.p0.c"
        private val caller = StackWalker.getInstance(StackWalker.Option.RETAIN_CLASS_REFERENCE)
        private val tracedHomeSite = ThreadLocal<String>()
        private val bridgeClasses by lazy {
            val source = checkNotNull(DesktopNativeBridge::class.java.getResourceAsStream("/compat/native-bridge.jar"))
            ZipInputStream(source).use { zip ->
                buildMap {
                    while (true) {
                        val entry = zip.nextEntry ?: break
                        if (entry.name.startsWith("com/winbox/nativebridge/") && entry.name.endsWith(".class")) {
                            put(entry.name.removeSuffix(".class").replace('/', '.'), zip.readBytes())
                        }
                    }
                }
            }
        }

        @JvmStatic fun getProperty(name: String): String? = bridgeProperty(name, null)
        @JvmStatic fun getProperty(name: String, fallback: String?): String? = bridgeProperty(name, fallback)

        @JvmStatic fun androidCipherTransformation(transformation: String): String =
            if (transformation.equals("AES/CBC/PKCS7Padding", ignoreCase = true)) "AES/CBC/PKCS5Padding" else transformation

        @JvmStatic fun requireNativeGuardResult(owner: String, method: String, result: Any?) {
            if (result != null || owner != "com/github/catvod/spider/DexNative") return
            when (method) {
                "getLoader" -> error("原生蜘蛛包初始化失败（DexNative.getLoader 未返回类加载器）")
                "getSpider" -> error("原生蜘蛛初始化失败（DexNative.getSpider 未返回蜘蛛实例）")
            }
        }

        @JvmStatic fun disassemble(source: File, output: File): Boolean {
            Baksmali.from(source).to(output.toPath())
            return true
        }

        internal fun <T> traceLegacyHome(api: String, action: () -> T): T {
            if (api != "csp_NanGua" && api != "csp_NewCz") return action()
            val previous = tracedHomeSite.get()
            tracedHomeSite.set(api)
            return try {
                action()
            } finally {
                if (previous == null) tracedHomeSite.remove() else tracedHomeSite.set(previous)
            }
        }

        @JvmStatic fun traceLegacyHttp(builder: OkHttpClient.Builder): OkHttpClient.Builder =
            builder.addInterceptor { chain ->
                val request = chain.request()
                val site = tracedHomeSite.get() ?: return@addInterceptor chain.proceed(request)
                val endpoint = "site=$site method=${request.method} host=${request.url.host}"
                try {
                    chain.proceed(request).also { response ->
                        val type = response.header("Content-Type")?.substringBefore(';') ?: "-"
                        println("[OXTV.SpiderHTTP] $endpoint status=${response.code} hostAfterRedirect=${response.request.url.host} type=$type")
                    }
                } catch (failure: IOException) {
                    println("[OXTV.SpiderHTTP] $endpoint error=${failure.javaClass.simpleName}")
                    throw failure
                }
            }

        @JvmStatic fun traceLegacyHomeFailure(failure: Throwable) {
            val site = tracedHomeSite.get() ?: return
            println("[OXTV.Home] caught site=$site method=homeContent error=${failure.javaClass.simpleName}")
        }

        @JvmStatic fun startGoProxy(owner: Class<*>, port: String) {
            val bridge = checkNotNull(findBridge(owner.classLoader)) { "Go 代理缺少 Desktop 蜘蛛上下文" }
            bridge.bridge.goProxy.start(port)
        }

        @JvmStatic fun checkGoProxyLibrary(file: File?) {
            check(file != null && file.isFile && file.length() > 0) { "Go 代理文件不存在或为空" }
        }

        @JvmStatic fun wexConfigUrl(): String =
            ActivityThread.currentApplication()?.spiderProxyUrl?.let { "$it?do=pan&action=config" }.orEmpty()

        @JvmStatic fun wexBackupUploadUrl(): String = ""

        @JvmStatic fun readWexSiteConfig(file: File): ByteArray {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            do {
                val contents = try {
                    file.readBytes()
                } catch (_: IOException) {
                    null
                }
                if (contents != null && runCatching {
                        Json.parseToJsonElement(contents.decodeToString()) is JsonObject
                    }.getOrDefault(false)
                ) return contents
                if (System.nanoTime() >= deadline) return byteArrayOf()
                Thread.sleep(50)
            } while (true)
        }

        internal fun adaptRuntimeClass(runtime: URLClassLoader, name: String): ByteArray? {
            if (name != GO_PROXY_CLASS && name != WEX_FILE_CLASS && name != WEX_CONFIG_PROXY_CLASS &&
                name != WEX_BACKUP_CLASS
            ) return null
            if (findBridge(runtime.parent) == null) return null
            return when (name) {
                GO_PROXY_CLASS -> goProxyAdapter(runtime)
                WEX_FILE_CLASS -> wexFileAdapter(runtime)
                WEX_CONFIG_PROXY_CLASS -> wexConfigProxyAdapter(runtime)
                else -> wexBackupAdapter(runtime)
            }
        }

        private fun wexBackupAdapter(runtime: URLClassLoader): ByteArray? {
            val resource = runtime.findResource(WEX_BACKUP_CLASS.replace('.', '/') + ".class") ?: return null
            val reader = resource.openStream().use(::ClassReader)
            val type = ClassNode().also { reader.accept(it, 0) }
            val webDav = type.methods.filter { method -> method.instructions.any {
                it is MethodInsnNode && it.owner.startsWith("com/thegrizzlylabs/sardineandroid/")
            } }
            if (webDav.isEmpty()) return null
            // The same guest class reads provider configuration and contains Android-only WebDAV backup methods.
            for (method in webDav) {
                method.instructions.clear()
                method.tryCatchBlocks.clear()
                method.localVariables?.clear()
                method.visibleLocalVariableAnnotations?.clear()
                method.invisibleLocalVariableAnnotations?.clear()
                val exception = "java/lang/UnsupportedOperationException"
                method.instructions.add(TypeInsnNode(Opcodes.NEW, exception))
                method.instructions.add(InsnNode(Opcodes.DUP))
                method.instructions.add(LdcInsnNode("Desktop 暂未支持蜘蛛 WebDAV 备份"))
                method.instructions.add(MethodInsnNode(Opcodes.INVOKESPECIAL, exception, "<init>", "(Ljava/lang/String;)V", false))
                method.instructions.add(InsnNode(Opcodes.ATHROW))
                method.maxStack = 3
            }
            return ClassWriter(reader, 0).also(type::accept).toByteArray()
        }

        private fun wexConfigProxyAdapter(runtime: URLClassLoader): ByteArray? {
            val resource = runtime.findResource(WEX_CONFIG_PROXY_CLASS.replace('.', '/') + ".class") ?: return null
            val reader = resource.openStream().use(::ClassReader)
            val type = ClassNode().also { reader.accept(it, 0) }
            var changed = false
            for (method in type.methods) {
                if (method.name == "i" && method.desc == "()[Ljava/lang/Object;") {
                    val registrationFirst = "'夸克注册':10,'夸克网盘':20"
                    val template = method.instructions.filterIsInstance<LdcInsnNode>()
                        .firstOrNull { (it.cst as? String)?.contains(registrationFirst) == true }
                    if (template != null) {
                        // The first card opens automatically. Show the login action before the registration QR.
                        template.cst = (template.cst as String).replace(registrationFirst, "'夸克注册':20,'夸克网盘':10")
                        changed = true
                    }
                }
                for (call in method.instructions.filterIsInstance<MethodInsnNode>()) {
                    if (call.opcode != Opcodes.INVOKESTATIC || call.owner != "com/github/catvod/spider/merge/z/a" ||
                        call.desc != "()Ljava/lang/String;"
                    ) continue
                    // The Android page starts its LAN upload server even when merely reading configuration status.
                    call.name = when (call.name) {
                        "g" -> "wexConfigUrl"
                        "m" -> "wexBackupUploadUrl"
                        else -> continue
                    }
                    call.owner = Type.getInternalName(DesktopNativeBridge::class.java)
                    changed = true
                }
            }
            return if (changed) ClassWriter(reader, 0).also(type::accept).toByteArray() else null
        }

        private fun wexFileAdapter(runtime: URLClassLoader): ByteArray? {
            val path = WEX_FILE_CLASS.replace('.', '/')
            val resource = runtime.findResource("$path.class") ?: return null
            val reader = resource.openStream().use(::ClassReader)
            val type = ClassNode().also { reader.accept(it, 0) }
            var changed = false
            for (method in type.methods) {
                val calls = method.instructions.filterIsInstance<MethodInsnNode>()
                if (method.name == "p" && method.desc == "(Ljava/io/File;)Ljava/io/File;" &&
                    method.instructions.any { it is LdcInsnNode && it.cst == "chmod 777 " }
                ) {
                    val chmod = calls.singleOrNull {
                        it.opcode == Opcodes.INVOKESTATIC && it.owner == path && it.name == "y" &&
                            it.desc == "(Ljava/lang/String;)V"
                    }
                        ?: continue
                    // The guest has already created the file and set owner write access.
                    method.instructions.set(chmod, InsnNode(Opcodes.POP))
                    changed = true
                }
                if (method.name == "J" && method.desc == "(Ljava/lang/String;)Ljava/util/List;" &&
                    method.instructions.any { it is LdcInsnNode && it.cst == "siteconfig" }
                ) {
                    val read = calls.singleOrNull {
                        it.opcode == Opcodes.INVOKESTATIC && it.owner == path && it.name == "r0" && it.desc == "(Ljava/io/File;)[B"
                    }
                        ?: continue
                    // Site initialization can reach this read while the package is still downloading the configuration.
                    read.owner = Type.getInternalName(DesktopNativeBridge::class.java)
                    read.name = "readWexSiteConfig"
                    changed = true
                }
            }
            if (!changed) return null
            return ClassWriter(reader, 0).also(type::accept).toByteArray()
        }

        private fun goProxyAdapter(runtime: URLClassLoader): ByteArray? {
            val path = GO_PROXY_CLASS.replace('.', '/')
            // Search the original JAR as well as the JNI overlay. Only substitute the Android native API.
            for (resource in runtime.findResources("$path.class").toList()) {
                val reader = resource.openStream().use(::ClassReader)
                val writer = ClassWriter(reader, 0)
                var replacedLoad = false
                var replacedStart = false
                reader.accept(object : ClassVisitor(Opcodes.ASM9, writer) {
                    override fun visitMethod(
                        access: Int, name: String, descriptor: String, signature: String?, exceptions: Array<out String>?,
                    ): MethodVisitor? {
                        val bridge = Type.getInternalName(DesktopNativeBridge::class.java)
                        val static = access and Opcodes.ACC_STATIC != 0
                        val load = static && name == "load" && descriptor == "(Ljava/io/File;)V"
                        val start = static && access and Opcodes.ACC_NATIVE != 0 && name == "startServer" &&
                            descriptor == "(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;ZLjava/lang/String;Ljava/lang/String;Ljava/lang/String;)V"
                        if (!load && !start) return super.visitMethod(access, name, descriptor, signature, exceptions)

                        val method = super.visitMethod(access and Opcodes.ACC_NATIVE.inv(), name, descriptor, signature, exceptions)
                        method.visitCode()
                        if (load) {
                            replacedLoad = true
                            method.visitVarInsn(Opcodes.ALOAD, 0)
                            method.visitMethodInsn(Opcodes.INVOKESTATIC, bridge, "checkGoProxyLibrary", descriptor, false)
                        } else {
                            replacedStart = true
                            method.visitLdcInsn(Type.getObjectType(path))
                            method.visitVarInsn(Opcodes.ALOAD, 1)
                            method.visitMethodInsn(Opcodes.INVOKESTATIC, bridge, "startGoProxy",
                                "(Ljava/lang/Class;Ljava/lang/String;)V", false)
                        }
                        method.visitInsn(Opcodes.RETURN)
                        method.visitMaxs(if (load) 1 else 2, if (load) 1 else 7)
                        method.visitEnd()
                        return null
                    }
                }, 0)
                if (replacedLoad && replacedStart) return writer.toByteArray()
            }
            return null
        }

        private fun bridgeProperty(name: String, fallback: String?): String? {
            val owner = caller.walk { frames ->
                frames.map { it.declaringClass.classLoader }.filter { it is BridgeLoader }.findFirst().orElse(null)
            } as? BridgeLoader
            return when (name) {
                "tvbox.d2j.cache" -> owner?.directory?.resolve("runtime-dex")?.absolutePath ?: fallback
                "tvbox.native.backend" -> "dynarmic"
                else -> System.getProperty(name) ?: fallback
            }
        }

        internal fun runtimePaths(dexPath: String, parent: ClassLoader?): Array<URL> {
            val loader = findBridge(parent)
            return dexPath.split(File.pathSeparator).filter(String::isNotBlank).flatMap { path ->
                val host = File(path).takeIf(File::isFile) ?: loader?.loadClass("com.winbox.nativebridge.PosixFile")
                    ?.getMethod("resolveHost", String::class.java)?.invoke(null, path) as? File
                val file = checkNotNull(host?.takeIf(File::isFile)) { "找不到蜘蛛运行时 DEX" }
                val jars = loader?.bridge?.runtimeArchive(file) ?: listOf(file.also {
                    require(!hasDex(it)) { "运行时 DEX 缺少对应的 Desktop 蜘蛛上下文" }
                })
                jars.map { it.toURI().toURL() }
            }.toTypedArray()
        }

        internal fun registerRuntimeLoader(runtime: URLClassLoader, parent: ClassLoader?) {
            val loader = findBridge(parent) ?: return
            loader.loadClass("com.winbox.nativebridge.NativeBridge")
                .getMethod("registerExtraLoader", ClassLoader::class.java).invoke(null, runtime)
            loader.bridge.runtimeLoaders += runtime
        }

        private fun findBridge(parent: ClassLoader?): BridgeLoader? =
            generateSequence(parent) { it.parent }.filterIsInstance<BridgeLoader>().firstOrNull()
    }
}

internal fun sha256(bytes: ByteArray): String =
    HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))

internal fun hasDex(input: File): Boolean =
    input.inputStream().use { it.readNBytes(4).contentEquals(byteArrayOf(100, 101, 120, 10)) } ||
        ZipFile(input).use { zip -> zip.entries().asSequence().any { it.name.matches(Regex("classes[0-9]*\\.dex")) } }

internal const val DEX_CONVERSION_VERSION = 5

internal fun convertDex(
    source: File, target: File, copyAssets: Boolean = false, repair: ((File) -> Unit)? = null,
) {
    storeSpiderFile(target) { temporary ->
        Dex2jar.from(source).computeFrames(true).skipExceptions(false).to(temporary.toPath())
        repair?.invoke(temporary)
        FileSystems.newFileSystem(temporary.toPath()).use { result ->
            val root = result.getPath("/")
            Files.walk(root).use { entries ->
                entries.filter { it.toString().endsWith(".class") }.toList()
            }.forEach(::adaptAndroidDexClass)
            if (copyAssets && source.inputStream().use { it.readNBytes(2).contentEquals(byteArrayOf(80, 75)) }) {
                ZipFile(source).use { zip ->
                    for (asset in zip.entries().asSequence().filter { !it.isDirectory && it.name.startsWith("assets/") }) {
                        val path = root.resolve(asset.name).normalize()
                        require(path.startsWith(result.getPath("/assets"))) { "蜘蛛资源路径越界" }
                        Files.createDirectories(path.parent)
                        zip.getInputStream(asset).use { Files.copy(it, path, StandardCopyOption.REPLACE_EXISTING) }
                    }
                }
            }
        }
    }
}

private fun adaptAndroidDexClass(path: Path) {
    val reader = Files.newInputStream(path).use(::ClassReader)
    val type = ClassNode().also { reader.accept(it, 0) }
    var changed = false
    val traceHttp = type.name == "com/github/catvod/spider/merge/WN"
    val traceHome = type.name == "com/github/catvod/spider/NanGua" ||
        type.name == "com/github/catvod/spider/NewCz"
    val bridge = Type.getInternalName(DesktopNativeBridge::class.java)
    for (method in type.methods) {
        if (type.name == "com/github/catvod/spider/ProxyOrigin" && method.name == "getan" && method.desc == "()V" &&
            method.access and Opcodes.ACC_STATIC != 0
        ) {
            val calls = method.instructions.filterIsInstance<MethodInsnNode>()
            val activity = calls.singleOrNull {
                it.opcode == Opcodes.INVOKESTATIC && it.owner == "com/github/catvod/spider/InitOrigin" &&
                    it.name == "getActivity" && it.desc == "()Landroid/app/Activity;"
            }
            if (activity != null && calls.any { it.owner == "android/view/Window" && it.name == "getDecorView" }) {
                val previous = generateSequence(activity.previous) { it.previous }
                    .firstOrNull { it is FrameNode || it.opcode >= 0 }
                // At this block's entry the getter only adds an Activity to the operand stack.
                if (previous == null || previous is FrameNode && previous.stack.isNullOrEmpty()) {
                    val hasActivity = LabelNode()
                    method.instructions.insert(activity, InsnList().apply {
                        add(InsnNode(Opcodes.DUP))
                        add(JumpInsnNode(Opcodes.IFNONNULL, hasActivity))
                        add(InsnNode(Opcodes.POP))
                        // Android's player controls and danmaku worker require a real window.
                        add(InsnNode(Opcodes.RETURN))
                        add(hasActivity)
                        add(FrameNode(Opcodes.F_SAME1, 0, null, 1, arrayOf("android/app/Activity")))
                    })
                    method.maxStack = maxOf(method.maxStack, 2)
                    changed = true
                }
            }
        }
        val calls = method.instructions.filterIsInstance<MethodInsnNode>().filter {
            it.opcode == Opcodes.INVOKEVIRTUAL && it.owner == "org/json/JSONObject" &&
                it.name == "getString" && it.desc == "(Ljava/lang/String;)Ljava/lang/String;"
        }
        for (call in calls) {
            // Match Android string coercion and retain get()'s missing-key error.
            call.name = "get"
            call.desc = "(Ljava/lang/String;)Ljava/lang/Object;"
            method.instructions.insert(call, MethodInsnNode(Opcodes.INVOKESTATIC,
                "java/lang/String", "valueOf", "(Ljava/lang/Object;)Ljava/lang/String;", false))
            changed = true
        }
        val cipherFactories = method.instructions.filterIsInstance<MethodInsnNode>().filter {
            it.opcode == Opcodes.INVOKESTATIC && it.owner == "javax/crypto/Cipher" &&
                it.name == "getInstance" && it.desc == "(Ljava/lang/String;)Ljavax/crypto/Cipher;"
        }
        for (factory in cipherFactories) {
            method.instructions.insertBefore(factory, MethodInsnNode(Opcodes.INVOKESTATIC, bridge,
                "androidCipherTransformation", "(Ljava/lang/String;)Ljava/lang/String;", false))
            changed = true
        }
        if (traceHttp) {
            val builders = method.instructions.filterIsInstance<MethodInsnNode>().filter {
                it.owner == "okhttp3/OkHttpClient\$Builder" && it.name == "build" && it.desc == "()Lokhttp3/OkHttpClient;"
            }
            for (build in builders) {
                method.instructions.insertBefore(build, MethodInsnNode(Opcodes.INVOKESTATIC, bridge, "traceLegacyHttp",
                    "(Lokhttp3/OkHttpClient\$Builder;)Lokhttp3/OkHttpClient\$Builder;", false))
                changed = true
            }
        }
        if (traceHome && method.name == "homeContent" && method.desc == "(Z)Ljava/lang/String;") {
            for (handler in method.tryCatchBlocks.map { it.handler }.distinct()) {
                val first = generateSequence(handler.next) { it.next }.firstOrNull { it.opcode >= 0 } ?: continue
                // Observe the throwable on entry while preserving the spider's original catch block.
                method.instructions.insertBefore(first, InsnNode(Opcodes.DUP))
                method.instructions.insertBefore(first, MethodInsnNode(Opcodes.INVOKESTATIC, bridge, "traceLegacyHomeFailure",
                    "(Ljava/lang/Throwable;)V", false))
                method.maxStack = maxOf(method.maxStack, 2)
                changed = true
            }
        }
    }
    if (changed) Files.write(path, ClassWriter(reader, 0).also(type::accept).toByteArray())
}

internal fun storeSpiderFile(target: File, write: (File) -> Unit) {
    val temporary = Files.createTempFile(target.parentFile.toPath(), "archive-", ".jar").toFile()
    try {
        write(temporary)
        Files.move(temporary.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    } finally {
        temporary.delete()
    }
}
