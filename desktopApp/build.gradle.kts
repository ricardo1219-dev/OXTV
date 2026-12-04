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

val appleSilicon = System.getProperty("os.name").startsWith("Mac") &&
    System.getProperty("os.arch") in listOf("aarch64", "arm64")
val mediaMpMacRuntime = configurations.create("mediaMpMacRuntime") {
    isCanBeConsumed = false
    isTransitive = false
}
val ffmpegSourceName = "ffmpeg-8.0.4.tar.xz"
val ffmpegSourceSha256 = "4ac09a40b68b0d5328c195b264ed92021d821bfc26dfba80c3be25c47aec2e3a"
val ffmpegArchive = layout.buildDirectory.file("mpv/downloads/$ffmpegSourceName")
val mpvAudioFilters = layout.buildDirectory.dir("mpv/audio-filters")
val ffmpegCompiler = layout.projectDirectory.file("vendor/mpv/compile-mac-avfilter.sh")
val offlineBuild = gradle.startParameter.isOffline
val prepareMacMpvAudioFilters = tasks.register<Exec>("prepareMacMpvAudioFilters") {
    inputs.file(ffmpegCompiler)
    inputs.property("sourceSha256", ffmpegSourceSha256)
    outputs.dir(mpvAudioFilters)
    commandLine(
        "/bin/sh", ffmpegCompiler.asFile.path, ffmpegArchive.get().asFile.path, temporaryDir.path,
        mpvAudioFilters.get().asFile.path, offlineBuild.toString(), ffmpegSourceSha256,
        "https://ffmpeg.org/releases/$ffmpegSourceName",
    )
}
val edrNative = layout.buildDirectory.dir("mpv/edr")
val edrSources = layout.projectDirectory.dir("vendor/mpv")
val prepareMacMpvEdr = tasks.register<Exec>("prepareMacMpvEdr") {
    dependsOn(prepareMacMpvAudioFilters)
    inputs.files(
        edrSources.file("compile-mac-edr.sh"), edrSources.file("macos-edr.patch"),
        edrSources.file("macos_edr.h"), mediaMpMacRuntime,
    )
    outputs.dir(edrNative)
    commandLine(
        "/bin/sh", edrSources.file("compile-mac-edr.sh").asFile.path,
        layout.buildDirectory.dir("mpv/downloads").get().asFile.path, temporaryDir.path, edrNative.get().asFile.path,
        desktopJbr.get().metadata.installationPath.asFile.path, mediaMpMacRuntime.singleFile.path,
        ffmpegArchive.get().asFile.path, offlineBuild.toString(),
    )
}
val macMpvRuntime = tasks.register<Jar>("macMpvRuntime") {
    dependsOn(prepareMacMpvAudioFilters, prepareMacMpvEdr)
    archiveBaseName.set("oxtv-mpv-runtime-macos-arm64")
    from(zipTree(mediaMpMacRuntime.singleFile)) { exclude("libavfilter*.dylib", "libmediampv.dylib") }
    from(mpvAudioFilters)
    from(edrNative)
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
    runtimeOnly(libs.sqliteJdbc)
    implementation(libs.jsoup)
    implementation(libs.quickjs)
    implementation(libs.unidbg.android)
    runtimeOnly(libs.unidbg.dynarmic)
    runtimeOnly(libs.unidbg.unicorn2)
    implementation(libs.mediamp.mpv)
    if (appleSilicon) {
        add(mediaMpMacRuntime.name, libs.mediamp.mpvRuntimeMacosArm64)
        runtimeOnly(files(macMpvRuntime))
    } else {
        runtimeOnly(libs.mediamp.mpvRuntimeMacosArm64)
    }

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
        val pythonArchive = "cpython-3.14.10+20261201-aarch64-apple-darwin-install_only_stripped.tar.gz"
        bundleMacRuntime("Python", pythonArchive,
            "https://github.com/astral-sh/python-build-standalone/releases/download/20261201/" +
                pythonArchive.replace("+", "%2B"),
            "3106ec6408d5b9ebbb759ca09a1206e5191223d571af57de5fb34fe8c30fa703", "bin/python3")
        val nodeArchive = "node-v24.23.0-darwin-arm64.tar.xz"
        val nodeRoot = nodeArchive.removeSuffix(".tar.xz")
        bundleMacRuntime("Node", nodeArchive, "https://nodejs.org/dist/v24.23.0/$nodeArchive",
            "4826b81554389e505b393282725544a0dbf3604701d6a1f3701810632200c017",
            "bin/node", listOf("$nodeRoot/bin/node", "$nodeRoot/LICENSE"))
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

fun bundleMacRuntime(
    name: String, archiveName: String, url: String, sha256: String, executable: String,
    members: List<String> = emptyList(),
) {
    val component = name.lowercase()
    val download = layout.buildDirectory.file("$component/downloads/$archiveName")
    val runtime = layout.buildDirectory.dir("$component/runtime")
    val prepare = tasks.register("prepareMac$name") {
        inputs.properties(mapOf("url" to url, "sha256" to sha256, "members" to members))
        outputs.dir(runtime)
        doLast {
            val archive = download.get().asFile
            fun matches(file: File): Boolean = file.isFile && HexFormat.of().formatHex(
                MessageDigest.getInstance("SHA-256").digest(file.readBytes())
            ) == sha256

            if (!matches(archive)) {
                archive.parentFile.mkdirs()
                val pending = archive.resolveSibling("${archive.name}.part")
                check(ProcessBuilder("/usr/bin/curl", "--fail", "--silent", "--show-error", "--location",
                    "--proto", "=https", "--retry", "2", "--connect-timeout", "15", "--max-time", "180",
                    "--output", pending.path, url).inheritIO().start().waitFor() == 0) {
                    "无法下载 Apple Silicon $name 运行时"
                }
                check(matches(pending)) { "$name 归档 SHA-256 校验失败" }
                Files.move(pending.toPath(), archive.toPath(), REPLACE_EXISTING)
            }

            val stage = Files.createTempDirectory(temporaryDir.toPath(), "$component-").toFile()
            try {
                val extract = listOf("/usr/bin/tar", "-xf", archive.path, "-C", stage.path, "--strip-components", "1")
                check(ProcessBuilder(extract + members).inheritIO().start().waitFor() == 0) { "无法解包 $name" }
                check(stage.resolve(executable).canExecute()) { "$name 归档缺少可执行文件" }
                val target = runtime.get().asFile
                check(target.deleteRecursively()) { "无法清理旧的 $name 运行时" }
                Files.move(stage.toPath(), target.toPath())
            } finally {
                stage.deleteRecursively()
            }
        }
    }
    tasks.withType<AbstractJLinkTask>().configureEach {
        dependsOn(prepare)
        inputs.dir(runtime)
        doLast {
            val target = destinationDir.get().asFile.resolve("oxtv-$component")
            check(ProcessBuilder("/usr/bin/ditto", runtime.get().asFile.path, target.path)
                .inheritIO().start().waitFor() == 0) { "无法将 $name 复制到应用运行时" }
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
            packageName = "OXTV"
            packageVersion = "1.0.0"
            macOS {
                bundleID = "com.znyh.muti.ox.tv"
                iconFile.set(project.file("src/main/packaging/macos/OXTV.icns"))
            }
        }
    }
}
