import com.vanniktech.maven.publish.DeploymentValidation
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    `kotlin-dsl`
    id("com.vanniktech.maven.publish") version "0.37.0"
}

group = "dev.edde746"
version = "0.1.0"
description = "Fetches the libmpv tarballs an mpv-build.lock.json pins, verified against their sha256."

gradlePlugin {
    plugins {
        register("mpvArtifacts") {
            id = "dev.edde746.mpv-artifacts"
            implementationClass = "com.edde746.mpv.artifacts.MpvArtifactsPlugin"
            displayName = "mpv-build artifacts"
            description = project.description
        }
    }
}

// The oldest JVM Gradle 9 runs on.
java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}
kotlin { compilerOptions { jvmTarget = JvmTarget.JVM_17 } }

// Maven Central: `./gradlew publishToMavenCentral` uploads, signs and releases the plugin and its marker
// (dev.edde746.mpv-artifacts:dev.edde746.mpv-artifacts.gradle.plugin), with the credentials and the signing key in
// ORG_GRADLE_PROJECT_mavenCentralUsername, ..._mavenCentralPassword, ..._signingInMemoryKey and
// ..._signingInMemoryKeyPassword (the publish-gradle-plugin workflow sets them from the repository's secrets).
mavenPublishing {
    publishToMavenCentral(automaticRelease = true, validateDeployment = DeploymentValidation.PUBLISHED)
    // Central needs every file signed; without a key (publishToMavenLocal, a local build) nothing is.
    if (providers.gradleProperty("signingInMemoryKey").isPresent) {
        signAllPublications()
    }
    coordinates("dev.edde746", "mpv-artifacts-gradle-plugin", version.toString())
    pom {
        name = "mpv-artifacts-gradle-plugin"
        description = project.description
        url = "https://github.com/edde746/mpv-build"
        inceptionYear = "2026"
        licenses {
            license {
                name = "GPL-3.0"
                url = "https://www.gnu.org/licenses/gpl-3.0.txt"
                distribution = "repo"
            }
        }
        developers {
            developer {
                id = "edde746"
                name = "edde746"
                url = "https://github.com/edde746"
            }
        }
        scm {
            url = "https://github.com/edde746/mpv-build"
            connection = "scm:git:https://github.com/edde746/mpv-build.git"
            developerConnection = "scm:git:ssh://git@github.com/edde746/mpv-build.git"
        }
    }
}

dependencies {
    testImplementation(kotlin("test"))
}

tasks.test {
    useJUnitPlatform()
}
