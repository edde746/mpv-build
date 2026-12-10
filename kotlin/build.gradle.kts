import com.vanniktech.maven.publish.DeploymentValidation
import com.vanniktech.maven.publish.MavenPublishBaseExtension

plugins {
    alias(libs.plugins.kotlin.multiplatform) apply false
    alias(libs.plugins.kotlin.jvm) apply false
    alias(libs.plugins.kotlin.serialization) apply false
    alias(libs.plugins.kotlin.compose) apply false
    alias(libs.plugins.compose.multiplatform) apply false
    alias(libs.plugins.android.library) apply false
    alias(libs.plugins.android.kmp.library) apply false
    alias(libs.plugins.maven.publish) apply false
}

// Every module publishes as dev.edde746:<module> at gradle.properties' mpvEngine.version. Maven Central:
// `./gradlew publishToMavenCentral` uploads, signs and releases, with the credentials and the signing key in
// ORG_GRADLE_PROJECT_mavenCentralUsername, ..._mavenCentralPassword, ..._signingInMemoryKey and
// ..._signingInMemoryKeyPassword (the publish-kotlin workflow sets them from the repository's secrets).
subprojects {
    group = "dev.edde746"
    version = providers.gradleProperty("mpvEngine.version").get()
    plugins.withId("com.vanniktech.maven.publish") {
        extensions.configure<MavenPublishBaseExtension> {
            publishToMavenCentral(automaticRelease = true, validateDeployment = DeploymentValidation.PUBLISHED)
            // Central needs every file signed; without a key (publishToMavenLocal, a local build) nothing is.
            if (providers.gradleProperty("signingInMemoryKey").isPresent) {
                signAllPublications()
            }
            pom {
                name.set(project.name)
                description.set(provider { project.description })
                url.set("https://github.com/edde746/mpv-build")
                inceptionYear.set("2026")
                licenses {
                    license {
                        name.set("GPL-3.0")
                        url.set("https://www.gnu.org/licenses/gpl-3.0.txt")
                        distribution.set("repo")
                    }
                }
                developers {
                    developer {
                        id.set("edde746")
                        name.set("edde746")
                        url.set("https://github.com/edde746")
                    }
                }
                scm {
                    url.set("https://github.com/edde746/mpv-build")
                    connection.set("scm:git:https://github.com/edde746/mpv-build.git")
                    developerConnection.set("scm:git:ssh://git@github.com/edde746/mpv-build.git")
                }
            }
        }
    }
}
