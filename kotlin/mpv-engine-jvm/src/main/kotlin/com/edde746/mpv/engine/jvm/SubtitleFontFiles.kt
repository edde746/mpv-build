package com.edde746.mpv.engine.jvm

import java.io.IOException
import java.net.URL
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption

/**
 * The one directory libass reads subtitle fonts from ([MpvEngineOptions.subtitleFontsDirectory]), filled with the fonts
 * an app draws subtitles with: its own (resources in its jar) and those the viewer imported
 * ([com.edde746.mpv.engine.ImportedSubtitleFonts]). The system's own fonts libass finds by their family (DirectWrite,
 * fontconfig), without a copy.
 */
public object SubtitleFontFiles {
    /**
     * Makes the existing [directory] hold exactly [fonts], by file name, and returns it: a file already there at its
     * source's length stays; another is written through a `.partial` file and a rename, so an engine never reads half
     * a font; every other file goes. [imported] adds the `.ttf` and `.otf` files of that directory (null for none) as
     * `imported-<name>`. Call it before the engine starts, off the UI thread. Throws when a font can't be read or
     * written.
     */
    public fun write(directory: Path, fonts: Map<String, URL>, imported: Path? = null): Path {
        val sources = fonts.mapValues { (_, url) -> url.openConnection().contentLengthLong to { url.openStream() } } +
            importedFiles(imported).associate { file -> "imported-${file.fileName}" to (Files.size(file) to { Files.newInputStream(file) }) }
        Files.list(directory).use { files -> files.filter { it.fileName.toString() !in sources }.forEach(Files::delete) }
        for ((name, source) in sources) {
            val (length, open) = source
            if (length < 0) throw IOException("the font $name has no known length")
            val target = directory.resolve(name)
            if (Files.exists(target) && Files.size(target) == length) continue
            val partial = directory.resolve("$name.partial")
            open().use { Files.copy(it, partial, StandardCopyOption.REPLACE_EXISTING) }
            Files.move(partial, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        }
        return directory
    }

    private fun importedFiles(dir: Path?): List<Path> {
        if (dir == null || !Files.isDirectory(dir)) return emptyList()
        return Files.list(dir).use { files ->
            files.filter { it.fileName.toString().let { name -> name.endsWith(".ttf") || name.endsWith(".otf") } }.toList()
        }
    }
}
