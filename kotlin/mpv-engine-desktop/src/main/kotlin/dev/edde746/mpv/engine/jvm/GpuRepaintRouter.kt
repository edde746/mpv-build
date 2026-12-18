package dev.edde746.mpv.engine.jvm

import java.awt.Component
import java.awt.Dimension
import java.awt.Image
import java.awt.Rectangle
import java.awt.Window
import java.util.concurrent.CopyOnWriteArrayList
import javax.swing.JComponent
import javax.swing.RepaintManager
import javax.swing.SwingUtilities

/**
 * Swing's repaint manager while any [WaylandWindow]'s Compose draws on the GPU. Swing keeps one manager for the whole
 * app, and only a manager sees a component's repaints, so there is one router for every such window: a registered
 * panel's repaints ([register]) become a frame of its own GPU layer, and everything else goes to the manager the router
 * replaced, which it puts back once the last panel unregisters ([unregister]).
 *
 * [register] and [unregister] run on the event thread; repaints come from any thread.
 */
internal class GpuRepaintRouter private constructor(private val previous: RepaintManager) : RepaintManager() {
    private class Target(val panel: JComponent, val frame: () -> Unit)

    private val targets = CopyOnWriteArrayList<Target>()

    override fun addDirtyRegion(c: JComponent, x: Int, y: Int, w: Int, h: Int) {
        val target = targets.firstOrNull { SwingUtilities.isDescendingFrom(c, it.panel) }
        if (target != null) target.frame() else previous.addDirtyRegion(c, x, y, w, h)
    }

    override fun addDirtyRegion(window: Window, x: Int, y: Int, w: Int, h: Int) = previous.addDirtyRegion(window, x, y, w, h)

    override fun addInvalidComponent(invalidComponent: JComponent) = previous.addInvalidComponent(invalidComponent)

    override fun removeInvalidComponent(component: JComponent) = previous.removeInvalidComponent(component)

    override fun getDirtyRegion(aComponent: JComponent): Rectangle = previous.getDirtyRegion(aComponent)

    override fun markCompletelyDirty(aComponent: JComponent) = previous.markCompletelyDirty(aComponent)

    override fun markCompletelyClean(aComponent: JComponent) = previous.markCompletelyClean(aComponent)

    override fun isCompletelyDirty(aComponent: JComponent): Boolean = previous.isCompletelyDirty(aComponent)

    override fun validateInvalidComponents() = previous.validateInvalidComponents()

    override fun paintDirtyRegions() = previous.paintDirtyRegions()

    override fun getOffscreenBuffer(c: Component, proposedWidth: Int, proposedHeight: Int): Image? =
        previous.getOffscreenBuffer(c, proposedWidth, proposedHeight)

    override fun getVolatileOffscreenBuffer(c: Component, proposedWidth: Int, proposedHeight: Int): Image? =
        previous.getVolatileOffscreenBuffer(c, proposedWidth, proposedHeight)

    /** Null resets the size to the screens' (Swing's own call when a display changes). */
    override fun setDoubleBufferMaximumSize(d: Dimension?) = previous.setDoubleBufferMaximumSize(d)

    override fun getDoubleBufferMaximumSize(): Dimension = previous.doubleBufferMaximumSize

    override fun setDoubleBufferingEnabled(aFlag: Boolean) {
        // RepaintManager's constructor sets it before previous exists.
        @Suppress("SENSELESS_COMPARISON")
        if (previous != null) previous.isDoubleBufferingEnabled = aFlag
    }

    override fun isDoubleBufferingEnabled(): Boolean = previous.isDoubleBufferingEnabled

    override fun toString(): String = "GpuRepaintRouter(${targets.size} panels, then $previous)"

    companion object {
        /** The router while any panel is registered. */
        @Volatile private var installed: GpuRepaintRouter? = null

        /** [panel]'s repaints become [frame] calls (any thread) until [unregister]; the router goes in first. Event thread. */
        fun register(panel: JComponent, frame: () -> Unit) {
            val router = installed ?: GpuRepaintRouter(RepaintManager.currentManager(panel)).also {
                installed = it
                RepaintManager.setCurrentManager(it)
            }
            router.targets.removeIf { it.panel === panel }
            router.targets += Target(panel, frame)
        }

        /**
         * [panel]'s repaints go back to Swing; after the last panel, the manager the router replaced comes back (unless
         * something replaced the router since, which is left in place). Event thread.
         */
        fun unregister(panel: JComponent) {
            val router = installed ?: return
            router.targets.removeIf { it.panel === panel }
            if (router.targets.isNotEmpty()) return
            installed = null
            if (RepaintManager.currentManager(panel) === router) RepaintManager.setCurrentManager(router.previous)
        }
    }
}
