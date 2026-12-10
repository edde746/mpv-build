package dev.edde746.mpv.engine

import kotlin.test.Test
import kotlin.test.assertEquals

class SubtitleStyleTest {
    @Test
    fun theDefaultIsMpvsOwnLookAndLeavesStyledSubtitlesAlone() {
        assertEquals(
            mapOf(
                "sub-ass-override" to "scale",
                "sub-font" to "sans-serif",
                "sub-font-size" to "38",
                "sub-color" to "#FFFFFFFF",
                "sub-outline-size" to "1.65",
                "sub-outline-color" to "#FF000000",
                "sub-border-style" to "outline-and-shadow",
                "sub-back-color" to "#AF000000",
                "sub-shadow-offset" to "0",
                "sub-bold" to "no",
                "sub-italic" to "no",
            ),
            SubtitleStyle.DEFAULT.properties(),
        )
        assertEquals(100.0, SubtitleStyle.DEFAULT.position(0.0, SubtitleFrame.SCREEN), "mpv's own place")
    }

    @Test
    fun theFontIsTheStylesOrElseTheEngines() {
        assertEquals("Bundled Sans", SubtitleStyle.DEFAULT.properties(engineFont = "Bundled Sans")["sub-font"])
        assertEquals("Georgia", SubtitleStyle.DEFAULT.copy(font = "Georgia").properties(engineFont = "Bundled Sans")["sub-font"])
    }

    @Test
    fun aColourMpvWouldRefuseIsTheFallback() {
        assertEquals("#FFEE00", SubtitleStyle.color("#ffee00", "#FFFFFF"))
        assertEquals("#80FFEE00", SubtitleStyle.color("80ffee00", "#FFFFFF"), "eight digits and no hash")
        assertEquals("#FFFFFF", SubtitleStyle.color("yellow", "#ffffff"))
        assertEquals("#000000", SubtitleStyle.color("#12345", "#000000"))
    }

    @Test
    fun aNegativeLiftLowersSubtitlesUntilTheControlsShow() {
        val lowered = SubtitleStyle.DEFAULT.copy(lift = -0.3)
        assertEquals(130.0, lowered.position(0.0, SubtitleFrame.SCREEN), 1e-9)
        assertEquals(75.0, lowered.position(0.25, SubtitleFrame.SCREEN), "above the controls while they show")
        assertEquals(150.0, SubtitleStyle.DEFAULT.copy(lift = -4.0).position(0.0, SubtitleFrame.SCREEN), "mpv's range")
    }

    @Test
    fun underNoOverrideStyledSubtitlesKeepTheFilesPlaceUntilTheControlsLiftThem() {
        val screen = SubtitleFrame.SCREEN
        val raised = SubtitleStyle.DEFAULT.copy(lift = 0.1, assOverride = SubtitleStyle.ASS_NONE)
        assertEquals("yes", raised.properties()["sub-ass-override"], "mpv ignores sub-pos for them under no")
        assertEquals(100.0, raised.position(0.0, screen, "ass"), "the file's own place, as mpv drew it under no")
        assertEquals(100.0, raised.position(0.0, screen, "SSA"))
        assertEquals(100.0, raised.position(0.0, screen, "hdmv_pgs_subtitle"), "an image subtitle")
        assertEquals(80.0, raised.position(0.2, screen, "ass"), "above the controls while they show")
        assertEquals(95.0, raised.position(0.05, screen, "ass"), "lifted only as far as the controls reach")
        assertEquals(90.0, raised.position(0.0, screen, "webvtt"), "plain text takes the style's place")
        assertEquals(90.0, raised.position(0.0, screen, null), "no subtitle shown")
        val scaled = raised.copy(assOverride = SubtitleStyle.ASS_KEEP)
        assertEquals(90.0, scaled.position(0.0, screen, "hdmv_pgs_subtitle"))
    }

    @Test
    fun sizesReadAsWritten() {
        val style = SubtitleStyle.DEFAULT.copy(fontSize = 41.800000000000004, outlineSize = 3.3, shadowOffset = 4.0)
        assertEquals("41.8", style.properties()["sub-font-size"])
        assertEquals("3.3", style.properties()["sub-outline-size"])
        assertEquals("4", style.properties()["sub-shadow-offset"])
    }

    @Test
    fun subtitlesSitAtTheHigherOfTheirLiftAndTheControls() {
        val screen = SubtitleFrame.SCREEN
        val lifted = SubtitleStyle.DEFAULT.copy(lift = 0.1)
        assertEquals(90.0, lifted.position(0.0, screen))
        assertEquals(80.0, lifted.position(0.2, screen), "controls above the lift: above the controls")
        assertEquals(90.0, lifted.position(0.05, screen), "controls under the lifted line: it stays")
        assertEquals(90.0, lifted.position(Double.NaN, screen), "no measured controls")
        assertEquals(0.0, lifted.position(1.5, screen), "never above the top")
        assertEquals(50.0, SubtitleStyle.DEFAULT.copy(lift = 0.5).position(0.2, screen))
        // Placed by the screen, without a lift the controls' lift is the old `100 × (1 − fraction)`.
        assertEquals(75.0, SubtitleStyle.DEFAULT.position(0.25, screen))
    }

    @Test
    fun placedByThePictureSubtitlesClearOnlyTheControlsOverIt() {
        // An iPad in landscape (2064 px tall) with a 16:9 picture between 258 px bands; an upright phone (2400 px)
        // with a 1080 px band in its middle.
        val ipad = SubtitleFrame.picture(2064.0, 258.0, 258.0)
        val phone = SubtitleFrame.picture(2400.0, 660.0, 660.0)
        assertEquals(100.0, SubtitleStyle.DEFAULT.position(0.12, ipad), "controls in the band below: no jump")
        assertEquals(100.0, SubtitleStyle.DEFAULT.position(0.25, phone), "controls in the band below: no jump")
        // Controls reaching 361.2 px up cover the picture's bottom 103.2 px: a fifteenth of its 1548 px.
        assertEquals(1.0 / 15, ipad.lift(0.175), 1e-9)
        assertEquals(100.0 * (1 - 1.0 / 15), SubtitleStyle.DEFAULT.position(0.175, ipad), 1e-9)
        // A picture filling the height (a phone in landscape): the controls' share as on the screen.
        val filled = SubtitleFrame.picture(1080.0, 0.0, 0.0)
        assertEquals(75.0, SubtitleStyle.DEFAULT.position(0.25, filled))
        assertEquals(SubtitleStyle.DEFAULT.position(0.25, SubtitleFrame.SCREEN), SubtitleStyle.DEFAULT.position(0.25, filled))
        // The style's own lift where the controls lift less, the controls where they lift more.
        val lifted = SubtitleStyle.DEFAULT.copy(lift = 0.1)
        assertEquals(90.0, lifted.position(0.12, ipad), "controls in the band: the style's lift")
        assertEquals(90.0, lifted.position(0.175, ipad), "a fifteenth is less than the style's tenth")
        assertEquals(80.0, lifted.position(0.2, filled), "controls over a fifth of the picture: above them")
    }

    @Test
    fun theFrameTakesItsBandsFromMpvsOsdDimensions() {
        // A band above the picture only (the picture at the surface's bottom): all the controls cover is over it, a
        // share of the shorter picture.
        val topOnly = SubtitleFrame.picture(2000.0, 500.0, 0.0)
        assertEquals(0.2 / 1.5, topOnly.lift(0.1), 1e-9)
        assertEquals(100.0 * (1 - 0.2 / 1.5), SubtitleStyle.DEFAULT.position(0.1, topOnly), 1e-9)
        // A picture zoomed past the surface's bottom edge (negative band): its bottom 100 px are off the surface.
        assertEquals(0.3, SubtitleFrame.picture(1000.0, -100.0, -100.0).lift(0.26), 1e-9)
        // No output size yet: the whole surface.
        assertEquals(SubtitleFrame.SCREEN, SubtitleFrame.picture(0.0, 0.0, 0.0))
        assertEquals(SubtitleFrame.SCREEN, SubtitleFrame.picture(Double.NaN, 0.0, 0.0))
        assertEquals(0.0, SubtitleFrame(100.0, 50.0, 50.0).lift(0.9), "a frame of no height")
        assertEquals(0.0, SubtitleFrame.SCREEN.lift(Double.NaN), "no measured controls")
    }
}
