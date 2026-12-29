// Derived from Plezy's MediaCodecQueryTest.kt (https://github.com/edde746/plezy, GPL-3.0); see
// platforms/android/lib/NOTICE.
package com.edde746.mpv

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.MediaCodecInfoBuilder

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [25, 28])
class MediaCodecQueryTest {
    @Test
    fun aQueryBeforeApi29NeverCallsTheApi29HardwareFlag() {
        val codecInfo = MediaCodecInfoBuilder.newBuilder()
            .setName("OMX.qcom.video.decoder.avc")
            .setIsHardwareAccelerated(false)
            .build()

        assertTrue(MediaCodecQuery.isHardwareAccelerated(codecInfo))
    }

    @Test
    fun recognizesKnownPlatformAndFfmpegSoftwareCodecNames() {
        listOf(
            "OMX.google.h264.decoder",
            "OMX.FFMPEG.VIDEO.DECODER",
            "c2.android.avc.decoder",
            "c2.android.av1-dav1d.decoder",
            "c2.ffmpeg.vp9.decoder",
            "vendor.video.sw.decoder",
        ).forEach { name ->
            assertTrue("expected software codec: $name", MediaCodecQuery.isSoftwareCodecName(name))
        }
    }

    @Test
    fun doesNotMisclassifyVendorHardwareCodecNames() {
        listOf(
            "OMX.qcom.video.decoder.avc",
            "OMX.MTK.VIDEO.DECODER.HEVC",
            "c2.qti.avc.decoder",
            "c2.exynos.hevc.decoder",
            "c2.google.av1.decoder",
        ).forEach { name ->
            assertFalse("expected hardware codec: $name", MediaCodecQuery.isSoftwareCodecName(name))
        }
    }

    @Test
    fun fromApi29ThePlatformFlagAndANonSoftwareNameMustAgree() {
        assertFalse(MediaCodecQuery.isHardwareAccelerated(29, true, "c2.ffmpeg.aac.decoder"))
        assertFalse(MediaCodecQuery.isHardwareAccelerated(29, false, "c2.qti.avc.decoder"))
        assertTrue(MediaCodecQuery.isHardwareAccelerated(29, true, "c2.qti.avc.decoder"))
        // Tensor's BigOcean AV1 block (plezy#2272): the platform flag decides.
        assertTrue(MediaCodecQuery.isHardwareAccelerated(33, true, "c2.google.av1.decoder"))
    }

    @Test
    fun beforeApi29TheNameDecides() {
        assertFalse(MediaCodecQuery.isHardwareAccelerated(28, true, "OMX.google.h264.decoder"))
        assertTrue(MediaCodecQuery.isHardwareAccelerated(28, false, "OMX.qcom.video.decoder.avc"))
    }

    @Test
    fun onlyMediatekTvsFromAndroid11DecodeHigh10WithoutAdvertisingIt() {
        assertTrue(MediaCodecQuery.decodesUnlistedAvcHigh10("OMX.MTK.VIDEO.DECODER.AVC", 30, true))
        assertTrue(MediaCodecQuery.decodesUnlistedAvcHigh10("OMX.MTK.VIDEO.DECODER.AVC", 34, true))
        // MT5891 on Android 8 refuses the stream; MT8695 on Android 7 shows green.
        assertFalse(MediaCodecQuery.decodesUnlistedAvcHigh10("OMX.MTK.VIDEO.DECODER.AVC", 29, true))
        // A phone or tablet: the same name on chips nobody checked.
        assertFalse(MediaCodecQuery.decodesUnlistedAvcHigh10("OMX.MTK.VIDEO.DECODER.AVC", 34, false))
        // Wrong colours without an error on Amlogic (plezy#2065), a refusal on the others.
        listOf(
            "c2.amlogic.avc.decoder",
            "OMX.amlogic.avc.decoder.awesome",
            "OMX.Nvidia.h264.decode",
            "c2.exynos.h264.decoder",
            "OMX.MTK.VIDEO.DECODER.AVC.secure",
            "OMX.MTK.VIDEO.DECODER.HEVC",
        ).forEach { name ->
            assertFalse("expected software decode: $name", MediaCodecQuery.decodesUnlistedAvcHigh10(name, 34, true))
        }
    }

    @Test
    fun mapsGatedCodecsToTheMimeTypesDecodersAdvertise() {
        assertEquals(
            mapOf("hevc" to true, "av1" to true),
            MediaCodecQuery.hardwareVideoDecodeSupport(setOf("video/avc", "video/hevc", "video/av01", "audio/mp4a-latm")),
        )
        assertEquals(
            mapOf("hevc" to true, "av1" to false),
            MediaCodecQuery.hardwareVideoDecodeSupport(setOf("video/avc", "video/hevc")),
        )
    }

    @Test
    fun warmUpReadsTheCodecListOnceOnItsOwnDaemonThread() {
        fun readers() = Thread.getAllStackTraces().keys.filter { it.name == "mpv-codec-query" }
        val before = readers().size

        MediaCodecQuery.warmUp()
        MediaCodecQuery.warmUp()

        val started = readers()
        assertTrue("a second warm-up started a second read", started.size - before <= 1)
        for (thread in started) {
            assertTrue("the read would keep the process alive", thread.isDaemon)
            thread.join(10_000)
            assertFalse("the read never finished", thread.isAlive)
        }
        // Robolectric's codec list is empty: what a query answers once the warm-up has read it.
        assertFalse(MediaCodecQuery.hardwareAv1)
    }
}
