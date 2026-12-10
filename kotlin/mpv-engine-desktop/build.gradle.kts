// The desktop engine (Windows, Linux): libmpv over the JDK 25 FFM API plus the per-OS video hosts. jextract bindings
// for client.h/render.h/render_gl.h in src/main/java (regenerate with jextract/generate.sh); handwritten OS glue in
// src/main/kotlin. The app supplies libmpv itself (MpvNatives: an extracted libmpv-windows or libmpv-linux artifact).
import org.jetbrains.kotlin.gradle.dsl.abi.ExperimentalAbiValidation

plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.compose.multiplatform)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.maven.publish)
}

description = "The Windows and Linux mpv engine: libmpv over the JDK's FFM API, drawn under Compose."

kotlin {
    jvmToolchain(25)
    explicitApi()
    // Nothing under `.internal` is API: the jextract bindings are public Java classes only because the engine's
    // packages call them.
    @OptIn(ExperimentalAbiValidation::class)
    abiValidation {
        filters { exclude { byNames.add("dev.edde746.mpv.engine.jvm.internal.**") } }
    }
}

dependencies {
    api(project(":mpv-engine-core"))
    // The video hosts reach into Compose's Skiko layer (its canvas's native handle on Windows; on Linux Skiko's
    // SkiaSwingLayer render delegate and Compose's Swing rendering settings), whose internals change between releases:
    // the engine works with this Compose Multiplatform and no other.
    api(libs.compose.foundation) {
        version { strictly(libs.versions.compose.multiplatform.get()) }
    }
    implementation(libs.kotlinx.coroutines.swing)
    testImplementation(kotlin("test-junit"))
}

// The engines call native code: the JVM must allow it for the class path, as an app's must.
tasks.test { jvmArgs("--enable-native-access=ALL-UNNAMED") }

// -- libmpv: tests --
// The engine (windowless, `vo=null`) and its mpv handle on a machine's libmpv: `:mpv-engine-desktop:libmpvTest -Pmpv.dir=<dir>`
// (or MPV_DIR) with an extracted libmpv-windows or libmpv-linux artifact, on Windows and on Linux desktops (or a
// developer's libmpv on macOS, Homebrew's lib folder). Not in `test`: libmpv links system libraries a build machine may
// lack (vulkan-1.dll on Windows; VA-API, PipeWire and more on Linux). On Linux libmpv also needs the three Ubuntu
// libraries MpvNatives preloads, from the directory MPV_PRELOAD names. Each test's result and output show in the
// build's log: what a machine's mpv did there (its audio output, for one) is read from it.
val libmpvTestSources = sourceSets.create("libmpvTest")
kotlin.target.compilations.named("libmpvTest") { associateWith(kotlin.target.compilations.getByName("main")) }
dependencies { "libmpvTestImplementation"(kotlin("test-junit")) }
tasks.register<Test>("libmpvTest") {
    description = "Runs MpvCore and the engine against a machine's libmpv (-Pmpv.dir or MPV_DIR)."
    group = "verification"
    testClassesDirs = libmpvTestSources.output.classesDirs
    classpath = libmpvTestSources.runtimeClasspath
    val dir = providers.gradleProperty("mpv.dir").orElse(providers.environmentVariable("MPV_DIR"))
    doFirst {
        systemProperty("dev.edde746.mpv.dir", dir.orNull ?: throw GradleException("pass -Pmpv.dir=<extracted libmpv artifact> or set MPV_DIR"))
    }
    providers.environmentVariable("MPV_PRELOAD").orNull?.let { systemProperty("dev.edde746.mpv.preload", it) }
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    testLogging {
        showStandardStreams = true
        events("passed", "failed")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
}
