package com.edde746.mpv.engine

import kotlin.test.Test
import kotlin.test.assertEquals

class PlaybackOptionsTest {
    private val mib = 1024L * 1024

    @Test
    fun hardwareDecodingOffIsSoftwareOnEveryPlatform() {
        for (decoder in HardwareDecoder.entries) {
            assertEquals(decoder.hwdec, PlaybackOptions.of(true, null, decoder).hwdec, "on: $decoder's own")
            assertEquals("no", PlaybackOptions.of(false, null, decoder).hwdec, "off: software on $decoder")
        }
        assertEquals("no", PlaybackOptions.of(true, null, HardwareDecoder.APPLE_SIMULATOR).hwdec, "a simulator has no hardware decoder")
    }

    @Test
    fun theCacheIsTheChosenSizeAheadAndAThirdOfItBehindWithMpvsOwnWhileAutomatic() {
        val automatic = PlaybackOptions.of(true, null, HardwareDecoder.WINDOWS)
        assertEquals(150 * mib, automatic.demuxerMaxBytes, "mpv's default demuxer-max-bytes")
        assertEquals(50 * mib, automatic.demuxerMaxBackBytes, "mpv's default demuxer-max-back-bytes")
        assertEquals(true, automatic.cacheAutomatic, "an engine may hold less where the device's memory calls for it")

        val large = PlaybackOptions.of(true, 4096, HardwareDecoder.WINDOWS)
        assertEquals(4096 * mib, large.demuxerMaxBytes, "the largest size doesn't overflow")
        assertEquals(4096 * mib / 3, large.demuxerMaxBackBytes)
        assertEquals(false, large.cacheAutomatic, "the chosen size")

        val small = PlaybackOptions.of(true, 16, HardwareDecoder.WINDOWS)
        assertEquals(16 * mib, small.demuxerMaxBytes)
        assertEquals(16 * mib / 3, small.demuxerMaxBackBytes)
    }
}
