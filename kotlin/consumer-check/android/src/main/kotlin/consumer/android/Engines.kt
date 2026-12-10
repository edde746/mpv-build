package consumer.android

import com.edde746.mpv.engine.PlayerEngine
import com.edde746.mpv.engine.android.MpvPlayerEngine

/** Compiles only when the engine API and the Android engine resolve, and the Android engine is a [PlayerEngine]. */
internal val engines: List<Class<out PlayerEngine>> = listOf(MpvPlayerEngine::class.java)
