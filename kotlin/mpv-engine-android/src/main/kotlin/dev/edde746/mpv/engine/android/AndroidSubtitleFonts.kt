package dev.edde746.mpv.engine.android

import android.content.Context
import android.graphics.fonts.SystemFonts
import android.os.Build
import android.util.Log
import dev.edde746.mpv.engine.FontFaces
import dev.edde746.mpv.engine.ImportedSubtitleFonts
import dev.edde746.mpv.engine.SubtitleFonts
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile

/**
 * The subtitle fonts on Android. libass here has no system font provider (mpv-build compiles it without fontconfig): it
 * draws only the fonts in mpv's `sub-fonts-dir` and those a file embeds, and looks a character a font lacks up in
 * `sub-fallback-font`'s family. So the engine gives mpv one directory per font choice ([directory]) holding:
 * - the bundled fonts, which dev.edde746:mpv-subtitle-fonts, a dependency of this library, carries in its assets
 *   (`mpv-engine/subtitle-fonts`): Go Noto Current, every living script but Hangul, CJK ideographs included, and its
 *   Hangul companion under the same family name ([BUNDLED_FAMILY]; satbyy/go-noto-universal v7.0, SIL Open Font
 *   License 1.1, its text beside them). They are copied out of the APK once per app install (16.7 MB in the app's
 *   files, left out of its backups; Android deletes from a cache file by file as storage runs low, and libass draws
 *   nothing without them), and libass maps every file of the directory;
 * - the fonts the viewer imported ([imported]), where the app keeps any;
 * - the files of the one system family picked for the subtitles, never every system font.
 *
 * The system's families ([systemFamilies]) come from the fonts Android lists (`SystemFonts`, Android 10 and later) or,
 * before, from the files in `/system/fonts`, each named by its `name` table ([FontFaces]); read once per object.
 *
 * Every engine of the app shares the directories, across its processes too ([FontStore]); the first engine of a
 * process removes those no live process of the app uses.
 *
 * @param importedDirectory where the app keeps the viewer's imported fonts ([ImportedSubtitleFonts]); null where fonts
 *   aren't imported (a TV without a file picker).
 */
public class AndroidSubtitleFonts(context: Context, importedDirectory: File? = null) : SubtitleFonts {
    private val appContext = context.applicationContext
    private val store = FontStore(File(appContext.noBackupFilesDir, FONTS_DIRECTORY))

    override val imported: ImportedSubtitleFonts? = importedDirectory?.let { ImportedSubtitleFonts(it.path) }

    /** The system's font files by family; read on first use. */
    private val system: Map<String, List<File>> by lazy { readSystemFonts() }

    override suspend fun systemFamilies(): List<String> = withContext(Dispatchers.IO) {
        system.keys.filter { it != BUNDLED_FAMILY }.sortedWith(String.CASE_INSENSITIVE_ORDER)
    }

    /**
     * mpv's `sub-fonts-dir` for subtitles drawn in [family] (`sub-font`): the bundled fonts, the imported ones and the
     * system family's files. Throws when the bundled fonts are missing from the app's assets (a build that excludes
     * mpv-subtitle-fonts or strips them) or can't be copied. Off the main thread.
     */
    internal fun directory(family: String): File {
        // Where versions up to 0.2.4 kept them.
        File(appContext.cacheDir, FONTS_DIRECTORY).deleteRecursively()
        val bundled = store.bundled(generation(), bundledSources())
        val links = buildMap {
            for (file in bundled.listFiles().orEmpty()) put(file.name, file)
            val importedDir = imported?.let { File(it.directory) }
            for (file in importedDir?.listFiles().orEmpty()) {
                if (file.name.endsWith(".ttf") || file.name.endsWith(".otf")) put("imported-${file.name}", file)
            }
            if (family != BUNDLED_FAMILY) {
                system[family].orEmpty().forEachIndexed { i, file -> put("system-$i-${file.name}", file) }
            }
        }
        return store.fontSet(links)
    }

    private fun bundledSources(): List<FontSource> {
        val assets = appContext.assets
        val names = assets.list(BUNDLED_ASSETS).orEmpty().filter { it.endsWith(".ttf") }
        check(names.isNotEmpty()) { "the app's assets have no subtitle fonts in $BUNDLED_ASSETS: the build left out dev.edde746:mpv-subtitle-fonts'" }
        return names.map { name -> FontSource(name) { assets.open("$BUNDLED_ASSETS/$name") } }
    }

    /** The bundled fonts change only with the app's install: its time keys their copy. */
    private fun generation(): String {
        val info = appContext.packageManager.getPackageInfo(appContext.packageName, 0)
        return info.lastUpdateTime.toString()
    }

    private fun readSystemFonts(): Map<String, List<File>> {
        val files = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            SystemFonts.getAvailableFonts().mapNotNull { it.file }.distinct()
        } else {
            File(SYSTEM_FONTS).listFiles { file -> file.extension.lowercase() in FONT_EXTENSIONS }.orEmpty().toList()
        }
        val families = HashMap<String, MutableList<File>>()
        for (file in files) {
            val faces = try {
                RandomAccessFile(file, "r").use { font ->
                    FontFaces.read { offset, length ->
                        if (offset >= font.length()) return@read ByteArray(0)
                        val bytes = ByteArray(minOf(length.toLong(), font.length() - offset).toInt())
                        font.seek(offset)
                        font.readFully(bytes)
                        bytes
                    }
                }
            } catch (e: IOException) {
                Log.w(TAG, "Couldn't read the system font $file: ${e.message}")
                continue
            }
            for (family in faces.map { it.family }.distinct()) families.getOrPut(family) { mutableListOf() } += file
        }
        Log.i(TAG, "${files.size} system font files, ${families.size} families")
        return families
    }

    public companion object {
        /**
         * The bundled fonts' family: the subtitles' font unless the viewer picks another (`sub-font`), and libass's
         * fallback for a character the picked font lacks (`sub-fallback-font`), so a Latin font picked for the
         * subtitles still shows Chinese, Japanese and Korean.
         */
        public const val BUNDLED_FAMILY: String = "Go Noto Current-Regular"

        private const val TAG = "SubtitleFonts"

        /** The bundled fonts in mpv-subtitle-fonts' assets. */
        private const val BUNDLED_ASSETS = "mpv-engine/subtitle-fonts"

        /** mpv's fonts directories, in the app's `noBackupFilesDir`. */
        private const val FONTS_DIRECTORY = "mpv-engine-fonts"
        private const val SYSTEM_FONTS = "/system/fonts"
        private val FONT_EXTENSIONS = setOf("ttf", "otf", "ttc")
    }
}
