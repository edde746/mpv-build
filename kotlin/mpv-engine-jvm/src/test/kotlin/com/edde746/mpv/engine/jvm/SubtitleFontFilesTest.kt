package com.edde746.mpv.engine.jvm

import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals

class SubtitleFontFilesTest {
    private fun names(dir: Path) = Files.list(dir).use { files -> files.map { it.fileName.toString() }.sorted().toList() }

    /** An app's fonts, as files (a jar's resources come as URLs the same way). */
    private val sources = Files.createTempDirectory("app-fonts")
    private val fonts = mapOf("regular.ttf" to "a regular face", "hangul.ttf" to "a hangul face").mapValues { (name, text) ->
        sources.resolve(name).also { Files.writeString(it, text) }.toUri().toURL()
    }

    @Test
    fun theFontsAreWrittenAtTheirLengthAndNothingElseStays() {
        val dir = Files.createTempDirectory("fonts")
        Files.writeString(dir.resolve("hangul.ttf"), "cut short")
        Files.writeString(dir.resolve("old.ttf"), "stale")
        Files.writeString(dir.resolve("regular.ttf.partial"), "a write that died")

        SubtitleFontFiles.write(dir, fonts)

        assertEquals(listOf("hangul.ttf", "regular.ttf"), names(dir))
        assertEquals("a hangul face", Files.readString(dir.resolve("hangul.ttf")))
        assertEquals("a regular face", Files.readString(dir.resolve("regular.ttf")))
    }

    @Test
    fun theImportedFontsAreCopiedInAndGoOnceDeleted() {
        val dir = Files.createTempDirectory("fonts")
        val imported = Files.createTempDirectory("imported")
        Files.writeString(imported.resolve("a.ttf"), "font a")
        Files.writeString(imported.resolve("b.otf"), "font b")
        Files.writeString(imported.resolve("c.ttf.pending"), "an import that died")

        SubtitleFontFiles.write(dir, fonts, imported)
        assertEquals(listOf("hangul.ttf", "imported-a.ttf", "imported-b.otf", "regular.ttf"), names(dir))
        assertEquals("font b", Files.readString(dir.resolve("imported-b.otf")))

        Files.delete(imported.resolve("a.ttf"))
        SubtitleFontFiles.write(dir, fonts, imported)
        assertEquals(listOf("hangul.ttf", "imported-b.otf", "regular.ttf"), names(dir))
    }
}
