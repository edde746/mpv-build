package dev.edde746.mpv.engine.android

import dev.edde746.mpv.engine.MpvRedactor
import org.junit.Test
import kotlin.test.assertEquals

/**
 * The redactor on Android's regex engine (ICU), which is stricter than the JVM's: a pattern the JVM compiles can fail
 * to compile here, and every engine's log goes through the redactor.
 */
class RedactionDeviceTest {
    @Test
    fun credentialHeadersLoseTheirWholeValueOnAndroid() {
        val redactor = MpvRedactor()
        val lines = listOf(
            "Proxy-Authorization: Negotiate s3cretE" to "Proxy-Authorization: …",
            """Set property: http-header-fields="User-Agent: Player/1,Cookie: sid=s3cretL,X-Plex-Token: s3cretM" -> 1"""
                to """Set property: http-header-fields="User-Agent: Player/1,Cookie: …,X-Plex-Token: …" -> 1""",
            """{"headers": ["X-Api-Key: s3cretH"]}""" to """{"headers": ["X-Api-Key: …"]}""",
        )
        for ((line, redacted) in lines) assertEquals(redacted, redactor.redact(line), line)
    }
}
