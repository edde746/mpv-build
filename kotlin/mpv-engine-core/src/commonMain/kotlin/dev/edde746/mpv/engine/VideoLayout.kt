package dev.edde746.mpv.engine

import kotlinx.serialization.Serializable
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.round
import kotlin.math.roundToInt

/** How the picture fills the player. */
@Serializable
public enum class VideoFit {
    /** The whole picture, with bars where its shape differs from the player's (letterbox). */
    CONTAIN,

    /** The player filled, the picture cropped where it runs past the player's edges. */
    COVER,

    /** The player filled, the picture stretched to the player's shape. */
    FILL,
}

/**
 * How the picture shows in the player: its [fit] and a [zoom] on top of it, a factor (1.0 for none) kept in whole percent
 * from [MIN_ZOOM] to [MAX_ZOOM] ([normalizeZoom]). The app sends it to the engine ([PlayerEngine.setVideoLayout]).
 */
public data class VideoLayout(val fit: VideoFit = VideoFit.CONTAIN, val zoom: Double = 1.0) {
    /** The picture runs past the player's edges: cropped to fill it ([VideoFit.COVER]), or zoomed in. */
    val overflows: Boolean get() = fit == VideoFit.COVER || zoom > 1.0 + EPSILON

    /** mpv's `video-zoom`: [zoom] as a power of two, 0 at 1.0. */
    val videoZoom: Double get() = if (abs(zoom - 1.0) < EPSILON) 0.0 else ln(zoom) / ln(2.0)

    /**
     * The mpv properties of this layout where mpv scales the picture itself, as `name` to value:
     * - `panscan` 1 crops the picture to fill the surface ([VideoFit.COVER]), 0 fits it;
     * - `video-aspect-override` gives the picture the surface's shape ([VideoFit.FILL], from [surfaceAspect], the
     *   surface's width over its height: the engine follows its surface's size), `no` keeps the picture's own; a fill
     *   before the surface's size is known keeps the picture's own too;
     * - `video-zoom`, [videoZoom], on top of either;
     * - `sub-ass-force-margins` keeps styled subtitles on the surface while the picture runs past it ([overflows]).
     */
    public fun properties(surfaceAspect: Double?): Map<String, String> = properties(surfaceAspect, sideways = false, crop = null)

    /** [properties] of a picture that is its whole coded frame, turned by a quarter as mpv shows it or not ([sideways]). */
    public fun properties(surfaceAspect: Double?, sideways: Boolean): Map<String, String> =
        properties(surfaceAspect, sideways, crop = null)

    /**
     * [properties] of a picture mpv turns by a quarter as it shows it ([sideways]: a phone's upright video) or that is a
     * part of its coded frame ([crop]), both as `video-params` has them ([MpvState.shownPicture]). mpv gives the whole
     * frame its `video-aspect-override`, before the turn and the crop: a fill takes the surface's shape on its side, and
     * a frame's shape that leaves the crop in the surface's.
     */
    public fun properties(surfaceAspect: Double?, sideways: Boolean, crop: PictureCrop?): Map<String, String> = linkedMapOf(
        "panscan" to if (fit == VideoFit.COVER) "1" else "0",
        "video-aspect-override" to (
            surfaceAspect?.takeIf { fit == VideoFit.FILL && it.isFinite() && it > 0.0 }?.let {
                val picture = if (sideways) 1 / it else it
                number(if (crop == null) picture else picture * crop.frameWidth / crop.width * crop.height / crop.frameHeight)
            } ?: "no"
        ),
        "video-zoom" to number(videoZoom),
        "sub-ass-force-margins" to if (overflows) "yes" else "no",
    )

    public companion object {
        public val DEFAULT: VideoLayout = VideoLayout()

        public const val MIN_ZOOM: Double = 0.5
        public const val MAX_ZOOM: Double = 2.0

        /** [zoom] within [MIN_ZOOM]–[MAX_ZOOM], to the whole percent; exactly 1.0 at 100 %. */
        public fun normalizeZoom(zoom: Double): Double {
            if (!zoom.isFinite()) return 1.0
            val percent = (zoom.coerceIn(MIN_ZOOM, MAX_ZOOM) * 100).roundToInt()
            return if (percent == 100) 1.0 else percent / 100.0
        }

        /** [zoom] in whole percent. */
        public fun percent(zoom: Double): Int = (zoom * 100).roundToInt()

        private const val EPSILON = 1e-4

        /** To 4 decimals, so the values read as written. */
        private fun number(value: Double): String {
            val rounded = round(value * 10_000) / 10_000
            return if (rounded == round(rounded)) rounded.toLong().toString() else rounded.toString()
        }
    }
}
