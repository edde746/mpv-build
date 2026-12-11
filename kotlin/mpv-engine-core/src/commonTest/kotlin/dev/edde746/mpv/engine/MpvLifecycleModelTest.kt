package dev.edde746.mpv.engine

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * [MpvLifecycle] against a reference model of what loads, refusals and mpv's per-load reports mean, at any depth of
 * refused loads. The current load is the app's newest load not refused, and its state is what mpv reported of that
 * load alone, as a lifecycle that only ever saw that load has it. What mpv reports of a load that isn't current waits
 * with that load: a refusal that makes it current again applies it, and gives each of its file events that then
 * answers true ([MpvLifecycle.KeptEvents]). A current load's file starting ends every load below it.
 *
 * mpv's side keeps to mpv's order: it starts the loads it was sent in the order sent (a later one skips those before
 * it), its file properties are the file it plays, and starting a file stops the one it played.
 *
 * Fixed sequences, then [SEQUENCES] seeded random ones of [STEPS] steps (seeds [SEED], [SEED] + 1, …); a failure names
 * its seed and the steps that led there, so it replays exactly.
 */
class MpvLifecycleModelTest {
    @Test
    fun aStartHeldBelowTwoRefusedLoadsCountsOnceTheyAreRefused() = Model().run {
        val a = load(send = true)
        load(send = false)
        start(a)
        load(send = false)
        refuse()
        refuse()
        loaded(a)
        restart(a)
        assertEquals(a, lifecycle.state.loadId)
        assertTrue(lifecycle.state.loaded, "load $a plays: ${lifecycle.state}")
    }

    @Test
    fun aPlaylistThatWentOnWhileALoadWasOutIsReplayedFileByFile() = Model().run {
        val a = load(send = true)
        start(a)
        loaded(a)
        restart(a)
        load(send = false)
        property("time-pos", 12.0)
        end(a, EOF)
        start(a)
        loaded(a)
        restart(a)
        property("time-pos", 1.0)
        refuse()
        assertTrue(lifecycle.state.loaded)
        assertEquals(1.0, lifecycle.state.positionSeconds)
    }

    @Test
    fun anEndAndItsErrorHeldWhileALoadWasOutComeBackWithTheRefusal() = Model().run {
        val a = load(send = true)
        start(a)
        loaded(a)
        restart(a)
        load(send = false)
        end(a, ERROR)
        refuse()
        assertFalse(lifecycle.state.loaded)
    }

    @Test
    fun aSeekOfAPausedFileWhileTwoLoadsAreOutShowsOnceBothAreRefused() = Model().run {
        val a = load(send = true)
        start(a)
        loaded(a)
        restart(a)
        load(send = false)
        load(send = false)
        property("time-pos", 300.0)
        restart(a)
        refuse()
        refuse()
        assertEquals(300.0, lifecycle.state.positionSeconds)
    }

    @Test
    fun aLoadMpvTookDropsWhatTheLoadsBelowItReported() = Model().run {
        val a = load(send = true)
        start(a)
        val b = load(send = true)
        loaded(a)
        start(b)
        load(send = false)
        refuse()
        assertEquals(b, lifecycle.state.loadId)
        assertFalse(lifecycle.state.loaded)
    }

    @Test
    fun aGivenBackLoadIsSentAndPlays() = Model().run {
        val a = load(send = true)
        start(a)
        loaded(a)
        restart(a)
        val b = load(send = false)
        load(send = false)
        refuse()
        send()
        start(b)
        loaded(b)
        restart(b)
        assertEquals(b, lifecycle.state.loadId)
        assertTrue(lifecycle.state.loaded)
    }

    @Test
    fun randomSequencesOfLoadsRefusalsAndReportsMatchTheModel() {
        repeat(SEQUENCES) { i ->
            val seed = SEED + i
            val model = Model()
            try {
                model.randomSteps(Random(seed), STEPS)
            } catch (e: AssertionError) {
                fail("seed $seed (SEED + $i), steps:\n${model.steps.joinToString("\n")}\n${e.message}")
            }
        }
    }

    /** One of mpv's file events, as the lifecycle under test and a reference take it. */
    private sealed class Event(val name: String) {
        object Start : Event("start")
        object Loaded : Event("file-loaded")
        object Restart : Event("restart")
        class End(val reason: Int) : Event("end $reason")
    }

    /**
     * The app's loads, mpv's files and the lifecycle under test, stepped together; every step checks the lifecycle
     * against the model.
     */
    private class Model {
        val lifecycle = MpvLifecycle()
        val steps = mutableListOf<String>()

        /** The app's loads not refused, oldest first; the last is current. 0 is the state before any load. */
        private val stack = mutableListOf(0L)

        /** Per load in [stack], a lifecycle that saw only that load: what the state is while it is current. */
        private val references = mutableMapOf(0L to MpvLifecycle())

        /** Per load in [stack] but the current one, its file events that answered true there, not told yet. */
        private val untold = mutableMapOf<Long, MutableList<MpvLifecycle.KeptEvent>>()

        /** Loads sent to mpv that it hasn't started, oldest first: starting one skips those before it. */
        private val queued = mutableListOf<Long>()
        private val sent = mutableSetOf<Long>()
        private val started = mutableSetOf<Long>()

        /** The load whose file mpv has; whether that file opened and ended. */
        private var playing: Long? = null
        private var playingLoaded = false
        private var playingEnded = true

        private val current get() = stack.last()

        fun load(send: Boolean): Long {
            val id = lifecycle.nextLoadId()
            step("load $id") {
                lifecycle.load(id)
                untold[current] = mutableListOf()
                stack += id
                references[id] = MpvLifecycle().apply { load(id) }
            }
            if (send) send()
            return id
        }

        /** The current load goes to mpv. */
        fun send() = step("send $current") {
            sent += current
            queued += current
        }

        /** The engine refuses the current load, which mpv never got. */
        fun refuse() = step("refuse") {
            check(stack.size > 1 && current !in sent) { "only a load mpv never got is refused" }
            val kept = lifecycle.keepOutgoing()
            references.remove(stack.removeAt(stack.lastIndex))
            assertEquals(current, kept.loadId, "the load current again")
            assertEquals(untold.remove(current).orEmpty(), kept.events, "the events the refusal gives back")
            if (current in started) cutBelow()
        }

        fun start(load: Long) = step("start $load") {
            repeat(queued.indexOf(load) + 1) { queued.removeAt(0) }
            val replaced = playing
            if (replaced != null && replaced != load && !playingEnded) report(replaced, Event.End(STOP))
            playing = load
            playingLoaded = false
            playingEnded = false
            started += load
            report(load, Event.Start)
        }

        fun loaded(load: Long) = step("file-loaded $load") {
            playingLoaded = true
            report(load, Event.Loaded)
        }

        fun restart(load: Long) = step("restart $load") { report(load, Event.Restart) }

        fun end(load: Long, reason: Int) = step("end $load $reason") {
            playingEnded = true
            report(load, Event.End(reason))
        }

        /** A file property of the file mpv plays. */
        fun property(name: String, value: Any) = step("$name=$value") {
            for (target in listOfNotNull(lifecycle, references[playing])) {
                when (value) {
                    is Double -> target.double(name, value)
                    is Boolean -> target.flag(name, value)
                    else -> error("no format for $value")
                }
            }
        }

        /** mpv's [event] of a file of [load], to the lifecycle under test and to [load]'s reference. */
        private fun report(load: Long, event: Event) {
            val answer = when (event) {
                Event.Start -> lifecycle.startFileOf(load)
                Event.Loaded -> lifecycle.fileLoadedOf(load)
                Event.Restart -> lifecycle.playbackRestartOf(load)
                is Event.End -> false.also { lifecycle.endFileOf(load, event.reason, error(event), MESSAGE) }
            }
            val reference = references[load]
            if (reference == null) {
                assertFalse(answer, "${event.name} of load $load, gone")
                return
            }
            val expected = when (event) {
                Event.Start -> true.also { reference.startFile() }
                Event.Loaded -> reference.fileLoaded()
                Event.Restart -> reference.playbackRestart()
                is Event.End -> false.also { reference.endFile(event.reason, error(event), MESSAGE) }
            }
            if (load == current) {
                assertEquals(expected, answer, "${event.name} of the current load $load")
                if (event == Event.Start) cutBelow()
                return
            }
            assertFalse(answer, "${event.name} of load $load, not current")
            if (!expected) return
            untold.getValue(load) += when (event) {
                Event.Start -> MpvLifecycle.KeptEvent.STARTED
                Event.Loaded -> MpvLifecycle.KeptEvent.OPENED
                else -> MpvLifecycle.KeptEvent.FIRST_FRAME
            }
        }

        private fun error(end: Event.End) = if (end.reason == ERROR) LOADING_FAILED else 0

        /** The current load's file started: no load below it can come back. */
        private fun cutBelow() {
            for (load in stack.dropLast(1)) {
                references.remove(load)
                untold.remove(load)
            }
            stack.retainAll(listOf(current))
        }

        private fun step(name: String, action: () -> Unit) {
            steps += name
            action()
            assertEquals(view(references.getValue(current).state), view(lifecycle.state), "after $name")
        }

        fun randomSteps(random: Random, count: Int) {
            repeat(count) {
                val p = playing
                val choices = buildList<() -> Unit> {
                    add { load(send = random.nextBoolean()) }
                    if (stack.size > 1 && current !in sent) add { refuse() }
                    if (current != 0L && current !in sent) add { send() }
                    if (queued.isNotEmpty()) add { start(queued[random.nextInt(queued.size)]) }
                    if (p != null && !playingEnded && !playingLoaded) add { loaded(p) }
                    if (p != null && !playingEnded && playingLoaded) add { restart(p) }
                    if (p != null && !playingEnded) add { end(p, listOf(EOF, ERROR, STOP).random(random)) }
                    // The next file of its playlist.
                    if (p != null && playingEnded) add { start(p) }
                    if (p != null) {
                        add { property("time-pos", random.nextInt(0, 600).toDouble()) }
                        add { property("duration", random.nextInt(1, 600).toDouble()) }
                        add { property("eof-reached", random.nextBoolean()) }
                    }
                }
                choices.random(random)()
            }
        }

        /** What a load's file makes of the state. */
        private fun view(s: EngineState) =
            listOf(s.loadId, s.loaded, s.playbackRestarts, s.eof, s.error, s.positionSeconds, s.durationSeconds)
    }

    private companion object {
        const val SEED = 20261211L
        const val SEQUENCES = 4_000
        const val STEPS = 60

        // client.h's mpv_end_file_reason values, mpv's MPV_ERROR_LOADING_FAILED and its text.
        const val EOF = 0
        const val STOP = 2
        const val ERROR = 4
        const val LOADING_FAILED = -13
        const val MESSAGE = "loading failed"
    }
}
