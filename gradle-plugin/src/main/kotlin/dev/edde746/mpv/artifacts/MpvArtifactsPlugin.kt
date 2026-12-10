package dev.edde746.mpv.artifacts

import groovy.json.JsonException
import groovy.json.JsonSlurper
import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.file.ArchiveOperations
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.FileSystemOperations
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.logging.Logger
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.TaskAction
import org.gradle.process.ExecOperations
import org.gradle.work.DisableCachingByDefault
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.net.URISyntaxException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.time.Duration
import javax.inject.Inject

/**
 * Fetches the prebuilt libmpv tarballs of one desktop group (`linux`, `windows`) of a consumer's `mpv-build.lock.json`,
 * formatVersion 2:
 * ```
 * {
 *   "formatVersion": 2,
 *   "artifacts": {
 *     "linux": {
 *       "assetBase": "https://github.com/edde746/mpv-build/releases/download/<release>",
 *       "assets": { "<variant>": { "asset": "<file name>", "checksum": "<sha256>", "assetBase": "<optional, else the group's>" } }
 *     },
 *     "apple": { "commit": "<40-char sha>" }
 *   }
 * }
 * ```
 * Only the named group is read, and `apple` when present; other groups (an `android` entry, say) are left alone.
 *
 * Apply it and name the group:
 * ```
 * plugins { id("dev.edde746.mpv-artifacts") version "<version>" }
 * mpvArtifacts { group.set("linux") }
 * ```
 * It registers `fetchMpv<Variant>` per variant in the lock (e.g. `fetchMpvX8664`) plus `fetchMpv` for all of
 * them. Each extracts into `build/mpv/<variant>/`. Downloads are verified against the lock's sha256 and cached in the
 * Gradle user home's `caches/mpv-artifacts/<sha256>/`, so worktrees and CI reuse them; concurrent builds may fetch the
 * same asset there, and builds pinning other bytes under the same file name never share a file ([fetchVerified]). The
 * lock is validated while the build is configured: a missing group, an empty or malformed
 * `assets`, a checksum that is not a sha256, an archive type the plugin can't extract, each fails the build naming the
 * lock's path. There is no unpinned fallback. `.tar.zst` assets (the linux group's) are extracted by the system `tar`,
 * which must read zstd (bsdtar, or GNU tar with `zstd` installed).
 *
 * Opt-in: with [MpvArtifactsExtension.applePinFile] set, each fetch also fails unless that file's one
 * `revision: <sha> # mpv-build pin` line (an XcodeGen `project.yml`'s MPVKit package, say) names the lock's apple
 * commit, so the Swift package and the lock stay on one mpv-build commit. The file is read only when a fetch runs,
 * never while the build is configured: a build without it (a container image that leaves the apps out) configures the
 * module without it. Unset, the apple entry is not needed.
 */
public class MpvArtifactsPlugin : Plugin<Project> {
    override fun apply(project: Project) {
        val ext = project.extensions.create("mpvArtifacts", MpvArtifactsExtension::class.java)
        ext.lockFile.convention(project.rootProject.layout.projectDirectory.file(LOCK_FILE))
        val aggregate = project.tasks.register("fetchMpv") {
            group = "mpv"
            description = "Fetches every pinned libmpv variant of this module's group."
        }
        project.afterEvaluate {
            val groupName = ext.group.orNull ?: throw GradleException("mpvArtifacts.group is not set in ${project.path}")
            val lockFile = ext.lockFile.get()
            val lockPath = lockFile.asFile.path
            // Read through Gradle's providers: a lock change then invalidates the configuration cache entry.
            val text = project.providers.fileContents(lockFile).asText.orNull
                ?: throw GradleException("Missing $lockPath")
            val lock = MpvLock.read(text, lockPath, groupName)
            val pinFile = ext.applePinFile.orNull
            for ((variant, asset) in lock.assets) {
                val task = project.tasks.register("fetchMpv${variant.taskSuffix()}", FetchMpvArtifact::class.java) {
                    this.group = "mpv"
                    description = "Fetches libmpv $groupName/$variant (${asset.name})."
                    url.set(asset.url)
                    sha256.set(asset.checksum)
                    assetName.set(asset.name)
                    outputDir.set(project.layout.buildDirectory.dir("mpv/$variant"))
                    cacheDir.set(project.gradle.gradleUserHomeDir.resolve("caches/mpv-artifacts"))
                    if (pinFile != null) {
                        appleCommit.set(lock.appleCommit ?: throw GradleException("$lockPath has no apple commit to check ${pinFile.asFile.path} against"))
                        applePins.set(project.providers.fileContents(pinFile).asText.map(MpvLock::applePins))
                        applePinPath.set(pinFile.asFile.path)
                        this.lockPath.set(lockPath)
                    }
                }
                aggregate.configure { dependsOn(task) }
            }
        }
    }

    private fun String.taskSuffix(): String =
        split('-', '_', '.').joinToString("") { part -> part.replaceFirstChar { it.uppercase() } }
}

/** mpv-build's lock file: its consumers keep it at their root. */
internal const val LOCK_FILE = "mpv-build.lock.json"

/** `mpvArtifacts { }`: which group of the lock this project fetches. */
public abstract class MpvArtifactsExtension {
    /** Lock group: `linux` or `windows`. Required. */
    public abstract val group: Property<String>

    /** The lock; the root project's `mpv-build.lock.json` unless set. */
    public abstract val lockFile: RegularFileProperty

    /** A file whose `revision: <sha> # mpv-build pin` line must name the lock's apple commit; unset, nothing is checked. */
    public abstract val applePinFile: RegularFileProperty
}

@DisableCachingByDefault(because = "Its downloads have a cache of their own")
internal abstract class FetchMpvArtifact @Inject constructor(
    private val archives: ArchiveOperations,
    private val files: FileSystemOperations,
    private val exec: ExecOperations,
) : DefaultTask() {
    @get:Input abstract val url: Property<String>
    @get:Input abstract val sha256: Property<String>
    @get:Input abstract val assetName: Property<String>

    @get:OutputDirectory abstract val outputDir: DirectoryProperty

    /** The lock's apple commit and the pins [applePinPath] holds (missing when the file is); unset without a pin file. */
    @get:Input @get:Optional abstract val appleCommit: Property<String>

    @get:Input @get:Optional abstract val applePins: ListProperty<String>

    @get:Internal abstract val applePinPath: Property<String>

    @get:Internal abstract val lockPath: Property<String>

    /** Where downloads are kept for every build of this Gradle user home, by checksum ([fetchVerified]). */
    @get:Internal abstract val cacheDir: Property<File>

    @TaskAction
    fun fetch() {
        applePinPath.orNull?.let { path ->
            MpvLock.checkApplePin(appleCommit.get(), applePins.orNull ?: throw GradleException("Missing $path"), path, lockPath.get())
        }
        // A path of this checksum alone: what it holds can't change to other bytes while this task extracts it.
        val archive = fetchVerified(url.get(), sha256.get(), cacheDir.get(), assetName.get(), logger)
        val out = outputDir.get().asFile
        files.delete { delete(out) }
        out.mkdirs()
        when (archiveType(archive.name)) {
            ArchiveType.ZIP -> files.copy { from(archives.zipTree(archive)); into(out) }
            ArchiveType.TAR_GZ -> files.copy { from(archives.tarTree(archives.gzip(archive))); into(out) }
            // zstd is not in the JDK; system tar (bsdtar, or GNU tar with zstd) detects it on extraction.
            ArchiveType.TAR -> exec.exec { commandLine("tar", "-xf", archive.absolutePath, "-C", out.absolutePath) }
            null -> throw GradleException("Unknown archive type: ${archive.name}")
        }
    }
}

internal enum class ArchiveType { ZIP, TAR_GZ, TAR }

/** How [name] is extracted, or null when it can't be. */
internal fun archiveType(name: String): ArchiveType? = when {
    name.endsWith(".zip") -> ArchiveType.ZIP
    name.endsWith(".tar.gz") || name.endsWith(".tgz") -> ArchiveType.TAR_GZ
    name.contains(".tar") -> ArchiveType.TAR
    else -> null
}

/**
 * Returns `<cacheDir>/<sha256>/<name>` holding [url]'s bytes, whose SHA-256 is [sha256], downloading them unless it
 * already does. The path is keyed by the checksum, so two consumers that pin different bytes under one file name never
 * share it, and a file there is only ever replaced by the same bytes: a caller can verify, return and extract it while
 * other builds fetch. Each download writes a temp file of its own beside the target, verifies it and moves it into place
 * atomically; a target another build moved in meanwhile is kept when valid (the temp is deleted) and replaced when not
 * (damaged on disk). Temp files of killed builds are deleted a day on. A download that sends nothing for [idleTimeout]
 * fails.
 */
internal fun fetchVerified(
    url: String,
    sha256: String,
    cacheDir: File,
    name: String,
    logger: Logger,
    idleTimeout: Duration = Duration.ofMinutes(1),
): File {
    val target = File(File(cacheDir, sha256), name)
    if (target.isFile && sha256(target) == sha256) return target
    val dir = Files.createDirectories(target.toPath().parent)
    val stale = System.currentTimeMillis() - Duration.ofDays(1).toMillis()
    cacheDir.listFiles(File::isDirectory)?.forEach { checksumDir ->
        checksumDir.listFiles { f -> f.name.endsWith(".part") && f.lastModified() < stale }?.forEach { it.delete() }
    }
    val tmp = Files.createTempFile(dir, "${target.name}.", ".part")
    try {
        logger.lifecycle("Downloading $url")
        // HttpClient has no timeout between the bytes of a body; this connection's read timeout is one.
        val connection = URI(url).toURL().openConnection() as HttpURLConnection
        connection.connectTimeout = Duration.ofSeconds(30).toMillis().toInt()
        connection.readTimeout = idleTimeout.toMillis().toInt()
        try {
            if (connection.responseCode != 200) throw GradleException("GET $url -> HTTP ${connection.responseCode}")
            connection.inputStream.use { input -> Files.newOutputStream(tmp).use { input.copyTo(it) } }
        } finally {
            connection.disconnect()
        }
        val actual = sha256(tmp.toFile())
        if (actual != sha256) throw GradleException("Checksum mismatch for ${target.name}: expected $sha256, got $actual")
        // Another build may have moved the same bytes in while this one downloaded.
        if (target.isFile && sha256(target) == sha256) return target
        try {
            Files.move(tmp, target.toPath(), StandardCopyOption.ATOMIC_MOVE)
        } catch (e: IOException) {
            // Windows refuses to replace a file another build has open, which only a build extracting it does: valid.
            if (!(target.isFile && sha256(target) == sha256)) throw e
        }
        return target
    } finally {
        Files.deleteIfExists(tmp)
    }
}

private fun sha256(file: File): String {
    val md = MessageDigest.getInstance("SHA-256")
    // NIO opens it shareable for deletion on Windows, so another build can still replace it while this one reads.
    Files.newInputStream(file.toPath()).use { input ->
        val buf = ByteArray(1 shl 16)
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            md.update(buf, 0, n)
        }
    }
    return md.digest().joinToString("") { "%02x".format(it) }
}

/** One group of a lock: [assets] by variant, and [appleCommit], the commit the Swift package pins, when the lock has an apple entry. */
internal data class MpvLock(val appleCommit: String?, val assets: Map<String, Asset>) {
    /** [url]: the asset's own `assetBase` (its publish run's release), else its group's, then `/` and [name]. */
    data class Asset(val name: String, val checksum: String, val url: String)

    companion object {
        private val PIN = Regex("""(?m)^\s*revision:\s*([0-9a-f]{40})\s*# mpv-build pin""")
        private val COMMIT = Regex("[0-9a-f]{40}")
        private val SHA256 = Regex("[0-9a-f]{64}")

        /** A file name of the release (no directory, nothing hidden) and a variant: both name files and tasks. */
        private val NAME = Regex("[A-Za-z0-9_+-][A-Za-z0-9._+-]*")

        /** The revisions of [text]'s `revision: <sha> # mpv-build pin` lines. */
        fun applePins(text: String): List<String> = PIN.findAll(text).map { it.groupValues[1] }.toList()

        /** Fails unless [pins], read from [pinFile], is one pin, [appleCommit] (the apple commit of the lock at [lockPath]). */
        fun checkApplePin(appleCommit: String, pins: List<String>, pinFile: String, lockPath: String) {
            if (pins != listOf(appleCommit)) {
                throw GradleException(
                    "$pinFile's mpv-build pin ${pins.ifEmpty { listOf("(none)") }.joinToString()} differs from " +
                        "$lockPath's apple commit $appleCommit",
                )
            }
        }

        /** [group] of the lock [text], read from [path] (which every error names), and its apple commit. */
        fun read(text: String, path: String, group: String): MpvLock {
            fun fail(message: String): Nothing = throw GradleException("$path: $message")
            fun Any?.obj(where: String): Map<*, *> = this as? Map<*, *> ?: fail("$where is not a JSON object")
            fun Map<*, *>.base(where: String): String? {
                val base = get("assetBase") ?: return null
                val message = "$where.assetBase is not an http(s) URL: $base"
                val uri = try {
                    URI(base as? String ?: fail(message))
                } catch (e: URISyntaxException) {
                    throw GradleException("$path: $message", e)
                }
                if (uri.scheme !in setOf("https", "http") || uri.host.isNullOrEmpty()) fail(message)
                return (base as String).trimEnd('/')
            }

            val root = try {
                JsonSlurper().parseText(text)
            } catch (e: JsonException) {
                throw GradleException("$path is not valid JSON: ${e.message}", e)
            }.obj("the lock")
            if (root["formatVersion"] != 2) fail("unsupported formatVersion ${root["formatVersion"]}; this plugin reads 2")
            val artifacts = root["artifacts"].obj("artifacts")
            val appleCommit = artifacts["apple"]?.let { apple ->
                val commit = apple.obj("artifacts.apple")["commit"]
                commit as? String ?: fail("artifacts.apple has no commit")
                if (!COMMIT.matches(commit)) fail("artifacts.apple.commit is not a 40-character commit sha: $commit")
                commit
            }
            val entry = (artifacts[group] ?: fail("no '$group' group (it has ${artifacts.keys.joinToString().ifEmpty { "none" }})"))
                .obj("artifacts.$group")
            val groupBase = entry.base("artifacts.$group")
            val assets = (entry["assets"] ?: fail("artifacts.$group has no assets")).obj("artifacts.$group.assets")
            if (assets.isEmpty()) fail("artifacts.$group.assets is empty")
            return MpvLock(appleCommit, assets.entries.associate { (variant, value) ->
                val where = "artifacts.$group.assets.$variant"
                if (!NAME.matches(variant as String)) fail("$where: '$variant' is not a variant name")
                val asset = value.obj(where)
                val name = asset["asset"] as? String ?: fail("$where has no asset")
                if (!NAME.matches(name)) fail("$where.asset is not a file name: $name")
                if (archiveType(name) == null) fail("$where.asset is not a .zip, .tar.gz, .tgz or .tar.* archive: $name")
                val checksum = asset["checksum"] as? String ?: fail("$where has no checksum")
                if (!SHA256.matches(checksum)) fail("$where.checksum is not a sha256 (64 lowercase hex digits): $checksum")
                val base = asset.base(where) ?: groupBase ?: fail("$where has no assetBase, and neither has artifacts.$group")
                variant to Asset(name, checksum, "$base/$name")
            })
        }
    }
}
