package com.edde746.mpv

import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.Process
import android.util.Log
import android.view.Surface
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.atomic.AtomicBoolean

/**
 * libavcodec's MediaCodec callback bridge (`libavcodec/jni.h`,
 * `av_jni_set_mediacodec_callback_class`).
 *
 * FFmpeg's Java MediaCodec wrapper needs a Java object to open a codec on a
 * Looper thread and to receive [MediaCodec.Callback] and
 * [MediaCodec.OnFrameRenderedListener] events, and a library cannot ship one;
 * this is that object. `main.cpp` registers the class once, libavcodec
 * instantiates it per decoder with the native codec handle, binds the native
 * methods below with `RegisterNatives`, and calls [release] right before
 * freeing the codec. Nothing in the app calls this class.
 *
 * The object's own Looper thread runs everything of the codec's that needs one,
 * at the priority the NDK gives its codec looper:
 *
 * - [create], [configure] and [start], which the caller waits for. MediaCodec
 *   delivers what it has no Handler for on the Looper of the thread that opened
 *   it, or on the main one when that thread has none, as libavcodec's has none;
 *   a fault there would be the app's ([CodecThread]).
 * - Every callback, through [handler]. A synchronous codec (Android 11 and
 *   below) has none: each event would stop the codec while the app's garbage
 *   collector processes references.
 *
 * [release] serializes against the callbacks: one that observes it is dropped,
 * and once it returns no callback touches native again — the native side frees
 * the handle on that guarantee.
 */
@Suppress("unused")
internal class MediaCodecCallbackBridge(private val codec: Long) :
    MediaCodec.Callback(),
    MediaCodec.OnFrameRenderedListener {
    private val lock = Any()
    private val thread = CodecThread().apply { start() }
    private val callbackHandler = Handler(thread.looper)
    private var released = false

    fun create(arg: String, method: Int): MediaCodec = onThread {
        if (method == CREATE_DECODER_BY_TYPE) MediaCodec.createDecoderByType(arg) else MediaCodec.createByCodecName(arg)
    }

    fun configure(codec: MediaCodec, format: MediaFormat, surface: Surface?, flags: Int) = onThread {
        codec.configure(format, surface, null, flags)
    }

    fun start(codec: MediaCodec) = onThread { codec.start() }

    fun handler(): Handler = callbackHandler

    fun release() {
        synchronized(lock) { released = true }
        thread.quitSafely()
    }

    override fun onInputBufferAvailable(codec: MediaCodec, index: Int) {
        synchronized(lock) {
            if (!released) nativeOnInputAvailable(this.codec, index)
        }
    }

    override fun onOutputBufferAvailable(codec: MediaCodec, index: Int, info: MediaCodec.BufferInfo) {
        synchronized(lock) {
            if (!released) nativeOnOutputAvailable(this.codec, index, info.offset, info.size, info.presentationTimeUs, info.flags)
        }
    }

    override fun onOutputFormatChanged(codec: MediaCodec, format: MediaFormat) {
        synchronized(lock) {
            if (!released) nativeOnFormatChanged(this.codec, format)
        }
    }

    override fun onError(codec: MediaCodec, e: MediaCodec.CodecException) {
        synchronized(lock) {
            if (!released) nativeOnError(this.codec, e.errorCode, e.diagnosticInfo)
        }
    }

    override fun onFrameRendered(codec: MediaCodec, presentationTimeUs: Long, nanoTime: Long) {
        synchronized(lock) {
            if (!released) nativeOnFrameRendered(this.codec, presentationTimeUs, nanoTime)
        }
    }

    /** Runs [block] on the thread and throws here what it throws. */
    private fun <T> onThread(block: () -> T): T {
        val task = FutureTask(block)
        check(callbackHandler.post(task)) { "the codec's thread has ended" }
        try {
            return task.get()
        } catch (e: ExecutionException) {
            throw e.cause ?: e
        }
    }

    /**
     * Outlives one fault of the platform's: NVIDIA's MediaCodec on Android 11 listens for display changes, and throws
     * when the changed display is one the app can't see, such as another app's screen capture. Any other exception
     * ends the thread, and the app, as on every thread.
     */
    private class CodecThread : HandlerThread("libavcodec-mediacodec", Process.THREAD_PRIORITY_VIDEO) {
        override fun run() {
            try {
                return super.run()
            } catch (e: NullPointerException) {
                outlive(e)
            }
            while (true) {
                try {
                    return Looper.loop()
                } catch (e: NullPointerException) {
                    outlive(e)
                }
            }
        }

        private fun outlive(e: NullPointerException) {
            val frame = e.stackTrace.firstOrNull()
            if (frame?.methodName != "onDisplayChanged" || !frame.className.startsWith("android.media.MediaCodec$")) throw e
            if (!logged.getAndSet(true)) Log.w("mpv", "MediaCodec's display listener failed", e)
        }
    }

    companion object {
        private const val CREATE_DECODER_BY_TYPE = 1
        private val logged = AtomicBoolean()

        @JvmStatic private external fun nativeOnInputAvailable(codec: Long, index: Int)

        @JvmStatic private external fun nativeOnOutputAvailable(
            codec: Long,
            index: Int,
            offset: Int,
            size: Int,
            presentationTimeUs: Long,
            flags: Int
        )

        @JvmStatic private external fun nativeOnFormatChanged(codec: Long, format: MediaFormat)

        @JvmStatic private external fun nativeOnError(codec: Long, errorCode: Int, diagnosticInfo: String)

        @JvmStatic private external fun nativeOnFrameRendered(codec: Long, presentationTimeUs: Long, nanoTime: Long)
    }
}
