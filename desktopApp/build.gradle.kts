import org.jetbrains.compose.desktop.application.dsl.TargetFormat
import org.jetbrains.compose.desktop.application.tasks.AbstractJLinkTask
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import java.nio.file.Files
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.security.MessageDigest
import java.util.HexFormat

plugins {
    alias(libs.plugins.kotlinJvm)
    alias(libs.plugins.composeMultiplatform)
    alias(libs.plugins.composeCompiler)
}

val desktopJbr = javaToolchains.launcherFor {
    languageVersion = JavaLanguageVersion.of(25)
    vendor = JvmVendorSpec.JETBRAINS
}

kotlin {
    jvmToolchain {
        languageVersion.set(JavaLanguageVersion.of(25))
        vendor.set(JvmVendorSpec.JETBRAINS)
    }
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_21)
        freeCompilerArgs.add("-Xadd-modules=jcef")
    }
}

java {
    sourceCompatibility = JavaVersion.VERSION_21
    targetCompatibility = JavaVersion.VERSION_21
}

dependencies {
    implementation(project(":shared"))

    implementation(compose.desktop.currentOs)
    implementation(libs.compose.foundation)
    implementation(libs.compose.material3)
    implementation(libs.kotlinx.coroutinesSwing)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.okhttp)
    implementation(libs.okhttp.dnsoverhttps)
    implementation(libs.dexTranslator)
    implementation(libs.dexSmali)
    implementation(libs.asm.analysis)
    implementation(files("vendor/legacy-android/stubs.jar"))
    implementation(libs.gson)
    runtimeOnly(libs.json)
    implementation(libs.jsoup)
    implementation(libs.quickjs)
    implementation(libs.unidbg.android)
    runtimeOnly(libs.unidbg.dynarmic)
    runtimeOnly(libs.unidbg.unicorn2)
    implementation(libs.mediamp.mpv)
    runtimeOnly(libs.mediamp.mpvRuntimeMacosArm64)

    implementation(libs.compose.uiToolingPreview)
    testImplementation(libs.kotlin.test)
    testRuntimeOnly("org.slf4j:slf4j-simple:2.0.20")
}

val desktopJvmArgs = listOf(
    "--add-modules=jcef",
    "--enable-native-access=ALL-UNNAMED,jcef",
    // The JNI adapter reflects over streams returned by URLClassLoader.
    "--add-opens=java.base/sun.net.www.protocol.jar=ALL-UNNAMED",
)

tasks.withType<Test>().configureEach {
    jvmArgs(desktopJvmArgs)
}

tasks.withType<org.jetbrains.compose.reload.gradle.ComposeHotRun>().configureEach {
    jvmArgs(desktopJvmArgs)
}

if (providers.systemProperty("os.name").get().startsWith("Mac")) {
    if (providers.systemProperty("os.arch").get() == "aarch64") {
        val pythonRelease = "20261201"
        val pythonVersion = "3.14.10"
        val pythonArchive = "cpython-$pythonVersion+$pythonRelease-aarch64-apple-darwin-install_only_stripped.tar.gz"
        val pythonUrl = "https://github.com/astral-sh/python-build-standalone/releases/download/$pythonRelease/" +
            pythonArchive.replace("+", "%2B")
        val pythonSha256 = "3106ec6408d5b9ebbb759ca09a1206e5191223d571af57de5fb34fe8c30fa703"
        val pythonDownload = layout.buildDirectory.file("python/downloads/$pythonArchive")
        val pythonRuntime = layout.buildDirectory.dir("python/runtime")
        val prepareMacPython = tasks.register("prepareMacPython") {
            inputs.property("url", pythonUrl)
            inputs.property("sha256", pythonSha256)
            outputs.dir(pythonRuntime)
            doLast {
                val archive = pythonDownload.get().asFile
                fun checksumMatches(file: File): Boolean = file.isFile && HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(file.readBytes())
                ) == pythonSha256

                if (!checksumMatches(archive)) {
                    archive.parentFile.mkdirs()
                    val pending = archive.resolveSibling("${archive.name}.part")
                    check(ProcessBuilder("/usr/bin/curl", "--fail", "--silent", "--show-error", "--location",
                        "--proto", "=https", "--retry", "2", "--connect-timeout", "15", "--max-time", "180",
                        "--output", pending.path, pythonUrl).inheritIO().start().waitFor() == 0) {
                        "无法下载 Apple Silicon CPython $pythonVersion"
                    }
                    check(checksumMatches(pending)) { "CPython 归档 SHA-256 校验失败" }
                    Files.move(pending.toPath(), archive.toPath(), REPLACE_EXISTING)
                }

                val staged = Files.createTempDirectory(temporaryDir.toPath(), "python-").toFile()
                try {
                    check(ProcessBuilder("/usr/bin/tar", "-xzf", archive.path, "-C", staged.path,
                        "--strip-components", "1").inheritIO().start().waitFor() == 0) { "无法解包 CPython" }
                    check(staged.resolve("bin/python3").canExecute()) { "CPython 归档缺少可执行解释器" }
                    val runtime = pythonRuntime.get().asFile
                    check(runtime.deleteRecursively()) { "无法清理旧的内置 Python 运行时" }
                    Files.move(staged.toPath(), runtime.toPath())
                } finally {
                    staged.deleteRecursively()
                }
            }
        }
        tasks.withType<AbstractJLinkTask>().configureEach {
            dependsOn(prepareMacPython)
            inputs.dir(pythonRuntime)
            doLast {
                val bundledPython = destinationDir.get().asFile.resolve("oxtv-python")
                check(ProcessBuilder("/usr/bin/ditto", pythonRuntime.get().asFile.path, bundledPython.path)
                    .inheritIO().start().waitFor() == 0) { "无法将 CPython 复制到应用运行时" }
            }
        }
    }
    val cefFramework = desktopJbr.map {
        it.metadata.installationPath.dir("../Frameworks/cef_server.app").asFile.canonicalFile
    }
    tasks.withType<AbstractJLinkTask>().configureEach {
        inputs.dir(cefFramework)
        doLast {
            // jlink copies modules, while the macOS CEF framework sits next to the JDK Home.
            val target = destinationDir.get().asFile.resolve("cef_server.app")
            check(ProcessBuilder("/usr/bin/ditto", cefFramework.get().path, target.path)
                .inheritIO().start().waitFor() == 0) { "无法复制 JCEF macOS 框架" }
        }
    }
}

tasks.processResources {
    from("vendor/legacy-android/LICENSE") {
        into("META-INF/licenses")
        rename { "legacy-android-GPL-3.0.txt" }
    }
}

compose.desktop {
    application {
        mainClass = "com.znyh.muti.ox.tv.MainKt"
        javaHome = desktopJbr.get().metadata.installationPath.asFile.absolutePath
        jvmArgs += desktopJvmArgs

        nativeDistributions {
            modules("jcef", "jdk.httpserver", "java.net.http", "java.logging", "java.management", "java.sql",
                "java.xml", "jdk.zipfs", "jdk.unsupported")
            targetFormats(TargetFormat.Dmg, TargetFormat.Msi, TargetFormat.Deb)
            packageName = "com.znyh.muti.ox.tv"
            packageVersion = "1.0.0"
        }
    }
}
