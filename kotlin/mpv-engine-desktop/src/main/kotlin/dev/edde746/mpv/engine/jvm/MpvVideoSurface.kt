package dev.edde746.mpv.engine.jvm

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.key
import androidx.compose.ui.Modifier
import dev.composedcomp.DirectCompositionWindowScope

/**
 * The video of [engine], filling its bounds. Place it under the player controls in [window], the compose-dcomp window
 * the engine plays into (`runDirectCompositionWindow`'s scope):
 *
 * - Windows: mpv renders into a native child window covering the window's client area, under the whole Compose layer.
 * - Linux (Wayland): mpv renders into a Wayland subsurface under the window's surface, over this element's bounds.
 *
 * The element clears what Compose drew under it, so the video shows through it and under everything drawn after it; it
 * is black until the video can show (Windows: the child window exists and fills the window; Linux: mpv's first frame).
 * The engine starts mpv once this has been composed; after [MpvPlayerEngine.release] it attaches nothing. An engine
 * plays into one window, the first it is shown in, for its whole life: another window takes another engine. The video
 * lives on the window: close the window only once [MpvPlayerEngine.awaitReleased] answers [ReleaseOutcome.RELEASED].
 *
 * Compose it only once the window's `onReady` has returned. A failure before that ends the window without
 * `onCloseRequest`, so there is no moment to release the engine, and its video would outlive the window.
 */
@Composable
public fun MpvVideoSurface(engine: MpvPlayerEngine, window: DirectCompositionWindowScope, modifier: Modifier = Modifier) {
    // Another engine or window is another video: none of the last one's effects carry over.
    key(engine, window) {
        LaunchedEffect(Unit) { engine.attach(window) }
        engine.host.Content(window, modifier.fillMaxSize())
    }
}
