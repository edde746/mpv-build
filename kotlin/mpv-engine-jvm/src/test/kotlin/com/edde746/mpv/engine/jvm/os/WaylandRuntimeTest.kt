package com.edde746.mpv.engine.jvm.os

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class WaylandRuntimeTest {
    /**
     * The Compose Multiplatform and Skiko this module resolves are the ones whose internals the Wayland window draws
     * through: a version bump fails here first, before a Linux app meets it at start.
     */
    @Test
    fun `the compose and skiko the module is built against carry what the window draws through`() {
        assertEquals(WaylandRuntime.SKIKO, WaylandRuntime.skikoVersion(), "Skiko on the class path; bumping it needs the Wayland window checked again")
        val missing = WaylandRuntime.missing()
        assertTrue(missing.none { "Skiko" in it || "Compose" in it }, "missing: $missing")
    }

    /** The test JVM runs without the toolkit's exports: each flag is named as the app must pass it. */
    @Test
    fun `a jvm without the toolkit exports is told each flag`() {
        val missing = WaylandRuntime.missing()
        assertTrue("the JVM flag --add-exports=java.desktop/sun.awt=ALL-UNNAMED" in missing, "missing: $missing")
        assertTrue("the JVM flag --add-exports=java.desktop/sun.awt.wl=ALL-UNNAMED" in missing, "missing: $missing")
        assertTrue(missing.none { "--enable-native-access" in it }, "the tests run with native access: $missing")

        val failure = assertFailsWith<IllegalStateException> { WaylandRuntime.require() }
        assertTrue(missing.all { it in failure.message.orEmpty() }, "the failure names every one: ${failure.message}")
    }
}
