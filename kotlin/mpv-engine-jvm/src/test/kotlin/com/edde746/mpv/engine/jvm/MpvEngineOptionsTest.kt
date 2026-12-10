package com.edde746.mpv.engine.jvm

import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class MpvEngineOptionsTest {
    /** A log level quieter than warnings would hide the lines the engine's failure reports are made of. */
    @Test
    fun aLogLevelQuieterThanWarningsIsRefused() {
        assertFailsWith<IllegalArgumentException> { MpvEngineOptions { logLevel = "error" } }
        assertEquals("v", MpvEngineOptions { logLevel = "v" }.logLevel)
    }

    @Test
    fun aVolumeTopOutsideMpvsRangeIsRefused() {
        assertFailsWith<IllegalArgumentException> { MpvEngineOptions { volumeMax = 99.0 } }
        assertFailsWith<IllegalArgumentException> { MpvEngineOptions { volumeMax = 1001.0 } }
    }

    /** A copy keeps every value but the ones changed. */
    @Test
    fun aCopyKeepsTheOtherValues() {
        val options = MpvEngineOptions {
            extraOptions = mapOf("mute" to "yes")
            tlsCaFile = Path.of("roots.pem")
            volumeMax = 150.0
        }
        val copy = options.toBuilder().apply { volumeMax = 200.0 }.build()
        assertEquals(mapOf("mute" to "yes"), copy.extraOptions)
        assertEquals(Path.of("roots.pem"), copy.tlsCaFile)
        assertEquals(200.0, copy.volumeMax)
    }
}
