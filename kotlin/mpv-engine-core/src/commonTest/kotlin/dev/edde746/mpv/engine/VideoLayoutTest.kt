package dev.edde746.mpv.engine

import kotlin.test.Test
import kotlin.test.assertEquals

class VideoLayoutTest {
    @Test
    fun eachFitIsMpvsPanscanOrAspectOverrideWithTheZoomOnTop() {
        assertEquals(
            mapOf("panscan" to "0", "video-aspect-override" to "no", "video-zoom" to "0", "sub-ass-force-margins" to "no"),
            VideoLayout.DEFAULT.properties(surfaceAspect = 16.0 / 9),
        )
        assertEquals(
            mapOf("panscan" to "1", "video-aspect-override" to "no", "video-zoom" to "0", "sub-ass-force-margins" to "yes"),
            VideoLayout(VideoFit.COVER).properties(surfaceAspect = 16.0 / 9),
        )
        assertEquals(
            mapOf("panscan" to "0", "video-aspect-override" to "2.1667", "video-zoom" to "0.585", "sub-ass-force-margins" to "yes"),
            VideoLayout(VideoFit.FILL, zoom = 1.5).properties(surfaceAspect = 2340.0 / 1080),
        )
        assertEquals("no", VideoLayout(VideoFit.FILL).properties(surfaceAspect = null)["video-aspect-override"], "a fill waits for the surface's size")
        assertEquals(
            mapOf("panscan" to "0", "video-aspect-override" to "no", "video-zoom" to "-1", "sub-ass-force-margins" to "no"),
            VideoLayout(zoom = 0.5).properties(surfaceAspect = 1.0),
        )
    }

    /** mpv gives a picture its aspect before it turns it: a phone's upright video fills by the surface's shape on its side. */
    @Test
    fun aFillOfAPictureMpvTurnsByAQuarterTakesTheSurfacesShapeOnItsSide() {
        fun override(rotate: Int, fit: VideoFit = VideoFit.FILL): String? {
            val params = """{"pixelformat":"yuv420p","w":1920,"h":1080,"dw":1920,"dh":1080,"rotate":$rotate}"""
            return VideoLayout(fit).properties(surfaceAspect = 1.6, sideways = MpvState.sideways(params) == true)["video-aspect-override"]
        }
        assertEquals("0.625", override(90))
        assertEquals("0.625", override(270))
        assertEquals("1.6", override(0))
        assertEquals("1.6", override(180))
        assertEquals("no", override(90, VideoFit.CONTAIN))
    }

    @Test
    fun theZoomKeepsToWholePercentWithinItsRange() {
        assertEquals(1.0, VideoLayout.normalizeZoom(1.004))
        assertEquals(1.24, VideoLayout.normalizeZoom(1.236))
        assertEquals(2.0, VideoLayout.normalizeZoom(3.0))
        assertEquals(0.5, VideoLayout.normalizeZoom(0.0))
        assertEquals(1.0, VideoLayout.normalizeZoom(Double.NaN))
    }
}
