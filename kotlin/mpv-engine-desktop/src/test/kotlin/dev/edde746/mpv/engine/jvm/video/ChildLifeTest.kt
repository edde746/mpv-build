package dev.edde746.mpv.engine.jvm.video

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ChildLifeTest {
    @Test
    fun theElementTurnsTransparentOnceTheChildExistsAndFillsTheWindow() {
        val life = ChildLife()
        assertFalse(life.showable())
        assertTrue(life.created(fitted = true))
        assertTrue(life.showable())
    }

    /** A child that couldn't be sized to the window would leave part of it a hole: the element stays black. */
    @Test
    fun aChildThatFailedItsFirstFitKeepsTheElementBlack() {
        val life = ChildLife()
        assertFalse(life.created(fitted = false))
        assertFalse(life.showable())
    }

    /** Released with the element composed: the child stays under it (black) and goes as the element leaves. */
    @Test
    fun releasedWhileComposedTheChildGoesWhenTheElementLeaves() {
        val life = ChildLife()
        life.composed()
        life.created(fitted = true)
        assertFalse(life.released())
        assertTrue(life.showable())
        assertTrue(life.disposed())
        assertFalse(life.showable())
    }

    /** Released with no element composed: the child goes at once, and a later element stays black. */
    @Test
    fun releasedWhileNotComposedTheChildGoesAtOnce() {
        val life = ChildLife()
        life.created(fitted = true)
        assertTrue(life.released())
        assertFalse(life.showable())
        life.composed()
        assertFalse(life.showable())
        assertFalse(life.disposed())
    }

    /** A release that comes before the child is made cancels it: nothing is made on a window being let go. */
    @Test
    fun aReleaseBeforeCreationCancelsIt() {
        val life = ChildLife()
        assertTrue(life.mayCreate())
        life.released()
        assertFalse(life.mayCreate())
    }

    /** A creation that lands after the child already went never turns the element transparent. */
    @Test
    fun aStaleCreationAfterTeardownKeepsTheElementBlack() {
        val life = ChildLife()
        assertTrue(life.released())
        assertFalse(life.created(fitted = true))
        assertFalse(life.showable())
    }

    /** Shown again after being hidden, the element leaving a second time destroys the child once only. */
    @Test
    fun theChildGoesOnceWhateverComesAfter() {
        val life = ChildLife()
        life.composed()
        life.disposed()
        life.composed()
        assertFalse(life.released())
        assertTrue(life.disposed())
        life.composed()
        assertFalse(life.disposed())
        assertFalse(life.released())
    }
}
