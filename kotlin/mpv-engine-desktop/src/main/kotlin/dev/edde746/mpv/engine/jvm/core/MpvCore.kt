package dev.edde746.mpv.engine.jvm.core

import dev.edde746.mpv.engine.COMMON_MPV_OPTIONS
import dev.edde746.mpv.engine.jvm.MpvNatives
import dev.edde746.mpv.engine.jvm.internal.ffi.MpvFfi
import dev.edde746.mpv.engine.jvm.internal.ffi.mpv_node
import dev.edde746.mpv.engine.jvm.internal.ffi.mpv_node_list
import dev.edde746.mpv.engine.jvm.os.Win32
import dev.edde746.mpv.engine.jvm.os.utf8
import java.lang.foreign.Arena
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout

/**
 * One libmpv handle over the jextract bindings. Not thread-safe by itself: the engine calls it from its own thread
 * only, except [wakeup], which libmpv allows from any thread.
 *
 * On Windows a core holds COM's multithreaded apartment open from its creation until [terminateDestroy] returns
 * ([mtaHold]). libmpv's WASAPI device listener starts on the thread that first reads `audio-device-list` (the engine's
 * thread: a client's property read runs on the client's thread), which joins the apartment for it, and it stops only
 * as mpv terminates. The engine's thread ends before that; were it the last thread in the apartment, COM would close it
 * and unload MMDevAPI.dll, and the listener's unregister would then call into the unloaded DLL.
 */
internal class MpvCore private constructor(val handle: MemorySegment, private val mtaHold: MemorySegment? = null) {

    fun setOption(name: String, value: String): Int = Arena.ofConfined().use { a ->
        MpvFfi.mpv_set_option_string(handle, a.allocateFrom(name), a.allocateFrom(value))
    }

    fun setString(name: String, value: String): Int = Arena.ofConfined().use { a ->
        MpvFfi.mpv_set_property_string(handle, a.allocateFrom(name), a.allocateFrom(value))
    }

    fun setFlag(name: String, value: Boolean): Int = Arena.ofConfined().use { a ->
        val data = a.allocateFrom(ValueLayout.JAVA_INT, if (value) 1 else 0)
        MpvFfi.mpv_set_property(handle, a.allocateFrom(name), MpvFfi.MPV_FORMAT_FLAG(), data)
    }

    fun setDouble(name: String, value: Double): Int = Arena.ofConfined().use { a ->
        val data = a.allocateFrom(ValueLayout.JAVA_DOUBLE, value)
        MpvFfi.mpv_set_property(handle, a.allocateFrom(name), MpvFfi.MPV_FORMAT_DOUBLE(), data)
    }

    fun command(vararg args: String): Int = Arena.ofConfined().use { a -> MpvFfi.mpv_command(handle, argv(a, args)) }

    /**
     * `loadfile` [url] [flags]: mpv's error (negative) or not, and the id of the playlist entry it created
     * (`playlist_entry_id` in its result), null when it created none.
     */
    fun loadfile(url: String, flags: String): Pair<Int, Long?> = Arena.ofConfined().use { a ->
        val result = a.allocate(mpv_node.layout())
        val rc = MpvFfi.mpv_command_ret(handle, argv(a, arrayOf("loadfile", url, flags)), result)
        if (rc < 0) return@use rc to null
        try {
            rc to int64Entry(result, "playlist_entry_id")
        } finally {
            MpvFfi.mpv_free_node_contents(result)
        }
    }

    private fun argv(a: Arena, args: Array<out String>): MemorySegment {
        val argv = a.allocate(ValueLayout.ADDRESS, args.size + 1L)
        args.forEachIndexed { i, s -> argv.setAtIndex(ValueLayout.ADDRESS, i.toLong(), a.allocateFrom(s)) }
        argv.setAtIndex(ValueLayout.ADDRESS, args.size.toLong(), MemorySegment.NULL)
        return argv
    }

    /** The integer [key] of the map [node] (`MPV_FORMAT_NODE_MAP`); null when it isn't a map or has no such integer. */
    private fun int64Entry(node: MemorySegment, key: String): Long? {
        if (mpv_node.format(node) != MpvFfi.MPV_FORMAT_NODE_MAP()) return null
        val list = mpv_node.u.list(mpv_node.u(node)).reinterpret(mpv_node_list.sizeof())
        val count = mpv_node_list.num(list).toLong()
        val keys = mpv_node_list.keys(list).reinterpret(ValueLayout.ADDRESS.byteSize() * count)
        val values = mpv_node_list.values(list).reinterpret(mpv_node.sizeof() * count)
        for (i in 0 until count) {
            if (keys.getAtIndex(ValueLayout.ADDRESS, i).utf8() != key) continue
            val value = mpv_node.asSlice(values, i)
            return if (mpv_node.format(value) == MpvFfi.MPV_FORMAT_INT64()) mpv_node.u.int64(mpv_node.u(value)) else null
        }
        return null
    }

    fun getString(name: String): String? = Arena.ofConfined().use { a ->
        val p = MpvFfi.mpv_get_property_string(handle, a.allocateFrom(name))
        val s = p.utf8()
        if (p.address() != 0L) MpvFfi.mpv_free(p)
        s
    }

    /** A number property as a double (mpv converts an integer one); null when mpv has no value for it now. */
    fun getDouble(name: String): Double? = Arena.ofConfined().use { a ->
        val data = a.allocate(ValueLayout.JAVA_DOUBLE)
        if (MpvFfi.mpv_get_property(handle, a.allocateFrom(name), MpvFfi.MPV_FORMAT_DOUBLE(), data) < 0) null else data.get(ValueLayout.JAVA_DOUBLE, 0)
    }

    /** Sends [name]'s changes in [format] as events with [id]; throws [IllegalStateException] when mpv refuses. */
    fun observe(id: Long, name: String, format: Int) {
        val rc = Arena.ofConfined().use { a -> MpvFfi.mpv_observe_property(handle, id, a.allocateFrom(name), format) }
        check(rc >= 0) { "mpv_observe_property $name: ${errorString(rc)}" }
    }

    /** Sends mpv's log lines from [minLevel] up as events; throws [IllegalStateException] when mpv refuses. */
    fun requestLogMessages(minLevel: String) {
        val rc = Arena.ofConfined().use { a -> MpvFfi.mpv_request_log_messages(handle, a.allocateFrom(minLevel)) }
        check(rc >= 0) { "mpv_request_log_messages $minLevel: ${errorString(rc)}" }
    }

    /** The returned `mpv_event*` stays valid until the next call. */
    fun waitEvent(timeoutSeconds: Double): MemorySegment = MpvFfi.mpv_wait_event(handle, timeoutSeconds)

    fun wakeup() = MpvFfi.mpv_wakeup(handle)

    /**
     * Blocks until mpv has shut down (it may wait on network teardown), then lets the apartment go; callers run it on a
     * throwaway thread.
     */
    fun terminateDestroy() {
        MpvFfi.mpv_terminate_destroy(handle)
        mtaHold?.let(Win32::releaseMta)
    }

    /**
     * A weak client of this initialized core (mpv_create_weak_client), with its own events and log level, for another
     * thread; it never keeps the core alive. It must [destroy] itself once it gets MPV_EVENT_SHUTDOWN, since
     * [terminateDestroy] waits for every client.
     */
    fun createWeakClient(name: String): MpvCore = Arena.ofConfined().use { a ->
        val client = MpvFfi.mpv_create_weak_client(handle, a.allocateFrom(name))
        check(client.address() != 0L) { "mpv_create_weak_client failed" }
        MpvCore(client)
    }

    /** Closes this client ([createWeakClient]'s) without terminating the core. */
    fun destroy() = MpvFfi.mpv_destroy(handle)

    companion object {
        /**
         * Creates, configures and initializes a core: the options every engine sets ([COMMON_MPV_OPTIONS]), then
         * [options], which win over them; then [setUp] on the initialized core. Throws with mpv's reason when a step
         * fails ([IllegalStateException], or what [setUp] throws), and destroys the core. The first core loads libmpv
         * ([MpvNatives]).
         */
        fun create(options: Map<String, String>, setUp: (MpvCore) -> Unit = {}): MpvCore {
            MpvNatives.library // fail with the setup hint rather than an ExceptionInInitializerError from MpvFfi
            val mta = if (System.getProperty("os.name").startsWith("Windows")) Win32.holdMta() else null
            val handle = MpvFfi.mpv_create()
            if (handle.address() == 0L) {
                mta?.let(Win32::releaseMta)
                error("mpv_create failed (mpv needs the C library's LC_NUMERIC to stay \"C\", see MpvNatives)")
            }
            val core = MpvCore(handle, mta)
            try {
                for ((k, v) in COMMON_MPV_OPTIONS + options) {
                    val rc = core.setOption(k, v)
                    check(rc >= 0) { "mpv option $k=$v: ${errorString(rc)}" }
                }
                val rc = MpvFfi.mpv_initialize(handle)
                check(rc >= 0) { "mpv_initialize: ${errorString(rc)}" }
                setUp(core)
            } catch (t: Throwable) {
                core.terminateDestroy()
                throw t
            }
            return core
        }

        fun errorString(rc: Int): String = MpvFfi.mpv_error_string(rc).utf8() ?: "error $rc"
    }
}
