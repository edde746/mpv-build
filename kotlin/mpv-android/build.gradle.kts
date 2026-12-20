// dev.edde746:mpv-android: the mpv-android AAR artifacts.json pins (platforms/android/lib, built by the publish
// workflow: the JNI glue and its Kotlin API, libmpv, FFmpeg and libc++_shared.so for every ABI, the licence texts of
// each under assets/licenses/), republished unchanged so mpv-engine-android's consumers resolve it from the same Maven
// repository. Its version is the AAR's key in artifacts.json, not mpvEngine.version: an engine release whose pin didn't
// move publishes nothing new here (published.sh).
// The bytes are the ones the settings' Ivy repository resolves from the pinned GitHub release, checked against
// artifacts.json's sha256 before anything publishes them. Its sources jar is platforms/android/lib/src/main, which the
// release workflow proves is what the pinned AAR was built from (`scripts/keys.py verify --platform-group android`).
import java.security.MessageDigest

plugins {
    base
    id("com.vanniktech.maven.publish.base")
}

description = "The native runtime of dev.edde746:mpv-engine-android: libmpv, FFmpeg and their JNI glue for every " +
    "Android ABI. No public API: apps use mpv-engine-android, and these classes may change in any release."

// Not the dev.edde746 group the publication has: this project resolves dev.edde746:mpv-android, which Gradle would take
// for this project itself under the same coordinates.
group = "dev.edde746.build"
version = project.extra["mpv.aar.key"] as String

val pinned = configurations.create("pinnedAar") {
    isCanBeConsumed = false
    isTransitive = false
}
dependencies { pinned(project.extra["mpv.aar"] as String) }

/** Copies the resolved [aar] to [output] when its sha256 is [sha256], else fails. */
abstract class VerifyAar : DefaultTask() {
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val aar: ConfigurableFileCollection

    @get:Input
    abstract val sha256: Property<String>

    @get:Input
    abstract val asset: Property<String>

    @get:OutputFile
    abstract val output: RegularFileProperty

    @TaskAction
    fun verify() {
        val file = aar.singleFile
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(1 shl 16)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                digest.update(buffer, 0, n)
            }
        }
        val actual = digest.digest().joinToString("") { "%02x".format(it) }
        if (actual != sha256.get()) {
            throw GradleException("${asset.get()}: sha256 $actual, but artifacts.json pins ${sha256.get()}")
        }
        file.copyTo(output.get().asFile, overwrite = true)
    }
}

val verifyAar = tasks.register<VerifyAar>("verifyAar") {
    description = "Checks the pinned mpv-android AAR against artifacts.json's sha256."
    group = "verification"
    aar.from(pinned)
    sha256.set(project.extra["mpv.aar.sha256"] as String)
    asset.set(project.extra["mpv.aar.asset"] as String)
    output.set(layout.buildDirectory.file("aar/mpv-android-$version.aar"))
}
tasks.named("assemble") { dependsOn(verifyAar) }

val sourcesJar = tasks.register<Jar>("sourcesJar") {
    archiveClassifier.set("sources")
    from(rootProject.file("../platforms/android/lib/src/main"))
}

publishing {
    publications.register<MavenPublication>("maven") {
        groupId = "dev.edde746"
        artifactId = "mpv-android"
        artifact(verifyAar.flatMap { it.output }) { extension = "aar" }
        artifact(sourcesJar)
        pom {
            packaging = "aar"
            // Its Kotlin API needs the standard library; the AAR names nothing else.
            withXml {
                asNode().appendNode("dependencies").appendNode("dependency").apply {
                    appendNode("groupId", "org.jetbrains.kotlin")
                    appendNode("artifactId", "kotlin-stdlib")
                    appendNode("version", libs.versions.kotlin.get())
                    appendNode("scope", "compile")
                }
            }
        }
    }
}
