package com.edde746.mpv.engine.android

/**
 * The `vo=mediacodec` subtitle/OSD plane's mpv options for a device whose SoC vendor is [socManufacturer]
 * (`Build.SOC_MANUFACTURER`, which Android reports from API 31; null before) and whose hardware is [hardware]
 * (`Build.HARDWARE`, `ro.hardware`), a TV box when [tv].
 *
 * `vo-mediacodec-osd-vsync-delay=1` on Amlogic and MediaTek TV boxes: their hardware video plane reaches the screen a
 * refresh after a graphics layer given the same presentation timestamp, so the subtitles led their picture by a
 * refresh. HDMI captures showed it on an Amlogic S905X4 and a MediaTek MT8696, while a Tegra X1 shows both on the same
 * refresh, and nothing on the device reports the lag. With the delay the plane is presented on every video frame,
 * which also keeps Amlogic video from juddering.
 *
 * Before API 31 (the Fire TV Stick 4K's 30) the hardware names the chip: MediaTek's is its part number (`mt8696`),
 * Amlogic's is `amlogic` (as on an S905X4 box) or a `meson` board.
 */
internal fun osdPlaneOptions(socManufacturer: String?, hardware: String, tv: Boolean): Map<String, String> {
    val vendor = socManufacturer?.lowercase() ?: when {
        MEDIATEK_HARDWARE.matches(hardware.lowercase()) -> "mediatek"
        hardware.lowercase().let { it == "amlogic" || it.startsWith("meson") } -> "amlogic"
        else -> null
    }
    val delayed = tv && (vendor == "amlogic" || vendor == "mediatek")
    return if (delayed) mapOf("vo-mediacodec-osd-vsync-delay" to "1") else emptyMap()
}

/** A MediaTek part number as Android's hardware name: `mt` and four digits, a letter after some (`mt8695d`). */
private val MEDIATEK_HARDWARE = Regex("mt\\d{4}[a-z]?")
