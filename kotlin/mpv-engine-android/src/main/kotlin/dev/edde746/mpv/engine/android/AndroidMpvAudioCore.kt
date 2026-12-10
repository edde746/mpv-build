package dev.edde746.mpv.engine.android

import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import com.edde746.mpv.EndFileReason
import com.edde746.mpv.LogLevel
import com.edde746.mpv.MpvEvent
import com.edde746.mpv.MpvPlayer
import com.edde746.mpv.PropertyChange
import com.edde746.mpv.PropertyFormat
import dev.edde746.mpv.engine.AudioPlayer
import dev.edde746.mpv.engine.ContentFds
import dev.edde746.mpv.engine.EngineLogger
import dev.edde746.mpv.engine.MpvAudioCore
import dev.edde746.mpv.engine.MpvAudioCoreListener
import dev.edde746.mpv.engine.MpvAudioPlayer
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException

/**
 * A music player on Android ([AudioPlayer]): a dedicated audio-only mpv (its own handle, never a video engine's) on
 * Android's audio outputs, with `content://` documents opened as descriptors. Of [options] it takes
 * [AndroidEngineOptions.extraOptions] (last: a test run's `mute=yes`), [AndroidEngineOptions.tlsCaFile] (the app's
 * roots by default, as the video engine), [AndroidEngineOptions.logLevel] (`warn` by default) and
 * [AndroidEngineOptions.log].
 */
public fun androidAudioPlayer(context: Context, options: AndroidEngineOptions = AndroidEngineOptions.DEFAULT): AudioPlayer = MpvAudioPlayer(
    AndroidMpvAudioCore(context, options),
    platformOptions = mapOf("ao" to "audiotrack,opensles") + options.extraOptions,
    contentFds = AndroidContentFds(context),
)

/**
 * [MpvAudioCore] over mpv-android's [MpvPlayer]. Every call into mpv runs on one thread of its own, in call order
 * (mpv-android refuses the main thread, and `close` blocks through the audio output's teardown); answers come on it,
 * mpv's reports on mpv-android's dispatcher.
 */
internal class AndroidMpvAudioCore(context: Context, private val options: AndroidEngineOptions) : MpvAudioCore {
    private val appContext = context.applicationContext
    private val log = options.log
    private val executor: ExecutorService = Executors.newSingleThreadExecutor { Thread(it, "mpv-audio") }

    @Volatile private var player: MpvPlayer? = null
    @Volatile private var listener: MpvAudioCoreListener? = null

    private val callbacks = object : MpvPlayer.Listener {
        override fun onPropertyChange(change: PropertyChange) {
            val value = when (change) {
                is PropertyChange.Str -> change.value
                is PropertyChange.Flag -> if (change.value) "yes" else "no"
                is PropertyChange.Double -> change.value.toString()
                is PropertyChange.Int64 -> change.value.toString()
                else -> null
            }
            listener?.onProperty(change.name, value)
        }

        override fun onEvent(event: MpvEvent) {
            when (event) {
                is MpvEvent.FileLoaded -> listener?.onFileLoaded()
                is MpvEvent.EndFile -> listener?.onEndFile(
                    if (event.reason == EndFileReason.Error) log.redact(event.errorMessage ?: event.error?.name ?: "error") else null,
                )
                is MpvEvent.LogMessage -> {
                    val level = when (event.level) {
                        LogLevel.Fatal, LogLevel.Error -> EngineLogger.Level.ERROR
                        LogLevel.Warn -> EngineLogger.Level.WARN
                        LogLevel.Info -> EngineLogger.Level.INFO
                        else -> EngineLogger.Level.DEBUG
                    }
                    log.log(level, "mpv", null) { "[${event.prefix}] ${event.text}" }
                }
                else -> Unit
            }
        }
    }

    override fun start(options: Map<String, String>, observed: List<String>, listener: MpvAudioCoreListener): String? =
        executor.submit<String?> {
            this.listener = listener
            try {
                val caFile = this.options.tlsCaFile ?: TrustedRoots.pemFile(appContext.cacheDir).path
                val p = MpvPlayer.create(appContext, callbacks) {
                    setLogLevel(this@AndroidMpvAudioCore.options.logLevel ?: "warn")
                    // The roots the app's HTTPS trusts (COMMON_MPV_OPTIONS' tls-verify); the options may override.
                    setOption("tls-ca-file", caFile)
                    for ((name, value) in options) setOption(name, value)
                }
                for (name in observed) p.observeProperty(name, PropertyFormat.String)
                player = p
                try {
                    this.options.events?.onStarted()
                } catch (e: Exception) {
                    log.e(TAG, e) { "The app's started event handler threw" }
                }
                null
            } catch (e: Throwable) {
                // A native library that doesn't load (an ABI the AAR lacks) is a LinkageError: the same failure here.
                if (e !is Exception && e !is LinkageError) throw e
                this.listener = null
                log.e(TAG, e) { "mpv audio core failed to start" }
                log.redact(e.message ?: e.toString())
            }
        }.get()

    override fun command(args: List<String>, done: (String?) -> Unit): Unit = run(done) { it.command(*args.toTypedArray()) }

    override fun setProperty(name: String, value: String, done: (String?) -> Unit): Unit = run(done) { it.setProperty(name, value) }

    override fun getProperty(name: String, done: (String?, String?) -> Unit) {
        submit({ done(null, GONE) }) {
            val p = player ?: return@submit done(null, GONE)
            val value = try {
                p.getString(name)
            } catch (e: Exception) {
                return@submit done(null, log.redact(e.message ?: e.toString()))
            }
            done(value, null)
        }
    }

    override fun setLogLevel(level: String) {
        submit({}) { player?.setLogLevel(level) }
    }

    override fun destroy() {
        listener = null
        submit({}) {
            val p = player
            player = null
            try {
                p?.close()
            } catch (e: Exception) {
                log.w(TAG, e) { "mpv audio core close failed" }
            }
        }
        executor.shutdown()
    }

    /** Runs [block] on mpv's thread; [done] gets null when mpv took it, else why not. */
    private fun run(done: (String?) -> Unit, block: (MpvPlayer) -> Unit) {
        submit({ done(GONE) }) {
            val p = player ?: return@submit done(GONE)
            val error = try {
                block(p)
                null
            } catch (e: Exception) {
                // mpv-build's MpvException carries mpv's reason as its message.
                log.redact(e.message ?: e.toString())
            }
            done(error)
        }
    }

    private fun submit(rejected: () -> Unit, block: () -> Unit) {
        try {
            executor.execute(block)
        } catch (e: RejectedExecutionException) {
            rejected()
        }
    }

    private companion object {
        const val TAG = "MpvAudioCore"
        const val GONE = "the audio core is gone"
    }
}

/** `content://` documents as detached descriptors for mpv's `fdclose://`. */
internal class AndroidContentFds(context: Context) : ContentFds {
    private val resolver = context.applicationContext.contentResolver

    override fun open(uri: String): Int {
        val descriptor = checkNotNull(resolver.openFileDescriptor(Uri.parse(uri), "r")) { "no provider opens the document" }
        return descriptor.detachFd()
    }

    override fun close(fd: Int) {
        ParcelFileDescriptor.adoptFd(fd).close()
    }
}
