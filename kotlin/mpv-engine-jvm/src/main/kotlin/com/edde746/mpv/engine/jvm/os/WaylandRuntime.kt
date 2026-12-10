@file:OptIn(ExperimentalSkikoApi::class)

package com.edde746.mpv.engine.jvm.os

import androidx.compose.ui.awt.ComposePanel
import java.awt.Component
import java.awt.Window
import org.jetbrains.skiko.ExperimentalSkikoApi
import org.jetbrains.skiko.SkikoRenderDelegate
import org.jetbrains.skiko.Version
import org.jetbrains.skiko.swing.SkiaSwingLayer

/**
 * What the Wayland window and video plane reach beyond public API, checked as the app starts ([missing]), so a runtime
 * that lacks any of it fails then, naming it, rather than in the middle of a paint:
 *
 * - JetBrains Runtime's Wayland toolkit (`sun.awt.wl`): the toolkit itself, AWT's `wl_display` (`WLDisplay`), a
 *   window's `wl_surface` (its peer's `WLSurface`) and the output's scale (`WLGraphicsConfig`), through AWT's peer
 *   accessor (`sun.awt.AWTAccessor`); both packages exported to the library (`--add-exports`).
 * - Native access for the library (`--enable-native-access`): libwayland, EGL and libc go through FFM.
 * - Compose's Swing-graphics rendering (`RenderSettings.SwingGraphics`, experimental) and Skiko's private
 *   `SkiaSwingLayer.renderDelegateWithClipping`, which Compose's GPU layer draws through: present in the Compose
 *   Multiplatform and Skiko this library is built against ([COMPOSE], [SKIKO]) and nowhere promised beyond them.
 */
internal object WaylandRuntime {
    /** The Compose Multiplatform release the engine is built against: the module depends on it strictly. */
    const val COMPOSE = "1.12.1"

    /** The Skiko release [COMPOSE] brings. */
    const val SKIKO = "0.150.1"

    /** The JetBrains Runtime the Wayland internals were verified on. */
    const val JBR = "25.0.4.1 (b623.69)"

    private val runtime: String
        get() = "${System.getProperty("java.vm.vendor")} ${System.getProperty("java.runtime.version")}"

    /**
     * Each requirement this JVM misses, as what to change; empty when the Wayland window and video plane can run. Reads
     * classes and members only: AWT doesn't start.
     */
    fun missing(): List<String> = buildList {
        addAll(toolkit())
        val library = WaylandRuntime::class.java.module
        val desktop = Window::class.java.module
        val to = if (library.isNamed) library.name else "ALL-UNNAMED"
        for (pkg in listOf("sun.awt", "sun.awt.wl")) {
            if (!desktop.isExported(pkg, library)) add("the JVM flag --add-exports=java.desktop/$pkg=$to")
        }
        if (!library.isNativeAccessEnabled) add("the JVM flag --enable-native-access=$to")
        addAll(compose())
    }

    /** Throws, naming every requirement this JVM misses ([missing]); the answer is kept, so later calls cost nothing. */
    fun require() {
        val missing = checked
        check(missing.isEmpty()) {
            "the Wayland window and video plane can't run on this JVM ($runtime, Skiko ${skikoVersion()}); they need " +
                missing.joinToString("; ")
        }
    }

    private val checked: List<String> by lazy { missing() }

    private fun toolkit(): List<String> {
        val jbr = "JetBrains Runtime 25 with its Wayland toolkit (verified: $JBR)"
        if (desktopClass("sun.awt.wl.WLToolkit") == null) return listOf("$jbr: this runtime has no sun.awt.wl.WLToolkit")
        val members = listOf(
            "sun.awt.wl.WLDisplay" to "getInstance",
            "sun.awt.wl.WLDisplay" to "getDisplayPtr",
            "sun.awt.wl.WLGraphicsConfig" to "getDisplayScale",
            "sun.awt.wl.WLComponentPeer" to "getSurface",
            "sun.awt.wl.WLSurface" to "getWlSurfacePtr",
            "sun.awt.AWTAccessor" to "getComponentAccessor",
        )
        val absent = members.filter { (cls, method) -> desktopClass(cls)?.methods?.none { it.name == method } ?: true }
            .map { (cls, method) -> "$cls.$method" }
            .toMutableList()
        val accessor = desktopClass("sun.awt.AWTAccessor\$ComponentAccessor")
        if (accessor?.methods?.none { it.name == "getPeer" && it.parameterTypes.contentEquals(arrayOf(Component::class.java)) } != false) {
            absent += "sun.awt.AWTAccessor.ComponentAccessor.getPeer"
        }
        return if (absent.isEmpty()) emptyList() else listOf("$jbr: this runtime's toolkit lacks ${absent.joinToString()}")
    }

    private fun compose(): List<String> {
        val swingGraphics = try {
            Class.forName("androidx.compose.ui.awt.RenderSettings\$SwingGraphics", false, ComposePanel::class.java.classLoader)
            true
        } catch (_: ClassNotFoundException) {
            false
        }
        val delegate = try {
            SkikoRenderDelegate::class.java.isAssignableFrom(SkiaSwingLayer::class.java.getDeclaredField("renderDelegateWithClipping").type)
        } catch (_: NoSuchFieldException) {
            false
        }
        return buildList {
            if (!swingGraphics) add("Compose Multiplatform $COMPOSE (its RenderSettings.SwingGraphics)")
            if (!delegate) add("Skiko $SKIKO, Compose Multiplatform $COMPOSE's (its SkiaSwingLayer.renderDelegateWithClipping)")
        }
    }

    /** The version of the Skiko on the class path. */
    fun skikoVersion(): String = Version.skiko

    /** A java.desktop class by name, not initialized; null when this runtime has none. */
    private fun desktopClass(name: String): Class<*>? = try {
        Class.forName(name, false, null)
    } catch (_: ClassNotFoundException) {
        null
    }
}
