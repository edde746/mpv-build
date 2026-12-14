import com.vanniktech.maven.publish.JavadocJar
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.dsl.abi.ExperimentalAbiValidation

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
            implementationClass = "dev.edde746.mpv.artifacts.MpvArtifactsPlugin"
            displayName = "mpv-build artifacts"
            description = project.description
        }
    }
}

// The oldest JVM Gradle 9 runs on, against its class library (-Xjdk-release), not the build JDK's.
java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}
tasks.withType<JavaCompile>().configureEach { options.release = 17 }
kotlin {
    explicitApi()
    compilerOptions {
        jvmTarget = JvmTarget.JVM_17
        freeCompilerArgs.add("-Xjdk-release=17")
    }
    // The public API's dump, api/: `./gradlew updateKotlinAbi` rewrites it, `check` fails when the API differs.
    @OptIn(ExperimentalAbiValidation::class)
    abiValidation {}
}
@OptIn(ExperimentalAbiValidation::class)
tasks.named("check") { dependsOn(kotlin.abiValidation.checkTaskProvider) }

// Every archive (the plugin's jar and its sources jar) carries the GPL's text and the notice.
tasks.withType<AbstractArchiveTask>().configureEach {
    from(files("../LICENSE", "NOTICE")) { into("META-INF/licenses/${project.name}") }
}

// `./gradlew publishAllPublicationsToStagingRepository`: the publication as a release publishes it, in
// build/staging-repo, for the consumer check (consumer-check/) before a release.
// `./gradlew publishAllPublicationsToPagesRepository -PpagesRepo=<folder>` publishes the plugin and its marker
// (dev.edde746.mpv-artifacts:dev.edde746.mpv-artifacts.gradle.plugin) into the Maven repository at <folder>, a checkout
// of edde746/maven (served at https://edde746.github.io/maven/), adding the version to their maven-metadata.xml there.
// The publish-gradle-plugin workflow does that for a release, signed with the key ORG_GRADLE_PROJECT_signingInMemoryKey
// and ..._signingInMemoryKeyPassword hold (from the `release` environment).
publishing {
    repositories {
        maven {
            name = "staging"
            url = uri(layout.buildDirectory.dir("staging-repo"))
        }
        providers.gradleProperty("pagesRepo").orNull?.let { pagesRepo ->
            maven {
                name = "pages"
                url = uri(pagesRepo)
            }
        }
    }
}

mavenPublishing {
    // No javadoc jar: only Maven Central asks for one.
    configureBasedOnAppliedPlugins(javadocJar = JavadocJar.None())
    // A release signs every file; without a key (publishToMavenLocal, a local build) nothing is.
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
                name = "GPL-3.0-only"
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
