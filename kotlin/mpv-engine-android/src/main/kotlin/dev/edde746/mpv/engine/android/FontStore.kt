package dev.edde746.mpv.engine.android

import android.system.Os
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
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
 * Every install holds the store's file lock (`store.lock`), across processes too. Each process using the store holds
 * a lock on its own marker in `live/` for its whole life and lists in it every directory it was given. The first call
 * of a process removes what no live process can use: directories no live marker lists (older generations, sets of
 * ended processes), the markers of ended processes, and scratch directories older than [SCRATCH_GRACE_MS] (a younger
 * one may be an install by a process outside the lock). Thread-safe. [link] makes a symbolic link to a target
 * (`android.system.Os`'s: `java.nio.file` needs API 26).
 */
internal class FontStore(
    private val root: File,
    private val link: (target: File, link: File) -> Unit = { target, link -> Os.symlink(target.path, link.path) },
) {
    /**
     * The bundled fonts' directory for [generation], copied from [sources] when it doesn't exist yet. Throws when
     * [sources] is empty: a directory without the fonts is no setup.
     */
    fun bundled(generation: String, sources: List<FontSource>): File {
        require(sources.isNotEmpty()) { "no bundled subtitle fonts to install" }
        val target = File(root, "bundled-${safe(generation)}")
        return locked { marker ->
            marker.use(target)
            pruneOnce(marker)
            if (!target.isDirectory) {
                install(target) { scratch ->
                    for (source in sources) source.open().use { input -> File(scratch, source.name).outputStream().use { input.copyTo(it) } }
                }
            }
            target
        }
    }

    /** A directory of links, named by each entry's key, to the files [links] gives. */
    fun fontSet(links: Map<String, File>): File {
        val listing = links.toSortedMap().entries.joinToString("\n") { (name, file) -> "$name\t${file.absolutePath}" }
        val digest = MessageDigest.getInstance("SHA-256").digest(listing.toByteArray())
        val target = File(root, "set-" + digest.take(12).joinToString("") { "%02x".format(it) })
        return locked { marker ->
            marker.use(target)
            if (!target.isDirectory) {
                install(target) { scratch ->
                    for ((name, file) in links) link(file.absoluteFile, File(scratch, name))
                }
            }
            target
        }
    }

    /**
     * Runs [action] holding the store: this process's lock, then the file lock other processes take. [action] gets
     * this process's marker for [root], made on the first call.
     */
    private fun <T> locked(action: (LiveMarker) -> T): T = synchronized(LOCK) {
        if (!root.isDirectory && !root.mkdirs() && !root.isDirectory) throw IOException("can't create $root")
        RandomAccessFile(File(root, LOCK_FILE), "rw").use { file ->
            file.channel.lock().use {
                val marker = MARKERS.getOrPut(root.absolutePath) { LiveMarker.create(File(root, LIVE_DIRECTORY)) }
                action(marker)
            }
        }
    }

    /** Fills a fresh scratch directory and renames it to [target]. */
    private fun install(target: File, fill: (File) -> Unit) {
        val scratch = File(root, "${target.name}.${UUID.randomUUID()}")
        if (!scratch.mkdir()) throw IOException("can't create $scratch")
        try {
            fill(scratch)
            if (!scratch.renameTo(target)) throw IOException("can't move $scratch to $target")
        } finally {
            if (scratch.exists()) scratch.deleteRecursively()
        }
    }

    /** The first call of this process: removes what no live process can use (see the class). Holding the store. */
    private fun pruneOnce(own: LiveMarker) {
        if (!PRUNED.add(root.absolutePath)) return
        val used = HashSet(own.used)
        for (marker in File(root, LIVE_DIRECTORY).listFiles().orEmpty()) {
            if (marker == own.file) continue
            val listed = LiveMarker.usedIfLive(marker)
            if (listed != null) used += listed else marker.delete()
        }
        val now = System.currentTimeMillis()
        for (entry in root.listFiles().orEmpty()) {
            val name = entry.name
            if (name == LOCK_FILE || name == LIVE_DIRECTORY || name in used) continue
            if (SCRATCH.matches(name) && now - entry.lastModified() < SCRATCH_GRACE_MS) continue
            entry.deleteRecursively()
        }
    }

    private fun safe(text: String) = text.replace(Regex("[^A-Za-z0-9._-]"), "_")

    /**
     * This process's marker in a store's `live/`: a file it holds locked while it lives, listing the store's directories
     * it was given, one name a line.
     */
    private class LiveMarker(val file: File, private val channel: FileChannel, @Suppress("unused") private val lock: FileLock) {
        val used = LinkedHashSet<String>()

        /** Lists [directory] as one this process uses. Holding the store. */
        fun use(directory: File) {
            if (!used.add(directory.name)) return
            channel.write(ByteBuffer.wrap("${directory.name}\n".toByteArray()), channel.size())
            channel.force(false)
        }

        companion object {
            fun create(directory: File): LiveMarker {
                if (!directory.isDirectory && !directory.mkdirs() && !directory.isDirectory) throw IOException("can't create $directory")
                val file = File(directory, UUID.randomUUID().toString())
                // Open for the process's life: the lock goes only with the process.
                val channel = RandomAccessFile(file, "rw").channel
                val lock = channel.tryLock() ?: throw IOException("can't lock $file")
                return LiveMarker(file, channel, lock)
            }

            /** What another process's [marker] lists while that process lives; null once it ended. */
            fun usedIfLive(marker: File): Set<String>? {
                RandomAccessFile(marker, "rw").use { file ->
                    val lock = file.channel.tryLock() ?: return marker.readLines().filter { it.isNotEmpty() }.toSet()
                    lock.release()
                    return null
                }
            }
        }
    }

    private companion object {
        const val LOCK_FILE = "store.lock"
        const val LIVE_DIRECTORY = "live"

        /**
         * How long a scratch directory is left alone: a store holding the lock never shows another its scratch, so an
         * older one is an ended install's.
         */
        const val SCRATCH_GRACE_MS = 10 * 60 * 1000L

        /** A scratch directory: its target's name, a dot and a UUID. */
        val SCRATCH = Regex(".+\\.[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")

        /** One lock for every store of the process: engines share their directories, and a file lock is per process. */
        val LOCK = Any()

        /** The roots this process has cleaned up; under [LOCK]. */
        val PRUNED = HashSet<String>()

        /** This process's marker per root; under [LOCK]. */
        val MARKERS = HashMap<String, LiveMarker>()
    }
}
