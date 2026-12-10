package dev.edde746.mpv.engine.jvm

import java.io.ByteArrayInputStream
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.security.KeyStore
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager
import org.junit.Assume.assumeTrue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class SystemRootsTest {
    /** mpv's TLS trusts at least what the JDK trusts: every JDK root is in the file, as a certificate OpenSSL reads. */
    @Test
    fun theFileHoldsEveryRootTheJdkTrusts() {
        val file = SystemRoots.pemFile
        val read = Files.newInputStream(file).use { CertificateFactory.getInstance("X.509").generateCertificates(it) }.toSet()
        val factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(null as KeyStore?) }
        val jdk = factory.trustManagers.filterIsInstance<X509TrustManager>().single().acceptedIssuers.toSet()
        assertTrue(jdk.isNotEmpty())
        assertTrue(read.containsAll(jdk), "${(jdk - read).size} of the JDK's roots are missing")
    }

    /** The roots file is the user's alone: another user can't swap in an authority of their own. */
    @Test
    fun onlyItsOwnerReadsOrWritesTheFile() {
        assumeTrue("POSIX permissions only", "posix" in FileSystems.getDefault().supportedFileAttributeViews())
        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(SystemRoots.pemFile)))
    }

    @Test
    fun aCertificateRoundTripsThroughPem() {
        val factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(null as KeyStore?) }
        val root = factory.trustManagers.filterIsInstance<X509TrustManager>().single().acceptedIssuers.first()
        val read = CertificateFactory.getInstance("X.509").generateCertificate(ByteArrayInputStream(SystemRoots.pem(listOf(root)).toByteArray()))
        assertEquals<X509Certificate>(root, read as X509Certificate)
    }
}
