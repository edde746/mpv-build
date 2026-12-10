package dev.edde746.mpv.engine.android

import java.io.File
import java.io.IOException
import java.security.KeyStore
import java.security.cert.X509Certificate
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager
import kotlin.io.encoding.Base64

/**
 * The roots the app's own HTTPS trusts, as the PEM file mpv's `tls-ca-file` reads. mpv-build's FFmpeg does its TLS with
 * a static OpenSSL, which reads neither Android's Conscrypt store nor any system path, so without this file every HTTPS
 * stream fails verification (`tls-verify=yes`).
 *
 * The roots are the platform trust manager's accepted issuers (`TrustManagerFactory` with no key store): Android's
 * `AndroidCAStore` as the app's network security config's base config takes it, the system's CAs the user left on, and
 * the CAs the user added where that config trusts them. One OpenSSL PEM file applies to every host, so mpv trusts the
 * union of those issuers for every host: certificate pinning and the config's per-domain rules don't apply to playback.
 * An app that needs them supplies its own file ([AndroidEngineOptions.tlsCaFile]).
 */
internal object TrustedRoots {
    private const val FILE_NAME = "mpv-engine-ca.pem"

    /** The roots' PEM text, read from the platform by the first call of the process. */
    private var text: ByteArray? = null

    /**
     * The roots as one PEM file in [directory]. The roots are read by the first call of each process (a CA the user
     * added or removed counts from the next start); each call checks the file is there at its size and writes it again
     * when it isn't (the app's cache cleared while it runs). Throws when the platform names no roots or the file can't
     * be written.
     */
    @Synchronized
    fun pemFile(directory: File): File {
        val bytes = text ?: run {
            val roots = platformTrustManager().acceptedIssuers
            check(roots.isNotEmpty()) { "the platform's trust manager accepts no root certificates" }
            pem(roots.asList()).toByteArray().also { text = it }
        }
        val file = File(directory, FILE_NAME)
        if (file.length() == bytes.size.toLong()) return file
        if (!directory.isDirectory && !directory.mkdirs()) throw IOException("can't create $directory")
        // Another process of the app may read the file meanwhile: it only ever sees a whole one.
        val partial = File.createTempFile(FILE_NAME, ".partial", directory)
        try {
            partial.writeBytes(bytes)
            if (!partial.renameTo(file)) throw IOException("can't move $partial to $file")
        } finally {
            partial.delete()
        }
        return file
    }

    private fun platformTrustManager(): X509TrustManager {
        val factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(null as KeyStore?) }
        return factory.trustManagers.filterIsInstance<X509TrustManager>().single()
    }

    /** [certificates] as one PEM text: a CA file as OpenSSL reads it. */
    fun pem(certificates: List<X509Certificate>): String = buildString {
        for (certificate in certificates) {
            append("-----BEGIN CERTIFICATE-----\n")
            for (line in Base64.encode(certificate.encoded).chunked(64)) append(line).append('\n')
            append("-----END CERTIFICATE-----\n")
        }
    }
}
