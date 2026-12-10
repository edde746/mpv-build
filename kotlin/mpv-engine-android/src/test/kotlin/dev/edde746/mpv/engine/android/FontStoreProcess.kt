package dev.edde746.mpv.engine.android

import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

/**
 * Another process using a [FontStore] (another JVM on this test's classpath): it installs the bundled fonts of a
 * generation (one file, `a.ttf`, bytes 1 2 3) and a set linking them, prints the set's name, and lives until its
 * input closes.
 */
internal class FontStoreProcess private constructor(private val process: Process, val set: String) {
    /** Ends the process and waits for it. */
    fun end() {
        process.outputStream.close()
        check(process.waitFor(30, TimeUnit.SECONDS)) { "the font store process didn't end" }
        assertEquals(0, process.exitValue(), "the font store process's exit")
    }

    companion object {
        fun start(root: File, generation: String): FontStoreProcess {
            val classpath = listOf(FontStoreProcess::class.java, FontStore::class.java, Unit::class.java)
                .map { File(it.protectionDomain.codeSource.location.toURI()).path }
                .distinct()
                .joinToString(File.pathSeparator)
            val java = File(System.getProperty("java.home"), "bin/java").path
            val process = ProcessBuilder(java, "-cp", classpath, FontStoreProcess::class.java.name, root.path, generation).start()
            val set = process.inputStream.bufferedReader().readLine()
            if (set == null) {
                val error = process.errorStream.bufferedReader().readText()
                process.waitFor(30, TimeUnit.SECONDS)
                throw AssertionError("the font store process printed no set (classpath $classpath): $error")
            }
            return FontStoreProcess(process, set)
        }

        @JvmStatic
        fun main(args: Array<String>) {
            val store = FontStore(File(args[0])) { target, link -> Files.createSymbolicLink(link.toPath(), target.toPath()) }
            val bundled = store.bundled(args[1], listOf(FontSource("a.ttf") { byteArrayOf(1, 2, 3).inputStream() }))
            val set = store.fontSet(mapOf("a.ttf" to File(bundled, "a.ttf")))
            println(set.name)
            System.out.flush()
            while (System.`in`.read() >= 0) continue
        }
    }
}
