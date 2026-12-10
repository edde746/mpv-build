plugins {
    alias(libs.plugins.kotlin.multiplatform) apply false
    alias(libs.plugins.kotlin.jvm) apply false
    alias(libs.plugins.kotlin.serialization) apply false
    alias(libs.plugins.kotlin.compose) apply false
    alias(libs.plugins.compose.multiplatform) apply false
    alias(libs.plugins.android.library) apply false
    alias(libs.plugins.android.kmp.library) apply false
}

// Every module publishes as edde746:<module> at gradle.properties' mpvEngine.version, beside the mpv-android AAR's
// coordinates. `./gradlew publishAllPublicationsToDraftRepository` writes them to the draft Maven repository beside
// this checkout (../../maven), which consumers' draft branches read.
subprojects {
    group = "edde746"
    version = providers.gradleProperty("mpvEngine.version").get()
    plugins.withId("maven-publish") {
        extensions.configure<PublishingExtension> {
            repositories {
                maven {
                    name = "draft"
                    url = uri(rootDir.resolve("../../maven"))
                }
            }
        }
    }
}
