package dev.edde746.mpv.engine.android

import dev.edde746.mpv.engine.HardwareDecoder

/**
 * The `hwdec` this engine gives mpv for [value]. mpv's automatic values (`auto`, `auto-safe`, `yes`, and an empty one)
 * try only its whitelist, which on Android holds `mediacodec-copy` and never `mediacodec`: the video plane then gets no
 * frame and the file decodes in software. They mean the engine's own list. Every other value stays as written.
 */
internal fun androidHwdec(value: String): String = if (value in AUTOMATIC) HardwareDecoder.ANDROID.hwdec else value

private val AUTOMATIC = setOf("auto", "auto-safe", "yes", "")

/** A remap's writes: [hwdec] to mpv, and the value [parked] for a per-file hold to give back. */
internal data class HwdecRemap(val hwdec: String, val parked: String?)

/**
 * What the engine writes when mpv's `hwdec` reads [current]: null when it is no automatic value (a later `no` or a
 * method stays). While a per-file hold keeps `no` ([held]), the engine's list is parked and mpv stays at `no`.
 */
internal fun remapHwdec(current: String, held: Boolean): HwdecRemap? {
    val mapped = androidHwdec(current)
    if (mapped == current) return null
    return if (held) HwdecRemap("no", mapped) else HwdecRemap(mapped, null)
}
