package dev.edde746.mpv.engine

import kotlin.math.round

/**
 * How the player draws subtitles, as mpv's `sub-*` values. The app decides the style (from its settings and the
 * system's caption style, [drawnAs]) and hands it to the engine as playback starts and again whenever it changes
 * ([PlayerEngine.setSubtitleStyle]), so a change shows at once, on the file playing too. [DEFAULT] is mpv's own look,
 * with plain-text subtitles placed on the picture.
 *
 * Sizes are mpv's scaled pixels (a 720-line picture's pixels, scaled with the picture).
 *
 * @param fontSize `sub-font-size`; it applies to plain-text subtitles only (styled ones keep theirs unless
 *   [assOverride] forces it), unlike `sub-scale`, which mpv applies to styled subtitles too.
 * @param color `sub-color`, `#RRGGBB` or `#AARRGGBB` ([color] normalizes one).
 * @param outlineSize `sub-outline-size`; 0 draws none.
 * @param outlineColor `sub-outline-color`.
 * @param borderStyle `sub-border-style`: [OUTLINE] or, with a box behind the text, [BACKGROUND_BOX].
 * @param backColor `sub-back-color`, `#AARRGGBB`: the box's colour and opacity, or without a box the shadow's.
 * @param shadowOffset `sub-shadow-offset`: the box's margin around the text, or without a box how far the shadow
 *   falls; 0 draws no shadow.
 * @param bold / [italic] `sub-bold`, `sub-italic`.
 * @param lift how far bottom subtitles sit above their own place, as a share of the frame's height: 0 is their own
 *   place, up to 1 the top, down to −0.5 below it (`sub-pos` 100 to 150). With the player's controls up they sit at
 *   least above them ([position]).
 * @param assOverride `sub-ass-override`: [ASS_KEEP] leaves styled subtitles their own look (mpv's default, which
 *   still moves them with `sub-pos`); [ASS_FORCE] gives them this style too; [ASS_NONE] (`no`) goes to mpv as `yes`,
 *   which draws the file's styling as `no` does but still lets `sub-pos` move its bottom lines ([position]).
 * @param useMargins plain-text subtitles may sit in the bands around the picture (`sub-use-margins=yes`); the engine
 *   lets them anyway while the picture runs past the surface ([PlayerEngine.setVideoLayout]).
 * @param font `sub-font`: the family plain-text subtitles are drawn in; null for the engine's own ([properties]). A
 *   `sub-font` line of the user's mpv.conf wins over it, as over every value here ([MpvUserConfig]).
 */
public data class SubtitleStyle(
    val fontSize: Double,
    val color: String,
    val outlineSize: Double,
    val outlineColor: String,
    val borderStyle: String,
    val backColor: String,
    val shadowOffset: Double,
    val bold: Boolean,
    val lift: Double,
    val assOverride: String,
    val italic: Boolean = false,
    val useMargins: Boolean = false,
    val font: String? = null,
) {
    /**
     * The mpv properties of this style, as `name` to value; `sub-pos` is [position]'s and `sub-use-margins` the
     * engine's ([useMargins]). [engineFont] is `sub-font` while the style names no [font]: mpv's own `sans-serif`
     * (which the platform's font provider resolves), or the family of fonts the engine ships with its subtitle fonts.
     */
    public fun properties(engineFont: String = MPV_FONT): Map<String, String> = linkedMapOf(
        "sub-ass-override" to if (assOverride == ASS_NONE) ASS_STYLES_KEPT else assOverride,
        "sub-font" to (font ?: engineFont),
        "sub-font-size" to number(fontSize),
        "sub-color" to color,
        "sub-outline-size" to number(outlineSize),
        "sub-outline-color" to outlineColor,
        "sub-border-style" to borderStyle,
        "sub-back-color" to backColor,
        "sub-shadow-offset" to number(shadowOffset),
        "sub-bold" to yesNo(bold),
        "sub-italic" to yesNo(italic),
    )

    /**
     * mpv's `sub-pos` for the subtitle mpv shows in [codec] (`current-tracks/sub/codec`; null for none): its own place
     * ([lift]) or, while the player's controls cover [controlsLift] of the surface's height from the bottom
     * (`PlayerEngine.setSubtitleLift`), at least above the part of them over [frame], the frame mpv places the
     * subtitles in ([SubtitleFrame.lift]). 100 is their own place, every point less lifts them by 1 % of the frame's
     * height. Under an [assOverride] of [ASS_NONE] the lift applies to plain-text subtitles only: styled (ASS/SSA) and
     * image subtitles stay at the file's place (100) until the controls lift them.
     */
    public fun position(controlsLift: Double, frame: SubtitleFrame, codec: String? = null): Double {
        val own = if (assOverride == ASS_NONE && drawnAsTheFileStylesIt(codec)) 100.0 else 100.0 * (1.0 - lift.coerceIn(-0.5, 1.0))
        val clear = frame.lift(controlsLift)
        if (clear <= 0.0) return own
        return minOf(own, 100.0 * (1.0 - clear.coerceAtMost(1.0)))
    }

    /**
     * This style with [system]'s parts, for an app that follows the system's caption style while its own settings
     * keep their default look: the size scaled, the text, background and edge colours, the edge and the font. A
     * background of alpha 0 draws no box. An outline keeps this style's size; a shadow falls [SHADOW_OFFSET] in the
     * edge colour, without an outline, and only without a box, whose colour mpv's one back colour then is.
     */
    public fun drawnAs(system: SystemCaptionStyle): SubtitleStyle {
        val background = system.backgroundColor
        val box = if (background == null) borderStyle == BACKGROUND_BOX else background ushr 24 != 0
        val backColor = if (background == null) backColor else argb(background)
        val edgeColor = system.edgeColor?.let(::argb) ?: outlineColor
        val shadow = system.edge == CaptionEdge.SHADOW && !box
        return copy(
            fontSize = rounded((fontSize * system.textScale).coerceAtLeast(1.0)),
            color = system.textColor?.let(::argb) ?: color,
            outlineSize = if (system.edge == null || system.edge == CaptionEdge.OUTLINE) outlineSize else 0.0,
            outlineColor = edgeColor,
            borderStyle = if (box) BACKGROUND_BOX else OUTLINE,
            backColor = if (shadow) edgeColor else backColor,
            shadowOffset = if (shadow) SHADOW_OFFSET else if (box) shadowOffset else 0.0,
            font = system.font ?: font,
        )
    }

    public companion object {
        /** The picture height mpv's scaled pixels are pixels of: a size of 72 is a tenth of the picture's height. */
        public const val SCALED_HEIGHT: Double = 720.0

        /** mpv's `sub-margin-y` default: bottom subtitles' distance from the bottom edge in their own place. */
        public const val MARGIN_Y: Double = 34.0

        /** mpv's `sub-font-size` default. */
        public const val FONT_SIZE: Double = 38.0

        /** mpv's `sub-outline-size` default. */
        public const val THIN_OUTLINE: Double = 1.65

        /** mpv's `sub-shadow-offset` in its own `sub-box` profile: the box's margin around the text. */
        public const val BOX_MARGIN: Double = 4.0

        /** mpv's `sub-back-color` default (black at 175 of 255), kept while no box is drawn. */
        public const val DEFAULT_BACK_COLOR: String = "#AF000000"

        /** How far a system caption style's shadow falls ([drawnAs]). */
        public const val SHADOW_OFFSET: Double = 2.0

        public const val OUTLINE: String = "outline-and-shadow"
        public const val BACKGROUND_BOX: String = "background-box"
        public const val ASS_KEEP: String = "scale"
        public const val ASS_FORCE: String = "force"
        public const val ASS_NONE: String = "no"

        /** mpv's own look: white text in a thin black outline, no box and no shadow, styled subtitles left alone. */
        public val DEFAULT: SubtitleStyle = SubtitleStyle(
            fontSize = FONT_SIZE,
            color = "#FFFFFFFF",
            outlineSize = THIN_OUTLINE,
            outlineColor = "#FF000000",
            borderStyle = OUTLINE,
            backColor = DEFAULT_BACK_COLOR,
            shadowOffset = 0.0,
            bold = false,
            lift = 0.0,
            assOverride = ASS_KEEP,
        )

        /**
         * [value] as mpv's colour: `#RRGGBB` or `#AARRGGBB`, the `#` optional, in upper case; [fallback] for anything
         * else, which mpv would refuse.
         */
        public fun color(value: String, fallback: String): String {
            val hex = value.removePrefix("#").uppercase()
            return if (HEX_COLOR.matches(hex)) "#$hex" else fallback.uppercase()
        }

        private val HEX_COLOR = Regex("^[0-9A-F]{6}([0-9A-F]{2})?$")

        /**
         * mpv ignores `sub-pos` for styled and image subtitles under `sub-ass-override=no`, so their bottom lines would
         * stay under the player's controls. `yes` applies only the `--sub-ass-*` overrides, which the engine leaves at
         * mpv's defaults, so the file's styling is drawn as under `no`; libass then moves only its bottom lines without
         * a position of their own, and signs, top lines and positioned events stay where the file puts them.
         */
        private const val ASS_STYLES_KEPT = "yes"

        private const val MPV_FONT = "sans-serif"

        /** mpv draws a subtitle in [codec] as the file has it, ASS/SSA or an image, rather than as styled plain text. */
        private fun drawnAsTheFileStylesIt(codec: String?): Boolean = codec?.lowercase() in FILE_STYLED_CODECS

        private val FILE_STYLED_CODECS = setOf(
            "ass", "ssa", "pgs", "pgssub", "hdmv_pgs_subtitle", "dvd_subtitle", "dvdsub", "vobsub", "dvb_sub", "dvbsub",
            "dvb_subtitle",
        )

        /** An ARGB colour as mpv's `#AARRGGBB`. */
        private fun argb(value: Int) = "#" + value.toUInt().toString(16).uppercase().padStart(8, '0')

        private fun yesNo(value: Boolean) = if (value) "yes" else "no"

        /** To 3 decimals, so the values read as written ("41.8", not "41.800000000000004"). */
        private fun rounded(value: Double) = round(value * 1000) / 1000

        private fun number(value: Double): String =
            if (value == round(value)) value.toLong().toString() else rounded(value).toString()
    }
}

/** The edge the system's caption style draws around the letters ([SystemCaptionStyle.edge]). */
public enum class CaptionEdge {
    NONE,

    /** An outline all round (Apple's Uniform). */
    OUTLINE,

    /** A shadow: drop shadow, raised or depressed, which mpv draws alike. */
    SHADOW,
}

/**
 * The caption style the user set in the system (Android's Caption size and style, Apple's Subtitles & Captioning
 * style), for [SubtitleStyle.drawnAs]. Each null is a part the style leaves to the app; the app reads it from the
 * platform (Android's `CaptioningManager`, Apple's `MACaptionAppearance`).
 *
 * @param textScale the text size relative to the app's own: Android's font scale, Apple's relative character size.
 * @param textColor / [backgroundColor] / [edgeColor] ARGB, alpha in the top byte; a [backgroundColor] of alpha 0
 *   draws no background.
 * @param font the family the captions are drawn in.
 */
public data class SystemCaptionStyle(
    val textScale: Double = 1.0,
    val textColor: Int? = null,
    val backgroundColor: Int? = null,
    val edge: CaptionEdge? = null,
    val edgeColor: Int? = null,
    val font: String? = null,
)
