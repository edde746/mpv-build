package dev.edde746.mpv.engine.android

import com.edde746.mpv.GpuVoPolicy
import dev.edde746.mpv.engine.MpvUserConfig
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class CheapRenderTierTest {
    /** What mpv reports for the tier's options with nothing set (`cscale` inherits `scale`: an empty string). */
    private val mpvDefaults = mapOf(
        "scale" to "lanczos",
        "cscale" to "",
        "dscale" to "hermite",
        "dither" to "fruit",
        "tone-mapping" to "auto",
        "correct-downscaling" to "yes",
        "linear-downscaling" to "yes",
        "sigmoid-upscaling" to "yes",
    )

    /** mpv with the user's mpv.conf [conf] applied, through a GL vo session's start and end as the engine runs them. */
    private inner class Session(conf: String) {
        val config = MpvUserConfig.of(conf)
        val mpv = mpvDefaults.toMutableMap().apply { for (option in mpvDefaults.keys) config[option]?.let { put(option, it) } }
        val reads = mutableListOf<String>()
        private var restore = emptyMap<String, String>()

        fun enter() {
            restore = cheapRenderReplacements(
                GpuVoPolicy.CHEAP_RENDER_OPTIONS,
                config::appWrites,
                { option -> reads += option; mpv[option] },
                GpuVoPolicy::isDefaultRenderOption,
            )
            for (option in restore.keys) mpv[option] = GpuVoPolicy.CHEAP_RENDER_OPTIONS.getValue(option)
        }

        fun exit() {
            for ((option, value) in restore) mpv[option] = value
        }
    }

    @Test
    fun withoutAConfigTheWholeTierGoesInAndMpvsDefaultsComeBack() {
        val session = Session("")
        session.enter()
        assertEquals(GpuVoPolicy.CHEAP_RENDER_OPTIONS, session.mpv)
        session.exit()
        assertEquals(mpvDefaults, session.mpv)
    }

    @Test
    fun aLineThatNamesMpvsDefaultKeepsItThroughTheSession() {
        val session = Session("linear-downscaling=yes\n")
        session.enter()
        assertEquals("yes", session.mpv["linear-downscaling"])
        assertEquals("no", session.mpv["correct-downscaling"])
        assertEquals("bilinear", session.mpv["scale"])
        assertFalse("linear-downscaling" in session.reads)
        session.exit()
        assertEquals(mpvDefaults, session.mpv)
    }

    @Test
    fun aLineThatTurnsAnOptionOffKeepsItOffWithoutAReadAndTheRestStillMove() {
        val session = Session("sigmoid-upscaling=no\n")
        session.enter()
        assertEquals("no", session.mpv["sigmoid-upscaling"])
        assertEquals("mobius", session.mpv["tone-mapping"])
        assertFalse("sigmoid-upscaling" in session.reads)
        session.exit()
        assertEquals(mpvDefaults + ("sigmoid-upscaling" to "no"), session.mpv)
    }

    @Test
    fun anOptionOfTheFirstTierSetToItsDefaultStaysAsTheConfigHasIt() {
        val session = Session("scale=lanczos\ndither=fruit\n")
        session.enter()
        assertEquals("lanczos", session.mpv["scale"])
        assertEquals("fruit", session.mpv["dither"])
        assertEquals("bilinear", session.mpv["dscale"])
        session.exit()
        assertEquals(mpvDefaults, session.mpv)
    }

    @Test
    fun aValueSetOutsideTheConfigStaysAndIsNotRestored() {
        // Not in mpv.conf, but no longer mpv's default (a profile, or the app before the GL vo started).
        val session = Session("")
        session.mpv["dscale"] = "mitchell"
        session.enter()
        assertEquals("mitchell", session.mpv["dscale"])
        session.exit()
        assertEquals(mpvDefaults + ("dscale" to "mitchell"), session.mpv)
    }
}
