package com.edde746.mpv.engine.jvm

import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.assertFailsWith

class MpvNativesTest {
    /** A directory as an extracted artifact lays libmpv out, under each OS's file name (nothing is loaded here). */
    private fun artifact(): Path = Files.createTempDirectory("mpv").also { dir ->
        Files.createDirectories(dir.resolve("lib/x86_64-linux-gnu"))
        for (name in listOf("libmpv-2.dll", "lib/x86_64-linux-gnu/libmpv.so.2", "libmpv.2.dylib")) Files.createFile(dir.resolve(name))
    }

    /**
     * The process keeps the libmpv it chose: the same choice again is fine, another one fails loudly rather than
     * leaving engines on two libraries. (The selection is the process's: this is the test JVM's only one.)
     */
    @Test
    fun theProcessKeepsTheLibmpvItSelected() {
        val chosen = artifact()
        MpvNatives.select(chosen)
        MpvNatives.select(chosen)
        assertTrue(MpvNatives.library.startsWith(chosen.toAbsolutePath()), "${MpvNatives.library}")
        assertFailsWith<IllegalStateException> { MpvNatives.select(artifact()) }
        assertFailsWith<IllegalStateException> { MpvNatives.select(chosen, preload = chosen) }
    }

    @Test
    fun aDirectoryWithoutLibmpvFailsNamingIt() {
        val empty = Files.createTempDirectory("empty")
        val error = assertFailsWith<IllegalArgumentException> { MpvNatives.select(empty) }
        assert(empty.toAbsolutePath().toString() in error.message.orEmpty()) { error.message.orEmpty() }
    }
}
