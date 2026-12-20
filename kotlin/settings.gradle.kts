// The Kotlin mpv engine (docs/kotlin.md): the engine API and mpv's state machine every platform shares
// (mpv-engine-core, Kotlin Multiplatform), the desktop engine on libmpv over the JDK's FFM API (mpv-engine-desktop) and
// the Android engine on this repository's mpv-android library (mpv-engine-android) with its default subtitle fonts
// (mpv-subtitle-fonts).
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

// mpv-android's AAR as artifacts.json's android section pins it (the asset of one of this repository's GitHub releases,
// its key and its sha256). The build resolves it under the coordinates the :mpv-android project publishes it with,
// dev.edde746:mpv-android:<key>, from that release through an Ivy repository (no metadata, no authentication);
// :mpv-android checks its sha256 before publishing it. The key is the version: it moves whenever the pinned AAR does.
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
                    // The pinned file itself, whatever the version asked for: only one is ever resolved.
                    patternLayout { artifact(mpvAndroid.getValue("asset") as String) }
                    metadataSources { artifact() }
                }
            }
            filter { includeModule("dev.edde746", "mpv-android") }
        }
        // The desktop engine's window host (compose-dcomp) from dev.edde746's Maven repository.
        exclusiveContent {
            forRepository { maven("https://maven.edde746.dev/") }
            filter {
                includeModule("dev.edde746", "compose-dcomp-host")
                includeModule("dev.edde746", "compose-dcomp-shims")
            }
        }
    }
}

gradle.beforeProject {
    extensions.extraProperties["mpv.aar"] = "dev.edde746:mpv-android:${mpvAndroid.getValue("key")}@aar"
    extensions.extraProperties["mpv.aar.key"] = mpvAndroid.getValue("key")
    extensions.extraProperties["mpv.aar.asset"] = mpvAndroid.getValue("asset")
    extensions.extraProperties["mpv.aar.sha256"] = mpvAndroid.getValue("checksum")
}

rootProject.name = "mpv-kotlin"

include(":mpv-engine-core", ":mpv-engine-desktop", ":mpv-engine-android", ":mpv-android", ":mpv-subtitle-fonts")
