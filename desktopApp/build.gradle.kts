import org.jetbrains.compose.desktop.application.dsl.TargetFormat
import org.jetbrains.compose.desktop.application.tasks.AbstractJLinkTask
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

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
    runtimeOnly(libs.jsoup)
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
