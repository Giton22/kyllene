package dev.hermeskotlin.core.gateway

import java.io.File
import java.io.IOException
import java.security.KeyStore
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

/**
 * Standard Linux system CA bundle locations, checked in order for the first readable file.
 * Inside a Flatpak sandbox, `/etc/ssl/certs/ca-certificates.crt` comes from the Freedesktop runtime;
 * `SSL_CERT_FILE` is also checked when set (for example via a Flatpak override or NixOS).
 */
internal val LINUX_CA_BUNDLES: List<String> = listOf(
    "/etc/ssl/certs/ca-certificates.crt",
    "/etc/pki/tls/certs/ca-bundle.crt",
    "/etc/ssl/ca-bundle.pem",
    "/etc/pki/tls/cacert.pem",
    "/etc/pki/ca-trust/extracted/pem/tls-ca-bundle.pem",
    "/etc/ssl/cert.pem",
)

private const val BEGIN_CERT = "-----BEGIN CERTIFICATE-----"
private const val END_CERT = "-----END CERTIFICATE-----"
private const val MAX_BUNDLE_BYTES = 16L * 1024 * 1024

internal fun defaultJvmTrustManager(): X509TrustManager =
    TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).run {
        init(null as KeyStore?)
        trustManagers.filterIsInstance<X509TrustManager>().single()
    }

/**
 * Builds the desktop gateway trust manager. On Linux, combines the JVM default trust store (`cacerts`)
 * with any readable OS CA PEM bundle (and `SSL_CERT_FILE` if set) so user-installed system CAs work
 * alongside public roots. Hostname verification stays untouched. Falls back to [defaultTrust] on
 * non-Linux platforms or when no extra certificates are found.
 */
internal fun desktopTrustManager(
    isLinux: Boolean = System.getProperty("os.name").orEmpty().startsWith("Linux"),
    bundleCandidates: List<File> = LINUX_CA_BUNDLES.map(::File),
    sslCertFile: String? = System.getenv("SSL_CERT_FILE"),
    defaultTrust: X509TrustManager = defaultJvmTrustManager(),
): X509TrustManager {
    if (!isLinux) return defaultTrust
    val bundles = findLinuxCaBundles(bundleCandidates, sslCertFile)
    if (bundles.isEmpty()) return defaultTrust
    return combineTrustWithPemBundles(defaultTrust, bundles)
}

internal fun findLinuxCaBundles(
    candidates: List<File> = LINUX_CA_BUNDLES.map(::File),
    sslCertFile: String? = System.getenv("SSL_CERT_FILE"),
): List<File> {
    val found = mutableListOf<File>()
    sslCertFile?.trim()?.takeIf { it.isNotEmpty() }?.let(::File)
        ?.takeIf { it.isFile && it.canRead() && it.length() > 0L }
        ?.let { found.add(it) }
    val systemBundle = candidates.firstOrNull { it.isFile && it.canRead() && it.length() > 0L }
    if (systemBundle != null && found.none { sameFile(it, systemBundle) }) {
        found.add(systemBundle)
    }
    return found
}

internal fun combineTrustWithPemBundles(
    defaultTrust: X509TrustManager,
    pemBundles: List<File>,
): X509TrustManager {
    val extra = pemBundles.flatMap(::readPemCertificates)
    if (extra.isEmpty()) return defaultTrust
    val keyStore = KeyStore.getInstance(KeyStore.getDefaultType()).apply { load(null, null) }
    val seen = LinkedHashSet<X509Certificate>()
    var index = 0
    for (cert in defaultTrust.acceptedIssuers) {
        if (seen.add(cert)) keyStore.setCertificateEntry("jvm-${index++}", cert)
    }
    var added = 0
    for (cert in extra) {
        if (seen.add(cert)) {
            keyStore.setCertificateEntry("os-${index++}", cert)
            added++
        }
    }
    if (added == 0) return defaultTrust
    return TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).run {
        init(keyStore)
        trustManagers.filterIsInstance<X509TrustManager>().single()
    }
}

internal fun readPemCertificates(file: File): List<X509Certificate> {
    if (!file.isFile || !file.canRead()) return emptyList()
    val size = file.length()
    if (size <= 0L || size > MAX_BUNDLE_BYTES) return emptyList()
    val factory = CertificateFactory.getInstance("X.509")
    val certs = mutableListOf<X509Certificate>()
    val pem = StringBuilder()
    var inside = false
    try {
        file.bufferedReader(Charsets.UTF_8).useLines { lines ->
            for (raw in lines) {
                val line = raw.trim().removePrefix("\uFEFF").trim()
                if (line == BEGIN_CERT) {
                    pem.setLength(0)
                    pem.append(line).append('\n')
                    inside = true
                } else if (inside) {
                    pem.append(line).append('\n')
                    if (line == END_CERT) {
                        inside = false
                        runCatching {
                            factory.generateCertificate(pem.toString().byteInputStream(Charsets.US_ASCII))
                        }.getOrNull()?.let { cert ->
                            if (cert is X509Certificate) certs.add(cert)
                        }
                        pem.setLength(0)
                    }
                }
            }
        }
    } catch (_: IOException) {
        return emptyList()
    }
    return certs
}

private fun sameFile(a: File, b: File): Boolean =
    runCatching { a.canonicalFile == b.canonicalFile }.getOrElse { a.absoluteFile == b.absoluteFile }
