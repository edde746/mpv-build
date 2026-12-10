package dev.edde746.mpv.engine.android

import dev.edde746.mpv.engine.DynamicRange
import dev.edde746.mpv.engine.VideoInfo
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The video decoder waits at `on_preloaded` only for the load that armed the hold, and only until that load's release:
 * a hold that leaks into another load delays its picture by the whole hold timeout.
 */
class DecoderHoldGateTest {
    private val answers = mutableListOf<Pair<Long, VideoInfo?>>()

    /** Arms [token] for load [token]. */
    private fun DecoderHoldGate.armRecording(token: Long) {
        armOnly(token)
        onLoad(token)
    }

    private fun DecoderHoldGate.armOnly(token: Long) = arm(token) { answers += token to it }

    private val video = VideoInfo(3840, 2160, null, 23.976, DynamicRange.SDR)

    @Test
    fun aHeldDecoderWaitsForItsOwnTokensRelease() {
        val gate = DecoderHoldGate()
        gate.armRecording(1)

        val hold = gate.take(1)!!
        hold.answer(video)
        assertEquals(listOf<Pair<Long, VideoInfo?>>(1L to video), answers)

        gate.release(2)
        assertFalse(hold.released.isCompleted)
        gate.release(1)
        assertTrue(hold.released.isCompleted)
        // Taken once: the next file of the same load is not held.
        assertNull(gate.take(1))
    }

    @Test
    fun anotherLoadsHookNeverTakesTheHold() {
        val gate = DecoderHoldGate()
        gate.armRecording(2)
        assertNull(gate.take(1), "the replaced load's file")
        assertNull(gate.take(null), "a file of no load")
        assertEquals(2L, gate.take(2)!!.token)
    }

    @Test
    fun aNewerArmSupersedesTheArmedOneAndOutlivesItsRelease() {
        val gate = DecoderHoldGate()
        gate.armRecording(1)
        gate.armRecording(2)
        assertEquals(listOf<Pair<Long, VideoInfo?>>(1L to null), answers)

        // The superseded load's late release must not cancel the newer arm.
        gate.release(1)
        assertEquals(2L, gate.take(2)!!.token)
    }

    @Test
    fun anArmIsCancelledByItsOwnLoadsFileEndingNotAnotherLoads() {
        val gate = DecoderHoldGate()
        gate.armRecording(2)
        // The file load 2 replaces ends.
        gate.onFileEnded(1, redirect = false)
        // A redirect goes on to the playlist's files, which are load 2's.
        gate.onFileEnded(2, redirect = true)
        assertTrue(answers.isEmpty())

        // Load 2's file failed before its hook.
        gate.onFileEnded(2, redirect = false)
        assertEquals(listOf<Pair<Long, VideoInfo?>>(2L to null), answers)
        assertNull(gate.take(2))
    }

    @Test
    fun aLoadFailingBeforeMpvTookItsFileAnswersItsArm() {
        val gate = DecoderHoldGate()
        gate.armOnly(1)
        gate.onLoad(10)
        // Another load's failure is not this one's.
        gate.onLoadRefused(9)
        assertTrue(answers.isEmpty())
        // A document that didn't open, an option or a loadfile mpv refused.
        gate.onLoadRefused(10)
        assertEquals(listOf<Pair<Long, VideoInfo?>>(1L to null), answers)
        assertNull(gate.take(10))
    }

    @Test
    fun aLaterLoadNeverTakesAnEarlierLoadsArm() {
        val gate = DecoderHoldGate()
        gate.armOnly(1)
        gate.onLoad(10)
        // Load 10 waits (for the host's Surface) and load 11, armed for by nobody, replaces it.
        gate.onLoad(11)
        assertEquals(listOf<Pair<Long, VideoInfo?>>(1L to null), answers)
        assertNull(gate.take(11))
    }

    @Test
    fun anArmNoLoadOwnsIsNeverTaken() {
        val gate = DecoderHoldGate()
        gate.armOnly(1)
        assertNull(gate.take(null))
        assertNull(gate.take(1))
    }

    @Test
    fun aReleaseBeforeTheHookCancelsTheArm() {
        val gate = DecoderHoldGate()
        gate.armRecording(1)
        gate.release(1)
        assertEquals(listOf<Pair<Long, VideoInfo?>>(1L to null), answers)
        assertNull(gate.take(1))
    }

    @Test
    fun closeAnswersTheArmLetsTheHeldDecoderGoAndRefusesNewArms() {
        val gate = DecoderHoldGate()
        gate.armRecording(1)
        val held = gate.take(1)!!
        gate.armRecording(2)

        gate.close()
        assertTrue(held.released.isCompleted)
        assertEquals(listOf<Pair<Long, VideoInfo?>>(2L to null), answers)

        gate.armRecording(3)
        assertEquals(listOf<Pair<Long, VideoInfo?>>(2L to null, 3L to null), answers)
        assertNull(gate.take(3))
    }

    @Test
    fun aFinishedHoldIgnoresItsLateRelease() {
        val gate = DecoderHoldGate()
        gate.armRecording(1)
        val first = gate.take(1)!!
        gate.finish(first)
        gate.armRecording(2)
        val second = gate.take(2)!!

        gate.release(1)
        assertFalse(second.released.isCompleted)
    }
}
