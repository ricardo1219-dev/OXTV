package dalvik.system

import com.znyh.muti.ox.tv.desktop.DesktopNativeBridge
import java.io.File
import java.net.URLClassLoader

open class BaseDexClassLoader(
    private val dexPath: String,
    optimizedDirectory: File?,
    librarySearchPath: String?,
    parent: ClassLoader?,
) : URLClassLoader(DesktopNativeBridge.runtimePaths(dexPath, parent), parent) {
    init {
        DesktopNativeBridge.registerRuntimeLoader(this, parent)
    }

    override fun findClass(name: String): Class<*> {
        DesktopNativeBridge.adaptRuntimeClass(this, name)?.let { return defineClass(name, it, 0, it.size) }
        return super.findClass(name)
    }

    constructor(dexPath: String, optimizedDirectory: String?, librarySearchPath: String?, parent: ClassLoader?) :
        this(dexPath, optimizedDirectory?.let(::File), librarySearchPath, parent)

    fun getDexPath(): String = dexPath
    fun isFunctional(): Boolean = getURLs().isNotEmpty()
    fun getUnsupportedPaths(): List<String> = emptyList()
}

class DexClassLoader : BaseDexClassLoader {
    constructor(dexPath: String, optimizedDirectory: String?, librarySearchPath: String?, parent: ClassLoader?) :
        super(dexPath, optimizedDirectory, librarySearchPath, parent)

    constructor(dexPath: String, optimizedDirectory: File?, librarySearchPath: String?, parent: ClassLoader?) :
        super(dexPath, optimizedDirectory, librarySearchPath, parent)
}

class PathClassLoader : BaseDexClassLoader {
    constructor(dexPath: String, parent: ClassLoader?) : super(dexPath, null as String?, null, parent)
    constructor(dexPath: String, librarySearchPath: String?, parent: ClassLoader?) :
        super(dexPath, null as String?, librarySearchPath, parent)
}
