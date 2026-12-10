// An Android app on the published Android engine (run.sh): dev.edde746 from the staged repository only, everything
// else from Maven Central and Google, as an app that uses the release gets it.
pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositories {
        exclusiveContent {
            forRepository { maven { url = uri(providers.gradleProperty("stagingRepo").get()) } }
            filter { includeGroup("dev.edde746") }
        }
        google()
        mavenCentral()
    }
}

rootProject.name = "android"
