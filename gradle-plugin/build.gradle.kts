import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    `kotlin-dsl`
    `maven-publish`
}

group = "edde746"
version = "0.1.0-draft"

gradlePlugin {
    plugins {
        register("mpvArtifacts") {
            id = "edde746.mpv-artifacts"
            implementationClass = "com.edde746.mpv.artifacts.MpvArtifactsPlugin"
            displayName = "mpv-build artifacts"
            description = "Fetches the libmpv tarballs an mpv-build.lock.json pins, verified against their sha256."
        }
    }
}

// The oldest JVM Gradle 9 runs on.
java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}
kotlin { compilerOptions { jvmTarget = JvmTarget.JVM_17 } }

// `-PdraftRepo=<folder>` adds a Maven repository in that folder, `draft`, for builds that try a change before a release:
// `./gradlew publishAllPublicationsToDraftRepository -PdraftRepo=<folder>`.
publishing {
    repositories {
        providers.gradleProperty("draftRepo").orNull?.let { folder ->
            maven {
                name = "draft"
                url = uri(folder)
            }
        }
    }
}

dependencies {
    testImplementation(kotlin("test"))
}

tasks.test {
    useJUnitPlatform()
}
