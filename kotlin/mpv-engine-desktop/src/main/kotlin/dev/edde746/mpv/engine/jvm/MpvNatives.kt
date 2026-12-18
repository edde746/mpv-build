package dev.edde746.mpv.engine.jvm

import dev.edde746.mpv.engine.jvm.os.Posix
import java.lang.foreign.Arena
import java.lang.foreign.SymbolLookup
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.isDirectory
import kotlin.io.path.isRegularFile
import kotlin.io.path.name

/**
 * The libmpv every engine of the process uses: an extracted mpv-build artifact, loaded by absolute path, so nothing
 * depends on `PATH` or `LD_LIBRARY_PATH`. There is one per process, and it never changes once chosen.
 *
 * The directory is the one [select] names, else the [DIR_PROPERTY] system property, else `mpv/` in a packaged Compose
 * app's resources (`compose.application.resources.dir`). The library is found anywhere below it (`libmpv-2.dll` at the
 * root on Windows, `lib/<multiarch>/libmpv.so.2` on Linux). The choice is fixed by the first [select], or by the first
 * engine or [library] read, whichever comes first; a later [select] of another directory throws.
 *
 * A libmpv that doesn't load fails [load] with the system loader's reason ([UnsatisfiedLinkError]: a missing dependency,
 * the C library's version, another architecture), every time: nothing is kept from a failed load.
 *
 * Windows only: mpv-build's `libmpv-2.dll` imports the Vulkan loader (`vulkan-1.dll`), which only a GPU driver installs
 * in the system, so the artifact ships Khronos's loader beside it. That copy loads first, and Windows then gives libmpv
 * the loaded module, as mpv's own Windows builds use the loader beside `mpv.exe`; it finds the drivers' Vulkan
 * implementations where the system's would. Windows doesn't look in libmpv's own folder for its imports.
 *
 * Linux only: mpv-build's libmpv links `liblua5.2.so.0`, `libmujs.so.3` and `libdisplay-info.so.1` under Ubuntu
 * sonames other distributions lack. A preload directory ([select]'s `preload`, else the [PRELOAD_PROPERTY] system
 * property) has every shared object in it loaded first; the dynamic linker then satisfies libmpv's `DT_NEEDED` entries
 * from those already-loaded sonames. A package that ships the three on its library path (a Flatpak's `/app/lib`) needs
 * no preload.
 *
 * **The process's numeric locale.** mpv refuses to create a player unless the C library's `LC_NUMERIC` is `C`, and the
 * JVM sets it from the user's environment as it starts. On Linux, loading libmpv (the first engine's start) therefore
 * sets `LC_NUMERIC` to `C` for the whole process, once; nothing changes it back. The JVM's own number formatting
 * (`java.util.Locale`) doesn't read it. Other native code in the process that formats or parses numbers through the C
 * library then uses `.` as its decimal separator, as mpv does. Native code that sets `LC_NUMERIC` itself later makes
 * every later player fail to start, with mpv's reason.
 */
public object MpvNatives {
    /** The system property naming the directory of the extracted libmpv artifact. */
    public const val DIR_PROPERTY: String = "dev.edde746.mpv.dir"

    /** The system property naming the directory whose shared objects load before libmpv (Linux). */
    public const val PRELOAD_PROPERTY: String = "dev.edde746.mpv.preload"

    private const val RESOURCES_PROPERTY = "compose.application.resources.dir"

    private val os = System.getProperty("os.name")
    private val isWindows = os.startsWith("Windows")
    private const val VULKAN_LOADER = "vulkan-1.dll"
    private val libraryName = when {
        isWindows -> "libmpv-2.dll"
        // A developer's libmpv (Homebrew's) for the windowless libmpv tests: no engine plays video on macOS.
        os.startsWith("Mac") -> "libmpv.2.dylib"
        else -> "libmpv.so.2"
    }

    private class Selection(val library: Path, val preload: Path?)

    private var selection: Selection? = null

    /**
     * Uses the libmpv under [directory] for this process, with [preload]'s shared objects loaded first (Linux). Call it
     * before the first engine. Throws when no libmpv is under [directory], and when the process already uses another
     * libmpv or preload directory; the same selection again does nothing.
     */
    @Synchronized
    public fun select(directory: Path, preload: Path? = null) {
        val chosen = Selection(find(directory, "the selected directory"), preload?.toAbsolutePath())
        val current = selection
        if (current == null) {
            selection = chosen
            return
        }
        check(current.library == chosen.library && current.preload == chosen.preload) {
            "this process already uses ${current.library} (preload ${current.preload}): libmpv is selected once per process"
        }
    }

    /** The libmpv file of this process ([select]); reading it fixes the choice. Throws with a setup hint when none is found. */
    public val library: Path get() = chosen().library

    @Synchronized
    private fun chosen(): Selection = selection ?: fromProperties().also { selection = it }

    private fun fromProperties(): Selection {
        val property = System.getProperty(DIR_PROPERTY)
        val directory = property?.let { Path.of(it) }
            ?: System.getProperty(RESOURCES_PROPERTY)?.let { Path.of(it, "mpv") }
            ?: error("no libmpv selected: call MpvNatives.select(<dir>) or set -D$DIR_PROPERTY=<dir> to the extracted mpv-build artifact")
        val source = if (property != null) "-D$DIR_PROPERTY" else "the packaged app's mpv/"
        return Selection(find(directory, source), System.getProperty(PRELOAD_PROPERTY)?.let { Path.of(it).toAbsolutePath() })
    }

    /**
     * libmpv's symbols, loaded with the [library] at the first call: the preload directory first (Linux) or the Vulkan
     * loader beside libmpv (Windows), then libmpv; on POSIX the numeric locale is set to `C` then (see the object's
     * documentation). [System.load] rather than [SymbolLookup.libraryLookup], whose error drops the system's reason.
     */
    private val symbols: SymbolLookup by lazy {
        val chosen = chosen()
        if (isWindows) {
            chosen.library.resolveSibling(VULKAN_LOADER).takeIf { it.isRegularFile() }?.let { System.load(it.toString()) }
        } else {
            chosen.preload?.let(::preload)
        }
        System.load(chosen.library.toString())
        if (!isWindows) Posix.useCNumericLocale()
        SymbolLookup.loaderLookup()
    }

    /**
     * Loads the [library] now: throws the setup hint when none is found, and the system loader's reason
     * ([UnsatisfiedLinkError]) when it doesn't load. The first core calls it before any binding, so that no class
     * initializer of the bindings fails for good.
     */
    internal fun load() {
        symbols
    }

    /** The jextract bindings' symbol lookup: the generated `MpvFfi` class initializer calls it. */
    @JvmStatic
    @JvmName("lookup")
    internal fun lookup(): SymbolLookup = symbols

    /**
     * Fails unless the JVM lets this library call native code: the engines run libmpv and the OS's video and audio APIs
     * through the FFM API, which a JVM started without `--enable-native-access` for this library warns about and a
     * later one refuses.
     */
    internal fun requireNativeAccess() {
        val module = MpvNatives::class.java.module
        check(module.isNativeAccessEnabled) {
            "the mpv engine needs native access: start the JVM with --enable-native-access=${module.name ?: "ALL-UNNAMED"}"
        }
    }

    private fun find(directory: Path, source: String): Path {
        val dir = directory.toAbsolutePath()
        require(dir.isDirectory()) { "$dir ($source) is not a directory" }
        val hits = Files.walk(dir, 4).use { paths -> paths.filter { it.name == libraryName }.sorted().toList() }
        return hits.firstOrNull() ?: throw IllegalArgumentException("$libraryName not found under $dir ($source)")
    }

    private fun preload(dir: Path) {
        require(dir.isDirectory()) { "the preload directory $dir is not a directory" }
        Files.list(dir).use { paths ->
            paths.filter { it.isRegularFile() && it.name.contains(".so") }.sorted().forEach { SymbolLookup.libraryLookup(it, Arena.global()) }
        }
    }
}
