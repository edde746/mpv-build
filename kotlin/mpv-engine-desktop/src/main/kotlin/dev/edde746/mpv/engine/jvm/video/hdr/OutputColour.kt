package dev.edde746.mpv.engine.jvm.video.hdr

/**
 * mpv's output colour space, applied as one transaction over the four properties that together say what mpv emits:
 * target-trc, target-prim, tone-mapping and target-peak.
 *
 * A half-applied set (BT.2020 primaries on a gamma curve) is neither SDR nor HDR, and the caller describes the surface
 * to the compositor from the result, so a refused write unwinds the ones that landed, newest first; an unwind that is
 * itself refused forces SDR (all four to "auto", always valid and always describable); and a refused "auto" means mpv
 * no longer takes orders, so the state becomes unknown until a clean apply.
 *
 * [write] sets one mpv property and returns mpv's status, negative when refused. mpv answers some of the writes only once
 * it rendered the frame it has out, so [apply] never runs on the thread that renders. One thread at a time.
 */
internal class OutputColour(private val write: (name: String, value: String) -> Int) {
    /** What mpv emits after a request, which decides whether the caller's committed surface description still holds. */
    enum class Result {
        /** The requested values are in force. */
        APPLIED,

        /** A write was refused and mpv is back where it was, so the previous description still holds. */
        RESTORED,

        /** mpv could not be put back and is SDR now; any HDR description is a lie about these pixels. */
        FORCED_SDR,

        /** What mpv emits cannot be named; the plane must not be shown undescribed or described. */
        UNKNOWN,
    }

    private val values = MutableList(PROPERTIES.size) { "auto" }

    /**
     * The cache trusts [values] as what mpv holds. False after a forced-SDR reset was refused partway: [values] then
     * records what was asked for, still the best rollback targets, but no ground for skipping a write.
     */
    private var known = true

    /** What mpv holds as far as this transaction knows: target-trc, target-prim, tone-mapping, target-peak. */
    val applied: List<String> get() = values.toList()

    /** Whether [apply] of the same would write nothing: mpv holds these values already. */
    fun holds(transfer: SourceTransfer, targetPeakNits: Long, hdrSource: Boolean): Boolean =
        known && requested(transfer, targetPeakNits, hdrSource) == values

    private fun requested(transfer: SourceTransfer, targetPeakNits: Long, hdrSource: Boolean): List<String> = when (transfer) {
        SourceTransfer.SDR -> listOf(if (hdrSource) "gamma2.2" else "auto", "auto", "auto", "auto")
        SourceTransfer.HLG, SourceTransfer.PQ -> listOf(
            if (transfer == SourceTransfer.HLG) "hlg" else "pq",
            "bt.2020",
            "auto",
            if (targetPeakNits in 10..PQ_MAX_LUMINANCE_NITS) targetPeakNits.toString() else "auto",
        )
    }

    /**
     * Puts mpv's output on [transfer]. An HDR transfer names its curve over BT.2020 with mpv mapping to
     * [targetPeakNits] (0, or anything outside mpv's 10..10000, leaves the peak on auto). SDR leaves the rest on auto,
     * mpv's own defaults, whatever the peak; its curve is gamma 2.2 when [hdrSource] is tone-mapped down to it, since
     * the SDR surface is undescribed and colour-managed compositors show an undescribed surface as sRGB with gamma
     * 2.2, while mpv's own default for an output it can't see is BT.1886, which darkens the tone-mapped shadows there.
     * An SDR source stays on auto, which passes its BT.1886 levels through as plain mpv does. Written in dependency
     * order with the peak last, because the peak decides whether a tone-map pass runs. A request for the values
     * already in force writes nothing: playback restarts on every seek ask for it again.
     */
    fun apply(transfer: SourceTransfer, targetPeakNits: Long, hdrSource: Boolean): Result {
        val requested = requested(transfer, targetPeakNits, hdrSource)
        if (known && requested == values) return Result.APPLIED
        for (index in PROPERTIES.indices) {
            if (write(PROPERTIES[index], requested[index]) < 0) return unwind(index)
        }
        requested.forEachIndexed { index, value -> values[index] = value }
        known = true
        return Result.APPLIED
    }

    /** Restores the [landed] writes newest first. Restored only means something while where it was is known. */
    private fun unwind(landed: Int): Result {
        for (index in landed - 1 downTo 0) {
            if (write(PROPERTIES[index], values[index]) < 0) return forceSdr()
        }
        return if (known) Result.RESTORED else Result.UNKNOWN
    }

    /** Each reset is recorded as it lands, so a later refusal leaves the cache naming what actually moved. */
    private fun forceSdr(): Result {
        for (index in PROPERTIES.indices) {
            if (write(PROPERTIES[index], "auto") < 0) {
                known = false
                return Result.UNKNOWN
            }
            values[index] = "auto"
        }
        known = true
        return Result.FORCED_SDR
    }

    private companion object {
        val PROPERTIES = listOf("target-trc", "target-prim", "tone-mapping", "target-peak")
    }
}
