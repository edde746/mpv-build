// The desktop engine (Windows, Linux): libmpv over the JDK 25 FFM API plus the per-OS video hosts. jextract bindings
// for client.h/render.h/render_gl.h in src/main/java (regenerate with jextract/generate.sh); handwritten Win32 (mpv in
// a child window under Compose) and X11/GL (mpv's render API drawn by Skia) glue in src/main/kotlin. The app supplies
// libmpv itself (MpvNatives: an extracted libmpv-windows or libmpv-linux artifact).
plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.compose.multiplatform)
    alias(libs.plugins.kotlin.compose)
    `maven-publish`
}

kotlin { jvmToolchain(25) }

java { withSourcesJar() }

dependencies {
    api(project(":mpv-engine"))
    api(libs.compose.foundation)
    implementation(libs.kotlinx.coroutines.swing)
    testImplementation(kotlin("test-junit"))
}

publishing {
    publications {
        create<MavenPublication>("maven") { from(components["java"]) }
    }
}

// -- libmpv: tests --
// The engine (windowless, `vo=null`) and its mpv handle on a machine's libmpv: `:mpv-engine-jvm:libmpvTest -Pmpv.dir=<dir>`
// (or MPV_DIR) with an extracted libmpv-windows or libmpv-linux artifact, on Windows and on Linux desktops. Not in `test`:
// libmpv links system libraries a build machine may lack (vulkan-1.dll on Windows; VA-API, PipeWire and more on Linux).
// On Linux libmpv also needs the three Ubuntu libraries MpvNatives preloads, from the directory MPV_PRELOAD names. Each
// test's result and output show in the build's log: what a machine's mpv did there (its audio output, for one) is read
// from it.
val libmpvTestSources = sourceSets.create("libmpvTest")
kotlin.target.compilations.named("libmpvTest") { associateWith(kotlin.target.compilations.getByName("main")) }
dependencies { "libmpvTestImplementation"(kotlin("test-junit")) }
tasks.register<Test>("libmpvTest") {
    description = "Runs MpvCore and the engine against a machine's libmpv (-Pmpv.dir or MPV_DIR)."
    group = "verification"
    testClassesDirs = libmpvTestSources.output.classesDirs
    classpath = libmpvTestSources.runtimeClasspath
    val dir = providers.gradleProperty("mpv.dir").orElse(providers.environmentVariable("MPV_DIR"))
    doFirst { systemProperty("mpv.dir", dir.orNull ?: throw GradleException("pass -Pmpv.dir=<extracted libmpv artifact> or set MPV_DIR")) }
    providers.environmentVariable("MPV_PRELOAD").orNull?.let { systemProperty("mpv.preload", it) }
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    testLogging {
        showStandardStreams = true
        events("passed", "failed")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
}
