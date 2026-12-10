// The Kotlin mpv engine (docs/kotlin.md): the engine API and mpv's state machine every platform shares (mpv-engine,
// Kotlin Multiplatform), the desktop engine on libmpv over the JDK's FFM API (mpv-engine-jvm) and the Android engine on
// this repository's mpv-android library (mpv-engine-android).
pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

plugins {
    // Provisions the JDK toolchain a host lacks (25: the FFM API, final since 22).
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}

// mpv-android's AAR as artifacts.json's android section publishes it: its key is the version mpv-engine-android
// depends on, fetched from its GitHub release through an Ivy repository (no metadata, no authentication).
@Suppress("UNCHECKED_CAST")
val artifacts = groovy.json.JsonSlurper().parseText(providers.fileContents(layout.rootDirectory.file("../artifacts.json")).asText.get())
    as Map<String, Map<String, Map<String, Any>>>
@Suppress("UNCHECKED_CAST")
val android = artifacts.getValue("platforms").getValue("android")
@Suppress("UNCHECKED_CAST")
val mpvAndroid = (android.getValue("libraries") as Map<String, Map<String, Any>>).getValue("mpv-android")

dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
        exclusiveContent {
            forRepository {
                ivy {
                    name = "mpv-build"
                    url = uri(mpvAndroid["assetBase"] ?: android.getValue("assetBase"))
                    patternLayout { artifact("[artifact]-[revision].[ext]") }
                    metadataSources { artifact() }
                }
            }
            filter { includeModule("edde746", "mpv-android") }
        }
    }
}

gradle.beforeProject {
    extensions.extraProperties["mpv.aar"] = "edde746:mpv-android:${mpvAndroid.getValue("key")}@aar"
}

rootProject.name = "mpv-kotlin"

include(":mpv-engine", ":mpv-engine-jvm", ":mpv-engine-android")
