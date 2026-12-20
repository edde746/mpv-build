package dev.edde746.mpv.engine.jvm

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Modifier
import dev.composedcomp.DirectCompositionWindowScope

/**
 * The video of [engine], filling its bounds. Place it under the player controls in [window], the compose-dcomp window
 * the engine plays into (`runDirectCompositionWindow`'s scope):
 *
 * - Windows: mpv renders into a native child window covering the window's client area, under the whole Compose layer.
 * - Linux (Wayland): mpv renders into a Wayland subsurface under the window's surface, over this element's bounds; the
 *   element is black until mpv's first frame.
 *
 * The element clears what Compose drew under it, so the video shows through it and under everything drawn after it.
 * The engine starts mpv once this has been composed. The video lives on the window: [MpvPlayerEngine.release] the
 * engine, and on Linux let [MpvPlayerEngine.awaitReleased] answer, before the window closes.
 */
@Composable
public fun MpvVideoSurface(engine: MpvPlayerEngine, window: DirectCompositionWindowScope, modifier: Modifier = Modifier) {
    LaunchedEffect(engine, window) { engine.attach(window) }
    engine.host.Content(window, modifier.fillMaxSize())
}
