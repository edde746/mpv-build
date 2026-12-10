package consumer

import com.edde746.mpv.engine.PlayerEngine
import com.edde746.mpv.engine.jvm.MpvPlayerEngine

/** Loads the engine API's and the desktop engine's classes: both modules' jars are on the runtime classpath. */
fun main() {
    val engine = MpvPlayerEngine::class.java
    check(PlayerEngine::class.java.isAssignableFrom(engine)) { "${engine.name} is no PlayerEngine" }
    println("${engine.name} implements ${PlayerEngine::class.java.name}")
}
