// A Kotlin/Native program on the published engine API's klibs (run.sh, on a Mac): dev.edde746 from the staged
// repository only.
pluginManagement {
    repositories {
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
        mavenCentral()
    }
}

rootProject.name = "apple"
