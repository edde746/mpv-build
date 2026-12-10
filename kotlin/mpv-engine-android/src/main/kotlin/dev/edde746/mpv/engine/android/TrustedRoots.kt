package dev.edde746.mpv.engine.android

import java.io.File
import java.io.IOException
import java.security.KeyStore
import java.security.MessageDigest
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
 * An app's own file ([AndroidEngineOptions.tlsCaFile]) only chooses another set of roots, which mpv trusts for every
 * host just the same: no file expresses pinning or per-domain rules.
 */
internal object TrustedRoots {
    /** The roots' PEM text, read from the platform by the first call of the process. */
    private var text: ByteArray? = null

    /**
     * The roots as one PEM file in [directory]. The roots are read by the first call of each process (a CA the user
     * added or removed counts from the next start), and the file is named by its content ([contentFile]): each process
     * hands mpv a file that holds its own snapshot and never changes. Each call checks the file is there and writes it
     * again when it isn't (the app's cache cleared while it runs). Throws when the platform names no roots or the file
     * can't be written.
     */
    @Synchronized
    fun pemFile(directory: File): File {
        val bytes = text ?: run {
            val roots = platformTrustManager().acceptedIssuers
            check(roots.isNotEmpty()) { "the platform's trust manager accepts no root certificates" }
            pem(roots.asList()).toByteArray().also { text = it }
        }
        return contentFile(directory, bytes)
    }

    /**
     * [bytes] as `tls-roots-<SHA-256 of them>.pem` in [directory], written through a temporary file and a rename when
     * it isn't there whole: a file of that name holds those bytes and is never rewritten in place, so another process
     * reading its own snapshot (other roots, another name) is never changed under. Earlier snapshots are left: a few
     * kilobytes each, gone with the app's cache.
     */
    fun contentFile(directory: File, bytes: ByteArray): File {
        val hash = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        val file = File(directory, "tls-roots-$hash.pem")
        if (file.length() == bytes.size.toLong()) return file
        if (!directory.isDirectory && !directory.mkdirs()) throw IOException("can't create $directory")
        val partial = File.createTempFile(file.name, ".partial", directory)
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
