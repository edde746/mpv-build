// The Android engine (MpvPlayerEngine, its Surfaces and views) on this repository's mpv-android library
// (com.edde746.mpv): the JNI glue and its Kotlin API, the playback helpers (GpuVoPolicy, MediaCodecQuery,
// GlCapabilities, MpvPlaceholderSurface, VideoRectPolicy), libmpv, FFmpeg and libc++_shared.so for every ABI, and the
// R8 rules for the names the native code resolves. It depends on the AAR artifacts.json publishes (settings.gradle.kts
// declares where Gradle fetches it and names it `mpv.aar`, at the AAR's key as its version). The default subtitle fonts
// come from mpv-subtitle-fonts (assets `mpv-engine/subtitle-fonts`, SIL OFL 1.1, its text beside them), a runtime
// dependency an app may exclude when it ships those assets itself.
plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.maven.publish)
}

description = "The Android mpv engine on mpv-build's mpv-android library."

android {
    namespace = "dev.edde746.mpv.engine.android"
    // The newest API the engine calls is 35 (the Surface's HDR headroom); mpv-android's AAR asks consumers for 36.
    compileSdk = 36

    defaultConfig {
        minSdk = 25
        aarMetadata { minCompileSdk = 36 }
        // Device tests against real libmpv (src/androidTest), on a connected device, with a media server whose sample
        // the `mediaUrl` instrumentation argument names.
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin {
    explicitApi()
}

dependencies {
    api(project(":mpv-engine-core"))
    implementation(project.extra["mpv.aar"] as String)
    implementation(project(":mpv-subtitle-fonts"))
    implementation(libs.kotlinx.coroutines.core)
    testImplementation(kotlin("test-junit"))
    testImplementation(libs.kotlinx.coroutines.test)
    androidTestImplementation(kotlin("test-junit"))
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.kotlinx.coroutines.core)
}
