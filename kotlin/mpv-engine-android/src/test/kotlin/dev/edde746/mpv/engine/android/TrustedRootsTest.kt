package dev.edde746.mpv.engine.android

import java.nio.file.Files
import java.security.KeyStore
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** mpv's `tls-ca-file` holds exactly the roots the platform's trust manager accepts, in a form OpenSSL reads. */
class TrustedRootsTest {
    private fun platformRoots(): List<X509Certificate> {
        val factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(null as KeyStore?) }
        return factory.trustManagers.filterIsInstance<X509TrustManager>().single().acceptedIssuers.asList()
    }

    @Test
    fun theFileHoldsEveryPlatformRootAndNothingElse() {
        val directory = Files.createTempDirectory("roots").toFile()
        try {
            val file = TrustedRoots.pemFile(directory)
            val read = file.inputStream().use { CertificateFactory.getInstance("X.509").generateCertificates(it) }
            val roots = platformRoots()
            assertTrue(roots.isNotEmpty())
            assertEquals(roots.toSet(), read.toSet())
            // Later engines share it.
            assertEquals(file, TrustedRoots.pemFile(directory))
        } finally {
            directory.deleteRecursively()
        }
    }

    /** The app's cache cleared while it runs: the next engine's file is whole again, not missing or cut. */
    @Test
    fun aFileGoneOrCutIsWrittenAgain() {
        val directory = Files.createTempDirectory("roots").toFile()
        try {
            val whole = TrustedRoots.pemFile(directory).readBytes()
            directory.deleteRecursively()
            assertContentEquals(whole, TrustedRoots.pemFile(directory).readBytes())
            val file = TrustedRoots.pemFile(directory)
            file.writeBytes(whole.copyOf(whole.size / 2))
            assertContentEquals(whole, TrustedRoots.pemFile(directory).readBytes())
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun pemLinesAreOpenSslsWidth() {
        val text = TrustedRoots.pem(platformRoots().take(1))
        val body = text.lines().drop(1).dropLast(2)
        assertTrue(text.startsWith("-----BEGIN CERTIFICATE-----\n"))
        assertTrue(text.endsWith("-----END CERTIFICATE-----\n"))
        assertTrue(body.dropLast(1).all { it.length == 64 } && body.last().length in 1..64)
    }
}
