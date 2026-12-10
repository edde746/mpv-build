package com.edde746.mpv.engine

import kotlin.test.Test
import kotlin.test.assertEquals

/** The system's caption style drawn over a subtitle style ([SubtitleStyle.drawnAs]). */
class SystemCaptionStyleTest {
    private val base = SubtitleStyle.DEFAULT.copy(outlineSize = 3.0, outlineColor = "#000000", font = "Bundled Sans")
    private val yellowOnBlack = SystemCaptionStyle(
        textScale = 1.5,
        textColor = 0xFFFFFF00.toInt(),
        backgroundColor = 0xFF000000.toInt(),
        edge = CaptionEdge.NONE,
        font = "Noto Serif",
    )

    private fun properties(system: SystemCaptionStyle) = base.drawnAs(system).properties()

    @Test
    fun theSystemStyleReplacesTheLook() {
        val style = properties(yellowOnBlack)
        assertEquals("57", style["sub-font-size"], "38 at 1.5 times")
        assertEquals("#FFFFFF00", style["sub-color"])
        assertEquals("#FF000000", style["sub-back-color"])
        assertEquals("background-box", style["sub-border-style"])
        assertEquals("0", style["sub-outline-size"], "no edge")
        assertEquals("Noto Serif", style["sub-font"])
    }

    @Test
    fun placementIsNotPartOfTheLook() {
        val placed = base.copy(lift = 0.2, assOverride = SubtitleStyle.ASS_FORCE, useMargins = true).drawnAs(yellowOnBlack)
        assertEquals(0.2, placed.lift)
        assertEquals(SubtitleStyle.ASS_FORCE, placed.assOverride)
        assertEquals(true, placed.useMargins)
    }

    @Test
    fun partsTheSystemLeavesUnsetStayTheStyles() {
        val style = properties(SystemCaptionStyle(textColor = 0x80FFFFFF.toInt()))
        assertEquals("#80FFFFFF", style["sub-color"], "the text at half opacity")
        assertEquals("38", style["sub-font-size"])
        assertEquals("3", style["sub-outline-size"])
        assertEquals("#000000", style["sub-outline-color"])
        assertEquals("outline-and-shadow", style["sub-border-style"])
        assertEquals("Bundled Sans", style["sub-font"])
        val clear = properties(SystemCaptionStyle(backgroundColor = 0x00FF0000))
        assertEquals("outline-and-shadow", clear["sub-border-style"], "a background of alpha 0 draws none")
        assertEquals("9.5", properties(SystemCaptionStyle(textScale = 0.25))["sub-font-size"])
    }

    @Test
    fun theEdgeIsAnOutlineAShadowOrNone() {
        val red = 0xFFFF0000.toInt()
        val outline = properties(SystemCaptionStyle(edge = CaptionEdge.OUTLINE, edgeColor = red))
        assertEquals("3", outline["sub-outline-size"])
        assertEquals("#FFFF0000", outline["sub-outline-color"])
        assertEquals("0", outline["sub-shadow-offset"])
        val shadow = properties(SystemCaptionStyle(edge = CaptionEdge.SHADOW, edgeColor = red))
        assertEquals("0", shadow["sub-outline-size"])
        assertEquals("2", shadow["sub-shadow-offset"])
        assertEquals("#FFFF0000", shadow["sub-back-color"], "the shadow's colour")
        assertEquals("outline-and-shadow", shadow["sub-border-style"])
        val boxed = properties(SystemCaptionStyle(edge = CaptionEdge.SHADOW, backgroundColor = 0xFF0000FF.toInt()))
        assertEquals("#FF0000FF", boxed["sub-back-color"], "the box keeps mpv's one back colour")
        assertEquals("0", boxed["sub-shadow-offset"])
        assertEquals("0", properties(SystemCaptionStyle(edge = CaptionEdge.NONE))["sub-outline-size"])
    }
}
