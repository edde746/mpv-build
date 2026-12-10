package com.edde746.mpv.engine.jvm

import java.lang.foreign.Arena
import java.lang.foreign.SymbolLookup
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.isDirectory
import kotlin.io.path.isRegularFile
import kotlin.io.path.name

/**
 * Locates and loads libmpv from an extracted mpv-build artifact, by absolute path: nothing depends on `PATH` or
 * `LD_LIBRARY_PATH`.
 *
 * The directory is the `mpv.dir` system property ([DIR_PROPERTY]), else the `MPV_DIR` environment variable
 * ([DIR_ENV]), else `mpv/` in a packaged Compose app's resources (`compose.application.resources.dir`). The library is
 * found anywhere below the directory (`libmpv-2.dll` at the root on Windows, `lib/<multiarch>/libmpv.so.2` on Linux).
 *
 * Linux only: mpv-build's libmpv links `liblua5.2.so.0`, `libmujs.so.3` and `libdisplay-info.so.1` under Ubuntu
 * sonames other distributions lack. If the `mpv.preload` system property ([PRELOAD_PROPERTY]) names a directory, every
 * shared object in it is loaded first; the dynamic linker then satisfies libmpv's `DT_NEEDED` entries from those
 * already-loaded sonames. A package that ships the three on its library path (a Flatpak's `/app/lib`) needs no preload.
 *
 * The jextract bindings ([com.edde746.mpv.engine.jvm.ffi.MpvFfi]) resolve every symbol through [lookup].
 */
object MpvNatives {
    const val DIR_PROPERTY = "mpv.dir"
    const val DIR_ENV = "MPV_DIR"
    const val PRELOAD_PROPERTY = "mpv.preload"
    private const val RESOURCES_PROPERTY = "compose.application.resources.dir"

    private val isWindows = System.getProperty("os.name").startsWith("Windows")
    private val libraryName = if (isWindows) "libmpv-2.dll" else "libmpv.so.2"

    /** The libmpv file that is (or will be) loaded; throws with a setup hint when it cannot be found. */
    val library: Path by lazy { find() }

    private val symbols: SymbolLookup by lazy {
        if (!isWindows) System.getProperty(PRELOAD_PROPERTY)?.let(Path::of)?.let(::preload)
        SymbolLookup.libraryLookup(library, Arena.global())
    }

    /** Called from the generated `MpvFfi` class initializer. */
    @JvmStatic
    fun lookup(): SymbolLookup = symbols

    private fun find(): Path {
        val configured = System.getProperty(DIR_PROPERTY) ?: System.getenv(DIR_ENV)
            ?: System.getProperty(RESOURCES_PROPERTY)?.let { Path.of(it, "mpv").toString() }
            ?: error("libmpv location not configured: set -D$DIR_PROPERTY=<dir> (or $DIR_ENV) to the extracted mpv-build artifact")
        val dir = Path.of(configured).toAbsolutePath()
        require(dir.isDirectory()) { "$DIR_PROPERTY=$dir is not a directory" }
        val hits = Files.walk(dir, 4).use { paths -> paths.filter { it.name == libraryName }.sorted().toList() }
        return hits.firstOrNull() ?: error("$libraryName not found under $dir")
    }

    private fun preload(dir: Path) {
        require(dir.isDirectory()) { "$PRELOAD_PROPERTY=$dir is not a directory" }
        Files.list(dir).use { paths ->
            paths.filter { it.isRegularFile() && it.name.contains(".so") }.sorted().forEach { SymbolLookup.libraryLookup(it, Arena.global()) }
        }
    }
}
