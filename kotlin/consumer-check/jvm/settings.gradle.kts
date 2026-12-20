// A desktop app on the published desktop engine (run.sh): dev.edde746 from the staged repository only, but the window
// host the engine depends on (compose-dcomp), which comes from dev.edde746's Maven repository.
pluginManagement {
    repositories {
        mavenCentral()
        gradlePluginPortal()
    }
}

plugins {
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}

dependencyResolutionManagement {
    repositories {
        exclusiveContent {
            forRepository { maven { url = uri(providers.gradleProperty("stagingRepo").get()) } }
            filter { includeModuleByRegex("""dev\.edde746""", "(?!compose-dcomp-).*") }
        }
        exclusiveContent {
            forRepository { maven("https://maven.edde746.dev/") }
            filter {
                includeModule("dev.edde746", "compose-dcomp-host")
                includeModule("dev.edde746", "compose-dcomp-shims")
            }
        }
        mavenCentral()
        google()
    }
}

rootProject.name = "jvm"
