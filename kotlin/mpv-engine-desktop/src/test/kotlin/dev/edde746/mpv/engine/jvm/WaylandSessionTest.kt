package dev.edde746.mpv.engine.jvm

import java.awt.Frame
import java.awt.GraphicsEnvironment
import kotlin.test.Test
import kotlin.test.assertNull
import org.junit.Assume.assumeFalse

class WaylandSessionTest {
    /** Outside a Wayland session a window has no portal parent: the portal's dialog opens unattached, and nothing fails. */
    @Test
    fun aWindowOutsideAWaylandSessionHasNoPortalParent() {
        assumeFalse("no window without a display", GraphicsEnvironment.isHeadless())
        assumeFalse("a Wayland session", WaylandSession.active)
        val frame = Frame()
        try {
            assertNull(WaylandSession.portalParent(frame))
        } finally {
            frame.dispose()
        }
    }
}
