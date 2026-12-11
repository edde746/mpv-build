package dev.edde746.mpv.engine.android

import dev.edde746.mpv.engine.MpvLifecycle
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The app's events for what a refused load gave back to the load mpv played on ([MpvLifecycle.keepOutgoing]): one
 * `onFileOpened` per file that opened and one `onPlaying` per first frame, in mpv's order, none folded into another.
 */
class KeptEventsTest {
    private val lifecycle = MpvLifecycle()

    /** The calls [kept] makes, as the engine's lane makes them: `onFileOpened(1)`, `onPlaying`. */
    private fun told(kept: MpvLifecycle.KeptEvents): List<String> {
        val calls = mutableListOf<String>()
        val events = object : MpvEngineEvents {
            override fun onFileOpened(loadId: Long) {
                calls += "onFileOpened($loadId)"
            }

            override fun onPlaying() {
                calls += "onPlaying"
            }
        }
        kept.tellTo { _, call -> call(events) }
        return calls
    }

    /** Load 1, refused load 2 out while [meanwhile] runs, then the refusal. */
    private fun refusedWhile(meanwhile: () -> Unit): MpvLifecycle.KeptEvents {
        lifecycle.load(1)
        lifecycle.load(2)
        meanwhile()
        return lifecycle.keepOutgoing()
    }

    @Test
    fun twoFilesOfThePlaylistThatOpenedMeanwhileAreTwoFileOpenedsInOrder() {
        val kept = refusedWhile {
            repeat(2) {
                lifecycle.startFileOf(1)
                lifecycle.fileLoadedOf(1)
            }
        }
        assertEquals(listOf("onFileOpened(1)", "onFileOpened(1)"), told(kept))
    }

    @Test
    fun opensAndFirstFramesAlternatingKeepTheirOrder() {
        val kept = refusedWhile {
            repeat(2) {
                lifecycle.startFileOf(1)
                lifecycle.fileLoadedOf(1)
                lifecycle.playbackRestartOf(1)
            }
        }
        assertEquals(listOf("onFileOpened(1)", "onPlaying", "onFileOpened(1)", "onPlaying"), told(kept))
    }

    @Test
    fun aLoadMpvTookTellsNothingOfTheFileItReplaced() {
        lifecycle.load(1)
        lifecycle.load(2)
        lifecycle.startFileOf(1)
        lifecycle.fileLoadedOf(1)
        lifecycle.startFileOf(2)
        lifecycle.load(3)
        assertEquals(emptyList(), told(lifecycle.keepOutgoing()), "load 2's file, not yet open")
    }
}
