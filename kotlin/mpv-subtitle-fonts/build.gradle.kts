// dev.edde746:mpv-subtitle-fonts: the default subtitle fonts of mpv-engine-android's engine, in the assets
// `mpv-engine/subtitle-fonts` where the engine looks them up (AndroidSubtitleFonts): Go Noto Current and its Hangul
// companion (satbyy/go-noto-universal v7.0), under the SIL Open Font License 1.1, whose text, OFL.txt, lies beside them.
// Its version is mpvSubtitleFonts.version, not mpvEngine.version: a release publishes it only when the Maven repository
// lacks that version, and fails when the published one holds other fonts (published.sh), so changing them means a new
// version.
plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.maven.publish)
}

description = "The default subtitle fonts of dev.edde746:mpv-engine-android (Go Noto Current and its Hangul " +
    "companion, SIL Open Font License 1.1)."

version = providers.gradleProperty("mpvSubtitleFonts.version").get()

android {
    namespace = "dev.edde746.mpv.subtitlefonts"
    compileSdk = 36

    defaultConfig {
        minSdk = 25
    }
}
