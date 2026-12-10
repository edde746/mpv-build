// A desktop app on the published desktop engine (run.sh): dev.edde746 from the staged repository only.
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
            filter { includeGroup("dev.edde746") }
        }
        mavenCentral()
        google()
    }
}

rootProject.name = "jvm"
