package dev.edde746.mpv.engine.jvm.video

/**
 * Which output (an id of the caller's, one per `wl_output`) a surface's refresh rate comes from: the one it entered last
 * and is still on, or left last while it is on none. Before it entered any, the first output with a known rate.
 */
internal class SurfaceOutputs {
    private val rates = LinkedHashMap<Long, Int>()
    private val entered = LinkedHashSet<Long>()
    private var current: Long? = null

    /** The rate in mHz, null while it isn't known. */
    val refreshMilliHz: Int? get() = if (current != null) rates[current] else rates.values.firstOrNull()

    /** [output]'s current mode has the rate [milliHz], 0 for one it doesn't tell. */
    fun mode(output: Long, milliHz: Int) {
        if (milliHz > 0) rates[output] = milliHz else rates.remove(output)
    }

    fun enter(output: Long) {
        entered.remove(output)
        entered.add(output)
        current = output
    }

    fun leave(output: Long) {
        entered.remove(output)
        entered.lastOrNull()?.let { current = it }
    }
}
