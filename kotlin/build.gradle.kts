import com.android.build.api.artifact.ScopedArtifact
import com.android.build.api.variant.LibraryAndroidComponentsExtension
import com.android.build.api.variant.ScopedArtifacts
import com.vanniktech.maven.publish.JavadocJar
import com.vanniktech.maven.publish.MavenPublishBaseExtension
import java.util.jar.JarFile
import kotlinx.validation.api.dump
import kotlinx.validation.api.filterOutNonPublic
import kotlinx.validation.api.loadApiFromJvmClasses
import org.jetbrains.kotlin.gradle.dsl.KotlinJvmProjectExtension
import org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension
import org.jetbrains.kotlin.gradle.dsl.abi.ExperimentalAbiValidation

buildscript {
    dependencies {
        // The JVM API reader of DumpAndroidAbi: the library Kotlin's own ABI validation grew from, and what it reads with.
        classpath(libs.binary.compatibility.validator)
        classpath(libs.kotlin.metadata.jvm)
        classpath(libs.asm.tree)
    }
}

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

/**
 * The public JVM API of an Android library's release classes ([jars] and [dirs]) into [dump], in the format of Kotlin's
 * ABI validation. It reads AGP's output because Kotlin's ABI validation doesn't see the classes of AGP's built-in
 * Kotlin.
 */
abstract class DumpAndroidAbi : DefaultTask() {
    @get:Classpath
    abstract val jars: ListProperty<RegularFile>

    @get:Classpath
    abstract val dirs: ListProperty<Directory>

    @get:OutputFile
    abstract val dump: RegularFileProperty

    @TaskAction
    fun write() {
        val fromJars = jars.get().flatMap { JarFile(it.asFile).use { jar -> jar.loadApiFromJvmClasses() } }
        val fromDirs = dirs.get().asSequence()
            .flatMap { dir -> dir.asFile.walk().filter { it.isFile && it.name.endsWith(".class") } }
            .map { it.readBytes().inputStream() }
            .loadApiFromJvmClasses()
        dump.get().asFile.writeText((fromJars + fromDirs).filterOutNonPublic().dump(StringBuilder()).toString())
    }
}

/** Fails unless [actual] (the code's API) equals [reference] (the committed dump). */
abstract class CheckAndroidAbi : DefaultTask() {
    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val actual: RegularFileProperty

    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val reference: ConfigurableFileCollection

    @TaskAction
    fun check() {
        val committed = reference.singleFile
        if (!committed.isFile) throw GradleException("No ABI dump $committed: run updateKotlinAbi and commit it")
        if (committed.readText() != actual.get().asFile.readText()) {
            throw GradleException(
                "The public API differs from $committed. A deliberate change: run updateKotlinAbi and commit the dump. " +
                    "Its API now:\n${actual.get().asFile.readText()}",
            )
        }
    }
}

// Every module publishes as dev.edde746:<module> at gradle.properties' mpvEngine.version, except mpv-android (at its
// pinned AAR's key) and mpv-subtitle-fonts (at mpvSubtitleFonts.version), which a release publishes only when the Maven
// repository lacks that version (published.sh).
// `./gradlew publishAllPublicationsToPagesRepository -PpagesRepo=<folder>` publishes every module into the Maven
// repository at <folder>, a checkout of edde746/maven (served at https://edde746.github.io/maven/), adding the version
// to each module's maven-metadata.xml there. The publish-kotlin workflow does that for a release, signed with the key
// ORG_GRADLE_PROJECT_signingInMemoryKey and ..._signingInMemoryKeyPassword hold (from the `release` environment).
// No javadoc jars: only Maven Central asks for them.
subprojects {
    group = "dev.edde746"
    version = providers.gradleProperty("mpvEngine.version").get()

    // Every archive a module publishes (jars, sources jars, AARs, klibs) carries the GPL's text and the
    // notice, under a folder of the module's own so a fat jar or an APK keeps every module's. The fonts are under the
    // SIL Open Font License instead, whose text lies beside them in their assets.
    val ofl = project.name == "mpv-subtitle-fonts"
    if (!ofl) {
        val licenses = files(rootProject.file("../LICENSE"), rootProject.file("NOTICE"))
        val licenseDir = "META-INF/licenses/${project.name}"
        tasks.withType<AbstractArchiveTask>().configureEach {
            from(licenses) { into(licenseDir) }
        }
    }

    // The public API's dump, api/ in each module: `./gradlew updateKotlinAbi` rewrites it after a deliberate change,
    // `check` fails while the code's API differs from it (checkKotlinAbi).
    for (id in listOf("org.jetbrains.kotlin.multiplatform", "org.jetbrains.kotlin.jvm")) {
        pluginManager.withPlugin(id) {
            @OptIn(ExperimentalAbiValidation::class)
            val check = when (val kotlin = extensions.getByName("kotlin")) {
                is KotlinMultiplatformExtension -> kotlin.abiValidation.checkTaskProvider
                is KotlinJvmProjectExtension -> kotlin.abiValidation.checkTaskProvider
                else -> throw GradleException("${project.path}: no ABI validation for ${kotlin::class}")
            }
            tasks.named("check") { dependsOn(check) }
        }
    }
    // An Android library: the same tasks and dump over its release classes.
    pluginManager.withPlugin("com.android.library") {
        val dump = tasks.register<DumpAndroidAbi>("dumpAndroidAbi") {
            dump.set(layout.buildDirectory.file("abi/${project.name}.api"))
        }
        extensions.configure<LibraryAndroidComponentsExtension> {
            onVariants(selector().withBuildType("release")) { variant ->
                variant.artifacts.forScope(ScopedArtifacts.Scope.PROJECT)
                    .use(dump)
                    .toGet(ScopedArtifact.CLASSES, DumpAndroidAbi::jars, DumpAndroidAbi::dirs)
            }
        }
        val committed = layout.projectDirectory.file("api/${project.name}.api")
        tasks.register<Copy>("updateKotlinAbi") {
            description = "Writes the public API's dump to api/."
            from(dump.flatMap { it.dump })
            into(layout.projectDirectory.dir("api"))
        }
        val check = tasks.register<CheckAndroidAbi>("checkKotlinAbi") {
            description = "Checks the public API against its dump in api/."
            group = "verification"
            actual.set(dump.flatMap { it.dump })
            reference.from(committed)
        }
        tasks.named("check") { dependsOn(check) }
    }

    // The modules on the full plugin (mpv-android publishes its AAR by hand on the base plugin): a module's own plugins
    // are applied before this one, so the plugin picks its platform from them now.
    plugins.withId("com.vanniktech.maven.publish") {
        extensions.configure<MavenPublishBaseExtension> {
            configureBasedOnAppliedPlugins(javadocJar = JavadocJar.None())
        }
    }
    plugins.withId("com.vanniktech.maven.publish.base") {
        // `./gradlew publishAllPublicationsToStagingRepository`: the publication as a release publishes it, in
        // build/staging-repo, for the consumer check (consumer-check/) before a release.
        extensions.configure<PublishingExtension> {
            repositories {
                maven {
                    name = "staging"
                    url = uri(rootProject.layout.buildDirectory.dir("staging-repo"))
                }
                providers.gradleProperty("pagesRepo").orNull?.let { pagesRepo ->
                    maven {
                        name = "pages"
                        url = uri(pagesRepo)
                    }
                }
            }
        }
        extensions.configure<MavenPublishBaseExtension> {
            // A release signs every file; without a key (publishToMavenLocal, a local build) nothing is.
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
                        if (ofl) {
                            name.set("OFL-1.1")
                            url.set("https://openfontlicense.org/open-font-license-official-text/")
                        } else {
                            name.set("GPL-3.0-only")
                            url.set("https://www.gnu.org/licenses/gpl-3.0.txt")
                        }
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
