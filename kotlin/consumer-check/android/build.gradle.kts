// AGP's built-in Kotlin compiles with the Kotlin Gradle plugin on the build's classpath: the engine's metadata needs
// Kotlin 2.4, newer than the one AGP brings by itself.
buildscript {
    dependencies { classpath("org.jetbrains.kotlin:kotlin-gradle-plugin:2.4.21") }
}

plugins {
    id("com.android.application") version "9.4.1"
}

android {
    namespace = "consumer.android"
    // An SDK below the newest: the engine's AARs must not demand more than they use.
    compileSdk = 36

    defaultConfig {
        applicationId = "consumer.android"
        minSdk = 25
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    implementation("dev.edde746:mpv-engine-android:${providers.gradleProperty("mpvVersion").get()}")
}
