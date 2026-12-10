package dev.edde746.mpv.engine.android

import android.system.Os
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import java.util.UUID

/** A font file to install: its [name] and its bytes ([open]). */
internal class FontSource(val name: String, val open: () -> InputStream)

/**
 * mpv's subtitle font directories under [root], shared by every engine of the process and safe across processes:
 * - The bundled fonts are copied once per [bundled] generation (a key that changes whenever their content may have, the
 *   app's install time) into `bundled-<generation>`, built in a scratch directory and renamed into place, so a directory
 *   that exists is whole.
 * - Each set of fonts mpv is given ([fontSet]) is a directory of links named by the hash of what it links to, built
 *   the same way: two engines asking for the same set share it, and a set never changes under an engine that reads it.
 *
 * The first call of a process removes what an earlier one left (older generations, sets, scratch directories).
 * Thread-safe. [link] makes a symbolic link to a target (`android.system.Os`'s: `java.nio.file` needs API 26).
 */
internal class FontStore(
    private val root: File,
    private val link: (target: File, link: File) -> Unit = { target, link -> Os.symlink(target.path, link.path) },
) {
    /**
     * The bundled fonts' directory for [generation], copied from [sources] when it doesn't exist yet. Throws when
     * [sources] is empty: a directory without the fonts is no setup.
     */
    fun bundled(generation: String, sources: List<FontSource>): File = synchronized(LOCK) {
        require(sources.isNotEmpty()) { "no bundled subtitle fonts to install" }
        val target = File(root, "bundled-${safe(generation)}")
        pruneOnce(keep = target)
        if (target.isDirectory) return target
        install(target) { scratch ->
            for (source in sources) source.open().use { input -> File(scratch, source.name).outputStream().use { input.copyTo(it) } }
        }
    }

    /** A directory of links, named by each entry's key, to the files [links] gives. */
    fun fontSet(links: Map<String, File>): File = synchronized(LOCK) {
        val listing = links.toSortedMap().entries.joinToString("\n") { (name, file) -> "$name\t${file.absolutePath}" }
        val digest = MessageDigest.getInstance("SHA-256").digest(listing.toByteArray())
        val target = File(root, "set-" + digest.take(12).joinToString("") { "%02x".format(it) })
        if (target.isDirectory) return target
        install(target) { scratch ->
            for ((name, file) in links) link(file.absoluteFile, File(scratch, name))
        }
    }

    /** Fills a fresh scratch directory and renames it to [target]; another process's finished one wins a race. */
    private fun install(target: File, fill: (File) -> Unit): File {
        if (!root.isDirectory && !root.mkdirs()) throw IOException("can't create $root")
        val scratch = File(root, "${target.name}.${UUID.randomUUID()}")
        if (!scratch.mkdir()) throw IOException("can't create $scratch")
        try {
            fill(scratch)
            if (!scratch.renameTo(target) && !target.isDirectory) throw IOException("can't move $scratch to $target")
        } finally {
            if (scratch.exists()) scratch.deleteRecursively()
        }
        return target
    }

    private fun pruneOnce(keep: File) {
        if (!PRUNED.add(root.absolutePath)) return
        for (entry in root.listFiles().orEmpty()) {
            if (entry != keep) entry.deleteRecursively()
        }
    }

    private fun safe(text: String) = text.replace(Regex("[^A-Za-z0-9._-]"), "_")

    private companion object {
        /** One lock for every store: engines share their directories. */
        val LOCK = Any()

        /** The roots this process has cleaned up; under [LOCK]. */
        val PRUNED = HashSet<String>()
    }
}
