package dev.edde746.mpv.engine.android

import java.io.File
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/** Every engine of a process gets whole font files, and a set it reads never changes under it. */
class FontStoreTest {
    private val root = Files.createTempDirectory("fonts").toFile()

    @AfterTest
    fun cleanUp() {
        root.deleteRecursively()
    }

    private fun source(name: String, bytes: ByteArray) = FontSource(name) { bytes.inputStream() }

    /** A store linking as the device's does, through the JVM's own call (android.system.Os needs a device). */
    private fun store() = FontStore(root) { target, link -> Files.createSymbolicLink(link.toPath(), target.toPath()) }

    private val big = ByteArray(4 * 1024 * 1024) { it.toByte() }

    @Test
    fun concurrentEnginesInstallTheBundledFontsOnceAndWhole() {
        val threads = 8
        val start = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(threads)
        val results = (1..threads).map {
            pool.submit<File> {
                start.await()
                FontStore(root).bundled("1", listOf(source("a.ttf", big), source("b.ttf", byteArrayOf(1, 2, 3))))
            }
        }
        start.countDown()
        val dirs = results.map { it.get(30, TimeUnit.SECONDS) }.toSet()
        pool.shutdown()
        assertEquals(1, dirs.size)
        val dir = dirs.single()
        assertContentEquals(big, File(dir, "a.ttf").readBytes())
        assertEquals(setOf("a.ttf", "b.ttf"), dir.list()!!.toSet())
        // No scratch directory is left beside it: the store's lock and the live markers only.
        assertEquals(setOf(dir.name, "store.lock", "live"), root.list()!!.toSet())
    }

    /**
     * A process starting against a store another process uses (a second process of the app, here another JVM) keeps
     * the first one's directories; once the first one ended, the next process to start removes what it left.
     */
    @Test
    fun aStartingProcessKeepsWhatALiveOneUsesAndRemovesWhatAnEndedOneLeft() {
        val first = FontStoreProcess.start(root, "1")
        val firstSet = File(root, first.set)
        try {
            val mine = store().bundled("2", listOf(source("a.ttf", byteArrayOf(4, 5, 6))))
            assertTrue(firstSet.isDirectory, "the live process's set")
            assertTrue(File(root, "bundled-1").isDirectory, "the live process's fonts")
            assertContentEquals(byteArrayOf(1, 2, 3), File(firstSet, "a.ttf").readBytes())
            assertTrue(mine.isDirectory)
        } finally {
            first.end()
        }

        FontStoreProcess.start(root, "2").end()
        assertFalse(firstSet.exists(), "the ended process's set")
        assertFalse(File(root, "bundled-1").exists(), "the ended process's fonts")
        assertTrue(File(root, "bundled-2").isDirectory, "this live process's fonts")
        assertEquals(2, File(root, "live").list()!!.size, "the live markers: this process's and the last one's, ended")
    }

    /** The first call of a process removes an ended process's marker and directories and old scratch, not young scratch. */
    @Test
    fun theFirstCallRemovesWhatEndedProcessesLeftAndLeavesYoungScratch() {
        val live = File(root, "live").apply { mkdirs() }
        File(live, "ended").writeText("set-ended\n")
        File(root, "set-ended").mkdirs()
        val young = File(root, "set-new.${UUID.randomUUID()}").apply { mkdirs() }
        val old = File(root, "set-old.${UUID.randomUUID()}").apply {
            mkdirs()
            setLastModified(System.currentTimeMillis() - TimeUnit.HOURS.toMillis(1))
        }

        val bundled = FontStore(root).bundled("1", listOf(source("a.ttf", byteArrayOf(1))))
        assertFalse(File(live, "ended").exists())
        assertFalse(File(root, "set-ended").exists())
        assertFalse(old.exists())
        assertTrue(young.isDirectory)
        assertTrue(bundled.isDirectory)
    }

    @Test
    fun aNewGenerationInstallsChangedFontsOfTheSameSize() {
        val first = FontStore(root).bundled("1", listOf(source("a.ttf", byteArrayOf(1, 2, 3))))
        val second = FontStore(root).bundled("2", listOf(source("a.ttf", byteArrayOf(4, 5, 6))))
        assertNotEquals(first, second)
        assertContentEquals(byteArrayOf(4, 5, 6), File(second, "a.ttf").readBytes())
    }

    @Test
    fun noBundledFontsIsAnError() {
        assertFailsWith<IllegalArgumentException> { FontStore(root).bundled("1", emptyList()) }
    }

    @Test
    fun aSetLinksItsFilesAndIsSharedByEveryoneAskingForIt() {
        val bundled = FontStore(root).bundled("1", listOf(source("a.ttf", byteArrayOf(1, 2, 3))))
        val other = File(root.parentFile, "${root.name}-system.ttf").apply { writeBytes(byteArrayOf(9)) }
        try {
            val links = mapOf("bundled-a.ttf" to File(bundled, "a.ttf"), "system-0-x.ttf" to other)
            val set = store().fontSet(links)
            assertEquals(set, store().fontSet(links))
            assertContentEquals(byteArrayOf(9), File(set, "system-0-x.ttf").readBytes())
            assertTrue(Files.isSymbolicLink(File(set, "bundled-a.ttf").toPath()))
            // Another family is another directory: the first one's reader keeps its fonts.
            val alone = store().fontSet(mapOf("bundled-a.ttf" to File(bundled, "a.ttf")))
            assertNotEquals(set, alone)
            assertTrue(File(set, "system-0-x.ttf").exists())
        } finally {
            other.delete()
        }
    }
}
