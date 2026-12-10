package dev.edde746.mpv.engine.android

import dev.edde746.mpv.engine.DynamicRange
import dev.edde746.mpv.engine.VideoInfo
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The video decoder waits at `on_preloaded` only for the open that armed the hold, and only until that open's release:
 * a hold that leaks into another open delays its picture by the whole hold timeout.
 */
class DecoderHoldGateTest {
    private val answers = mutableListOf<Pair<Long, VideoInfo?>>()

    /** Arms [token] for load [token], whose loadfile went to mpv. */
    private fun DecoderHoldGate.armRecording(token: Long) {
        armOnly(token)
        onLoad(token)
        onLoadfile(token)
    }

    private fun DecoderHoldGate.armOnly(token: Long) = arm(token) { answers += token to it }

    private val video = VideoInfo(3840, 2160, null, 23.976, DynamicRange.SDR)

    @Test
    fun aHeldDecoderWaitsForItsOwnTokensRelease() {
        val gate = DecoderHoldGate()
        gate.armRecording(1)
        gate.onFileStarted()

        val hold = gate.take()!!
        hold.answer(video)
        assertEquals(listOf<Pair<Long, VideoInfo?>>(1L to video), answers)

        gate.release(2)
        assertFalse(hold.released.isCompleted)
        gate.release(1)
        assertTrue(hold.released.isCompleted)
        // Taken once: the next file of the same open is not held.
        assertNull(gate.take())
    }

    @Test
    fun aNewerArmSupersedesTheArmedOneAndOutlivesItsRelease() {
        val gate = DecoderHoldGate()
        gate.armRecording(1)
        gate.armRecording(2)
        assertEquals(listOf<Pair<Long, VideoInfo?>>(1L to null), answers)

        // The superseded open's late release must not cancel the newer arm.
        gate.release(1)
        assertEquals(2L, gate.take()!!.token)
    }

    @Test
    fun anArmIsCancelledByItsOwnFileEndingNotThePreviousOnes() {
        val gate = DecoderHoldGate()
        gate.armRecording(1)
        // The file the open replaces ends before the armed file starts.
        gate.onFileEnded()
        assertTrue(answers.isEmpty())

        gate.onFileStarted()
        // The armed file failed before its hook.
        gate.onFileEnded()
        assertEquals(listOf<Pair<Long, VideoInfo?>>(1L to null), answers)
        assertNull(gate.take())
    }

    @Test
    fun aLoadFailingBeforeMpvTookItsFileAnswersItsArm() {
        val gate = DecoderHoldGate()
        gate.armOnly(1)
        gate.onLoad(10)
        // Another load's failure is not this one's.
        gate.onLoadRefused(9)
        assertTrue(answers.isEmpty())
        // A document that didn't open, or an option mpv refused: no loadfile went.
        gate.onLoadRefused(10)
        assertEquals(listOf<Pair<Long, VideoInfo?>>(1L to null), answers)
        assertNull(gate.take())
    }

    @Test
    fun aLoadfileMpvRefusedAnswersItsArm() {
        val gate = DecoderHoldGate()
        gate.armOnly(1)
        gate.onLoad(10)
        gate.onLoadfile(10)
        gate.onLoadRefused(10)
        assertEquals(listOf<Pair<Long, VideoInfo?>>(1L to null), answers)
        assertNull(gate.take())
    }

    @Test
    fun aLaterLoadNeverTakesAnEarlierLoadsArm() {
        val gate = DecoderHoldGate()
        gate.armOnly(1)
        gate.onLoad(10)
        // Load 10 waits (for the host's Surface) and load 11, armed for by nobody, replaces it.
        gate.onLoad(11)
        assertEquals(listOf<Pair<Long, VideoInfo?>>(1L to null), answers)
        gate.onLoadfile(11)
        gate.onFileStarted()
        assertNull(gate.take())
    }

    @Test
    fun theHookOfAFileBeforeTheLoadfileLeavesTheArmToItsLoad() {
        val gate = DecoderHoldGate()
        gate.armOnly(1)
        gate.onLoad(10)
        // The playing file's playlist opens its next entry before load 10's loadfile runs.
        gate.onFileStarted()
        assertNull(gate.take())
        gate.onFileEnded()
        assertTrue(answers.isEmpty())

        gate.onLoadfile(10)
        gate.onFileStarted()
        assertEquals(1L, gate.take()!!.token)
    }

    @Test
    fun anArmNoLoadOwnsIsNeverTaken() {
        val gate = DecoderHoldGate()
        gate.armOnly(1)
        gate.onFileStarted()
        assertNull(gate.take())
    }

    @Test
    fun aReleaseBeforeTheHookCancelsTheArm() {
        val gate = DecoderHoldGate()
        gate.armRecording(1)
        gate.release(1)
        assertEquals(listOf<Pair<Long, VideoInfo?>>(1L to null), answers)
        assertNull(gate.take())
    }

    @Test
    fun closeAnswersTheArmLetsTheHeldDecoderGoAndRefusesNewArms() {
        val gate = DecoderHoldGate()
        gate.armRecording(1)
        val held = gate.take()!!
        gate.armRecording(2)

        gate.close()
        assertTrue(held.released.isCompleted)
        assertEquals(listOf<Pair<Long, VideoInfo?>>(2L to null), answers)

        gate.armRecording(3)
        assertEquals(listOf<Pair<Long, VideoInfo?>>(2L to null, 3L to null), answers)
        assertNull(gate.take())
    }

    @Test
    fun aFinishedHoldIgnoresItsLateRelease() {
        val gate = DecoderHoldGate()
        gate.armRecording(1)
        val first = gate.take()!!
        gate.finish(first)
        gate.armRecording(2)
        val second = gate.take()!!

        gate.release(1)
        assertFalse(second.released.isCompleted)
    }
}
