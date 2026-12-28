package dev.edde746.mpv.engine.android

import kotlin.math.roundToInt

/**
 * The `vo=mediacodec` subtitle/OSD plane's mpv options for a device whose SoC vendor is [socManufacturer]
 * (`Build.SOC_MANUFACTURER`, which Android reports from API 31; null before), whose hardware is [hardware]
 * (`Build.HARDWARE`, `ro.hardware`) and maker [manufacturer] (`Build.MANUFACTURER`), a TV box when [tv]:
 * - `vo-mediacodec-osd-vsync-delay=1` on Amlogic and MediaTek TV boxes: their hardware video plane reaches the screen a
 *   refresh after a graphics layer given the same presentation timestamp, so the subtitles led their picture by a
 *   refresh. HDMI captures showed it on an Amlogic S905X4 and a MediaTek MT8696, while a Tegra X1 shows both on the same
 *   refresh, and nothing on the device reports the lag. On Amlogic the delayed plane is presented on every video frame,
 *   which keeps its video from juddering.
 * - `vo-mediacodec-osd-repeat=no` on MediaTek TV boxes and TVs: the delayed plane is presented only when it changes. A
 *   swap per video frame is the suspected cause of a MediaTek MT9676 TV losing video frames with subtitles on; the
 *   Google TV Streamer (MT8696) kept its cadence with the delay before the repeats existed.
 * - `vo-mediacodec-letterbox-fill=no` on Amlogic devices but Amazon's: their display pipeline raises opaque black on a
 *   graphics layer in Dolby Vision output and scans a transparent area out black, so the plane's black letterbox fill
 *   came out gray; MediaTek boxes, and the Amlogic Fire TV Cube, need the opaque fill. Sony TVs raise the opaque black
 *   in HDR10 too and show the transparent area black, whatever their chip (a MediaTek MT5891).
 *
 * Before API 31 (the Fire TV Stick 4K's 30) the hardware names the chip: MediaTek's is its part number (`mt8696`),
 * Amlogic's is `amlogic` (as on an S905X4 box) or a `meson` board.
 */
internal fun osdPlaneOptions(socManufacturer: String?, hardware: String, manufacturer: String, tv: Boolean): Map<String, String> {
    val vendor = socManufacturer?.lowercase() ?: when {
        MEDIATEK_HARDWARE.matches(hardware.lowercase()) -> "mediatek"
        hardware.lowercase().let { it == "amlogic" || it.startsWith("meson") } -> "amlogic"
        else -> null
    }
    return buildMap {
        if (tv && (vendor == "amlogic" || vendor == "mediatek")) put("vo-mediacodec-osd-vsync-delay", "1")
        if (tv && vendor == "mediatek") put("vo-mediacodec-osd-repeat", "no")
        if (vendor == "amlogic" && !manufacturer.equals("Amazon", ignoreCase = true) ||
            tv && manufacturer.equals("Sony", ignoreCase = true)
        ) put(LETTERBOX_FILL, "no")
    }
}

/** Whether the subtitle plane paints the bars around the picture opaque black (mpv-build's option). */
internal const val LETTERBOX_FILL = "vo-mediacodec-letterbox-fill"

/** A MediaTek part number as Android's hardware name: `mt` and four digits, a letter after some (`mt8695d`). */
private val MEDIATEK_HARDWARE = Regex("mt\\d{4}[a-z]?")

/** A Surface buffer's size in pixels. */
internal data class PlaneSize(val width: Int, val height: Int)

/**
 * The OSD plane's fixed buffer size for a plane whose view measures [viewWidth]×[viewHeight] at [renderScale]
 * ([AndroidEngineOptions.osdRenderScale]), each side rounded and made even (at least 2); null where the plane follows its
 * view: full resolution, a scale out of (0, 1), or a view not laid out yet. mpv draws subtitles at the OSD Surface's
 * size, so a smaller buffer has libass, the composite and the Surface copy work on fewer pixels, and the compositor
 * scales the plane back up.
 */
internal fun osdPlaneFixedSize(viewWidth: Int, viewHeight: Int, renderScale: Double): PlaneSize? {
    if (viewWidth <= 0 || viewHeight <= 0) return null
    if (!(renderScale > 0.0) || renderScale >= 1.0) return null
    return PlaneSize(scaledEven(viewWidth, renderScale), scaledEven(viewHeight, renderScale))
}

private fun scaledEven(value: Int, scale: Double): Int = (value * scale).roundToInt().coerceAtLeast(2) and 1.inv()
