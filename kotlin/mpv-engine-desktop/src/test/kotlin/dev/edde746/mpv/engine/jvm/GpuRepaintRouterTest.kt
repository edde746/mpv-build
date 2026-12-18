package dev.edde746.mpv.engine.jvm

import java.awt.Dimension
import java.awt.EventQueue
import java.util.Collections
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.RepaintManager
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame

class GpuRepaintRouterTest {
    /** The app's own manager before any GPU window: records the repaints and buffer sizes it gets. */
    private class Recording : RepaintManager() {
        val dirty: MutableList<JComponent> = Collections.synchronizedList(mutableListOf())
        val bufferSizes: MutableList<Dimension?> = Collections.synchronizedList(mutableListOf())

        override fun addDirtyRegion(c: JComponent, x: Int, y: Int, w: Int, h: Int) {
            dirty += c
        }

        override fun setDoubleBufferMaximumSize(d: Dimension?) {
            bufferSizes += d
            super.setDoubleBufferMaximumSize(d)
        }
    }

    private lateinit var original: Recording
    private lateinit var before: RepaintManager
    private val frames: MutableList<String> = Collections.synchronizedList(mutableListOf())

    /** A window's Compose panel, with one component inside it whose repaints are that window's. */
    private class Panel {
        val panel = JPanel()
        val child = JPanel().also { panel.add(it) }
    }

    private val a = Panel()
    private val b = Panel()
    private val elsewhere = JPanel()

    private fun onEdt(block: () -> Unit) = EventQueue.invokeAndWait(block)

    private fun repaint(c: JComponent) = RepaintManager.currentManager(c).addDirtyRegion(c, 0, 0, 1, 1)

    @BeforeTest
    fun install() = onEdt {
        before = RepaintManager.currentManager(elsewhere)
        original = Recording()
        RepaintManager.setCurrentManager(original)
    }

    @AfterTest
    fun restore() = onEdt { RepaintManager.setCurrentManager(before) }

    /** Two GPU windows open: each one's repaints become its own layer's frames, and everything else goes to the app's manager. */
    @Test
    fun twoGpuWindowsEachGetTheirOwnRepaints() {
        onEdt {
            GpuRepaintRouter.register(a.panel) { frames += "a" }
            GpuRepaintRouter.register(b.panel) { frames += "b" }
        }
        repaint(a.child)
        repaint(b.child)
        repaint(a.panel)
        repaint(elsewhere)
        assertEquals(listOf("a", "b", "a"), frames)
        assertEquals(listOf<JComponent>(elsewhere), original.dirty)
        onEdt {
            GpuRepaintRouter.unregister(a.panel)
            GpuRepaintRouter.unregister(b.panel)
        }
    }

    /**
     * A display change while a GPU window is open: Swing's manager resets its buffer size with null
     * (RepaintManager.displayChanged), which the router hands to the app's manager.
     */
    @Test
    fun aDisplayChangeResetsTheAppsManagersBufferSize() {
        onEdt { GpuRepaintRouter.register(a.panel) { frames += "a" } }
        onEdt { RepaintManager.currentManager(elsewhere).setDoubleBufferMaximumSize(null) }
        assertEquals(listOf<Dimension?>(null), original.bufferSizes)
        onEdt { GpuRepaintRouter.unregister(a.panel) }
    }

    /** Closing A then B: B keeps its frames after A goes, and the app's manager is back after B. */
    @Test
    fun closingTheFirstWindowFirstLeavesTheSecondsRoutingThenTheOriginalManager() = closeInOrder(a, b)

    /** Closing B then A: likewise. */
    @Test
    fun closingTheSecondWindowFirstLeavesTheFirstsRoutingThenTheOriginalManager() = closeInOrder(b, a)

    private fun closeInOrder(first: Panel, second: Panel) {
        onEdt {
            GpuRepaintRouter.register(a.panel) { frames += "a" }
            GpuRepaintRouter.register(b.panel) { frames += "b" }
        }
        val secondName = if (second === a) "a" else "b"
        onEdt { GpuRepaintRouter.unregister(first.panel) }
        repaint(first.child)
        repaint(second.child)
        assertEquals(listOf(secondName), frames, "the closed window's layer gets nothing; the open one's still does")
        assertEquals(listOf<JComponent>(first.child), original.dirty, "the closed window's repaints are Swing's again")

        onEdt { GpuRepaintRouter.unregister(second.panel) }
        onEdt { assertSame(original, RepaintManager.currentManager(elsewhere), "the app's manager is back") }
        repaint(second.child)
        assertEquals(listOf(secondName), frames, "no closed window's layer is called any more")
        assertEquals(listOf<JComponent>(first.child, second.child), original.dirty)
    }
}
