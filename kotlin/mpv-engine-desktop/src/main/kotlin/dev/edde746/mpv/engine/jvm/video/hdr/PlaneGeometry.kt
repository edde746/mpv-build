package dev.edde746.mpv.engine.jvm.video.hdr

import kotlin.math.ceil

/**
 * Where the video plane's subsurface sits and how large it is, in logical (surface) units for
 * wl_subsurface.set_position and wp_viewport.set_destination. Its buffer's size is [bufferExtent]'s.
 */
internal data class PlaneRect(val x: Int, val y: Int, val width: Int, val height: Int)

/**
 * [pixels] physical pixels per [units] logical ones, exactly: a fractional scale as a window's surface has it.
 * [ofWindow] is a window's own, from its rounded extents. Never below 1 (a scale below 1 is taken as 1).
 */
internal class PixelRatio(pixels: Long, units: Long) {
    val units: Long = units.coerceAtLeast(1)
    val pixels: Long = pixels.coerceAtLeast(this.units)

    /** [pixel] in units, rounded down. */
    fun floorUnits(pixel: Long): Long = Math.floorDiv(pixel, pixels) * units + Math.floorDiv(Math.floorMod(pixel, pixels) * units, pixels)

    /** [pixel] in units, rounded up. */
    fun ceilUnits(pixel: Long): Long = -floorUnits(-pixel)

    companion object {
        /**
         * One axis of a window [physical] pixels long at the nominal [scale]: its physical extent over its logical one.
         * The window's buffer is its logical extent times the scale, rounded to the nearest pixel (compose-dcomp's),
         * so the nominal scale puts the window's far edge past its last unit: 1002 units at 125 % are 1253 pixels,
         * which the nominal scale maps back to 1002.4.
         */
        fun ofWindow(physical: Int, scale: Double): PixelRatio {
            val pixels = physical.coerceAtLeast(1).toLong()
            return PixelRatio(pixels, Math.round(pixels / usable(scale)))
        }
    }
}

/**
 * The plane for the rect at ([x], [y]) sized [width] × [height] in physical pixels, in a window of [scaleX] and
 * [scaleY] pixels per unit ([PixelRatio.ofWindow]), inside a parent whose view sits at ([offsetX], [offsetY]) logical
 * units.
 *
 * The plane is biased outward on both edges, so it always covers the rect: an undersized plane shows whatever is
 * behind the transparent window through the seam. The origin is floored (not truncated, which would move a negative
 * origin inward) and the far edge is taken to the next whole unit, the extent measured between the two. A degenerate
 * rect is still one unit, because a zero-sized buffer or destination is not legal. The ratios are exact, so a rect
 * over the whole window is the window's whole surface, edge to edge.
 *
 * The viewport scales the buffer to the destination ([bufferExtent]), so the scale may be fractional and the buffer
 * needs no multiple-of-scale rule. Arithmetic is 64-bit because the inputs are unvalidated Ints: the far edge and the
 * offset sum both overflow Int near its ends. Results are clamped so the buffer at the scale or less stays
 * representable, at the cost of coverage only for a rect that is not representable anyway.
 */
internal fun planeRect(
    x: Int,
    y: Int,
    width: Int,
    height: Int,
    scaleX: PixelRatio,
    scaleY: PixelRatio = scaleX,
    offsetX: Int = 0,
    offsetY: Int = 0,
): PlaneRect = PlaneRect(
    x = surfacePosition(x, scaleX, offsetX),
    y = surfacePosition(y, scaleY, offsetY),
    width = logicalExtent(x, width, scaleX),
    height = logicalExtent(y, height, scaleY),
)

/**
 * The pixels per surface unit of the plane's buffer: the output's own scale [outputScale] (the compositor's preferred
 * scale for the plane, fractional ones included: 1.15 at 115 %) where it is under the window's [surfaceScale] (the
 * scale the window draws at, which may be a whole one, 2 there, at which mpv would render three times the pixels the
 * output shows); [surfaceScale] without one. Never above [surfaceScale], which is all the window's own content has, nor
 * below 1.
 */
internal fun bufferScale(surfaceScale: Double, outputScale: Double?): Double {
    val surface = usable(surfaceScale)
    return if (outputScale == null || !outputScale.isFinite()) surface else outputScale.coerceIn(1.0, surface)
}

/** One side of the plane's buffer, in pixels, for [logical] surface units at [scale]: rounded up, at least 1, within Int. */
internal fun bufferExtent(logical: Int, scale: Double): Int =
    ceil(logical * usable(scale)).toLong().coerceIn(1, Int.MAX_VALUE.toLong()).toInt()

private fun usable(scale: Double): Double = if (scale.isFinite() && scale >= 1.0) scale else 1.0

private fun surfacePosition(position: Int, scale: PixelRatio, offset: Int): Int =
    (scale.floorUnits(position.toLong()) + offset).coerceIn(Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong()).toInt()

/** Far edge minus origin, at least 1 and at most what keeps the buffer within Int. */
private fun logicalExtent(position: Int, extent: Int, scale: PixelRatio): Int {
    val end = scale.ceilUnits(position.toLong() + extent)
    val cap = scale.floorUnits(Int.MAX_VALUE.toLong()).coerceAtLeast(1)
    return (end - scale.floorUnits(position.toLong())).coerceIn(1, cap).toInt()
}
