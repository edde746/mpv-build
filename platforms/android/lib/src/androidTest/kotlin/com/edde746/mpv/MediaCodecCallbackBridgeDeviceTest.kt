package com.edde746.mpv

import android.media.MediaCodec
import android.media.MediaFormat
import android.os.HandlerThread
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** [MediaCodecCallbackBridge]'s thread on the device's Looper and codecs, without libavcodec: no callback runs. */
@RunWith(AndroidJUnit4::class)
class MediaCodecCallbackBridgeDeviceTest {
    private val bridge = MediaCodecCallbackBridge(0)
    private val thread = bridge.handler().looper.thread as HandlerThread
    private val uncaught = AtomicReference<Throwable?>()

    init {
        thread.setUncaughtExceptionHandler { _, error -> uncaught.set(error) }
    }

    private fun post(block: () -> Unit) = assertTrue(bridge.handler().post(block))

    private fun fault(className: String) = NullPointerException().apply {
        stackTrace = arrayOf(StackTraceElement(className, "onDisplayChanged", "MediaCodec.java", 2143)) + stackTrace
    }

    private fun MediaCodecCallbackBridge.open(): MediaCodec {
        val codec = create(MediaFormat.MIMETYPE_AUDIO_AAC, CREATE_DECODER_BY_TYPE)
        val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, 48_000, 2)
        format.setByteBuffer("csd-0", ByteBuffer.wrap(byteArrayOf(0x11, 0x90.toByte())))
        configure(codec, format, null, 0)
        start(codec)
        return codec
    }

    private fun end() {
        bridge.release()
        thread.join(5_000)
        assertFalse("the thread outlived release", thread.isAlive)
    }

    @Test
    fun aCodecOutlivesTheDisplayListenersFault() {
        val codec = bridge.open()
        repeat(2) { post { throw fault("android.media.MediaCodec\$1") } }
        val survived = CountDownLatch(1)
        post { survived.countDown() }
        assertTrue("the exception ended the thread", survived.await(5, TimeUnit.SECONDS))
        assertTrue(codec.dequeueInputBuffer(1_000_000) >= 0)
        codec.stop()
        codec.release()
        end()
        assertNull(uncaught.get())
    }

    @Test
    fun anyOtherExceptionEndsTheThread() {
        val other = fault("com.example.Listener")
        post { throw other }
        thread.join(5_000)
        assertSame(other, uncaught.get())
    }

    @Test
    fun aFailedOpenThrowsOnTheCallerAndTheThreadStillEnds() {
        assertThrows(Exception::class.java) { bridge.create("no.such.decoder", CREATE_BY_NAME) }
        end()
        assertNull(uncaught.get())
    }

    @Test
    fun fiftyCodecsLeaveNoThread() {
        end()
        repeat(50) {
            val bridge = MediaCodecCallbackBridge(0)
            val codec = bridge.open()
            codec.release()
            bridge.release()
            val thread = bridge.handler().looper.thread
            thread.join(5_000)
            assertFalse("a thread outlived release", thread.isAlive)
        }
    }

    private companion object {
        const val CREATE_BY_NAME = 0
        const val CREATE_DECODER_BY_TYPE = 1
    }
}
