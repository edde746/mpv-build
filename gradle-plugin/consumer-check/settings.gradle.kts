// A build that applies the published plugin (run.sh): the plugin and its marker from the staged repository only.
pluginManagement {
    repositories {
        exclusiveContent {
            forRepository { maven { url = uri(providers.gradleProperty("stagingRepo").get()) } }
            filter {
                includeGroup("dev.edde746")
                includeGroup("dev.edde746.mpv-artifacts")
            }
        }
        mavenCentral()
    }
    plugins {
        id("dev.edde746.mpv-artifacts") version providers.gradleProperty("pluginVersion").get()
    }
}

rootProject.name = "consumer-check"
