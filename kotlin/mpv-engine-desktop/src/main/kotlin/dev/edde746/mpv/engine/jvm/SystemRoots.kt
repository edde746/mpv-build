package dev.edde746.mpv.engine.jvm

import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.security.KeyStore
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.Base64
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

/**
 * The roots mpv's TLS trusts by default ([MpvEngineOptions.tlsCaFile]): the JDK's own and the system's, as one PEM file.
 * mpv-build's FFmpeg reads no system trust store on Windows (its OpenSSL looks in build-time paths), so without a file
 * every HTTPS stream there fails verification (`tls-verify=yes`).
 *
 * The system's roots are Windows' certificate store as the user sees it (the machine's and the user's, so a CA the
 * user or an administrator installed works), or on Linux the distribution's CA bundle, the first of [LINUX_CA_BUNDLES]
 * that exists; the JDK's cover a root Windows hasn't fetched yet. The file is written once per process, private to the
 * user (a temporary file only its owner reads), and deleted as the JVM exits; a CA added or removed counts from the
 * next start.
 */
internal object SystemRoots {
    /**
     * The CA bundles Linux distributions keep their trusted roots in, with the CAs the user or the administrator
     * added: Debian, Ubuntu, Arch and Flatpak's runtimes; Fedora and RHEL; openSUSE; OpenELEC; CentOS and RHEL 7;
     * Alpine.
     */
    val LINUX_CA_BUNDLES: List<Path> = listOf(
        "/etc/ssl/certs/ca-certificates.crt",
        "/etc/pki/tls/certs/ca-bundle.crt",
        "/etc/ssl/ca-bundle.pem",
        "/etc/pki/tls/cacert.pem",
        "/etc/pki/ca-trust/extracted/pem/tls-ca-bundle.pem",
        "/etc/ssl/cert.pem",
    ).map(Path::of)

    /** The PEM file, written by the first call of the process; throws when no root is found or it can't be written. */
    val pemFile: Path by lazy { write(roots()) }

    /** The JDK's roots and the system's ([SystemRoots]), each once. */
    fun roots(): List<X509Certificate> {
        val os = System.getProperty("os.name")
        val system = when {
            os.startsWith("Windows") -> windowsRoots()
            os.startsWith("Linux") -> caBundle(LINUX_CA_BUNDLES)
            else -> emptyList()
        }
        // A certificate equals another of the same encoding.
        return (jdkTrustManager().acceptedIssuers.asList() + system).distinct()
    }

    /** [certificates] as one private PEM file, deleted as the JVM exits. */
    fun write(certificates: List<X509Certificate>): Path {
        check(certificates.isNotEmpty()) { "no trusted root certificates for mpv's TLS (tls-ca-file)" }
        val posix = "posix" in FileSystems.getDefault().supportedFileAttributeViews()
        val file = if (posix) {
            Files.createTempFile("mpv-engine-ca-", ".pem", PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))
        } else {
            // Windows: the user's own temporary folder, which other users can't read.
            Files.createTempFile("mpv-engine-ca-", ".pem")
        }
        file.toFile().deleteOnExit()
        Files.writeString(file, pem(certificates))
        return file
    }

    /** [certificates] as one PEM text: a CA file as OpenSSL and GnuTLS read it. */
    fun pem(certificates: List<X509Certificate>): String = buildString {
        val encoder = Base64.getEncoder()
        for (certificate in certificates) {
            append("-----BEGIN CERTIFICATE-----\n")
            for (line in encoder.encodeToString(certificate.encoded).chunked(64)) append(line).append('\n')
            append("-----END CERTIFICATE-----\n")
        }
    }

    /** The trusted roots of Windows' certificate store, as the current user sees it (the machine's included). */
    private fun windowsRoots(): List<X509Certificate> {
        val store = KeyStore.getInstance("Windows-ROOT").apply { load(null, null) }
        return store.aliases().toList().mapNotNull { store.getCertificate(it) as? X509Certificate }
    }

    /** The certificates of the first of [bundles] that exists; none when none does. */
    private fun caBundle(bundles: List<Path>): List<X509Certificate> {
        val bundle = bundles.firstOrNull(Files::isRegularFile) ?: return emptyList()
        return Files.newInputStream(bundle).use { input ->
            CertificateFactory.getInstance("X.509").generateCertificates(input).filterIsInstance<X509Certificate>()
        }
    }

    private fun jdkTrustManager(): X509TrustManager {
        val factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(null as KeyStore?) }
        return factory.trustManagers.filterIsInstance<X509TrustManager>().single()
    }
}
