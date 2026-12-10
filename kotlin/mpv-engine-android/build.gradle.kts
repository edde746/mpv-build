// The Android engine (MpvPlayerEngine, its Surfaces and views) on this repository's mpv-android library
// (com.edde746.mpv): the JNI glue and its Kotlin API, the playback helpers (GpuVoPolicy, MediaCodecQuery,
// GlCapabilities, MpvPlaceholderSurface, VideoRectPolicy), libmpv, FFmpeg and libc++_shared.so for every ABI, and the
// R8 rules for the names the native code resolves. It depends on the AAR artifacts.json publishes (settings.gradle.kts
// declares where Gradle fetches it and names it `mpv.aar`).
plugins {
    alias(libs.plugins.android.library)
    `maven-publish`
}

android {
    namespace = "com.edde746.mpv.engine.android"
    compileSdk = 37

    defaultConfig {
        minSdk = 26
        // Device tests against real libmpv (src/androidTest), on a connected device, with a media server whose sample
        // the `mediaUrl` instrumentation argument names.
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    publishing {
        singleVariant("release") { withSourcesJar() }
    }
}

dependencies {
    api(project(":mpv-engine"))
    implementation(project.extra["mpv.aar"] as String)
    testImplementation(kotlin("test-junit"))
    androidTestImplementation(kotlin("test-junit"))
    androidTestImplementation(libs.androidx.test.runner)
}

publishing {
    publications {
        create<MavenPublication>("release") {
            afterEvaluate { from(components["release"]) }
        }
    }
}
