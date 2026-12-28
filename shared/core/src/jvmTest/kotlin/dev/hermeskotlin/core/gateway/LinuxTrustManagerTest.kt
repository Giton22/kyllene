package dev.hermeskotlin.core.gateway

import dev.hermeskotlin.core.network.createHttpClient
import dev.hermeskotlin.core.storage.InMemoryKeyValueStore
import io.ktor.client.plugins.websocket.webSocketSession
import io.ktor.client.request.get
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.File
import java.net.InetAddress
import java.nio.file.Files
import java.security.KeyStore
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.ConcurrentLinkedQueue
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame
import kotlin.test.assertTrue

class LinuxTrustManagerTest {

    @Test fun serverChainedToPemBundleCaIsAcceptedForRestAndWebSocket(): Unit = runBlocking {
        TlsServer(pki.caSignedServerStore).use { server ->
            // Baseline: the JVM default trust store alone rejects the private CA.
            val defaultClient = createHttpClient(desktopPlainEngine(defaultJvmTrustManager()))
            try {
                assertFailsWith<SSLHandshakeException> { defaultClient.get(server.url) }
            } finally {
                defaultClient.close()
            }

            // Combined trust manager with the CA present only in the Linux PEM bundle succeeds.
            val trust = desktopTrustManager(
                isLinux = true,
                bundleCandidates = listOf(File(pki.dir, "missing.crt"), pki.caPem),
                sslCertFile = null,
            )
            val client = createHttpClient(desktopPlainEngine(trust))
            try {
                assertEquals(200, client.get(server.url).status.value)
                withTimeout(5000) {
                    val ws = client.webSocketSession(server.url.replace("https:", "wss:") + "/api/ws")
                    assertEquals("ok", (ws.incoming.receive() as Frame.Text).readText())
                }
            } finally {
                client.close()
            }

            // The mTLS desktop engine path uses the same combined trust manager.
            val store = InMemoryKeyValueStore()
            val mtlsClient = createHttpClient(
                desktopMtlsEngine(ClientCertAliases(), GatewayRepository(store), LinuxClientCertificates(store), trust),
            )
            try {
                assertEquals(200, mtlsClient.get(server.url).status.value)
            } finally {
                mtlsClient.close()
            }
        }
    }

    @Test fun unrelatedSelfSignedCertificateIsStillRejected(): Unit = runBlocking {
        TlsServer(pki.unrelatedSelfSignedStore).use { server ->
            val trust = desktopTrustManager(
                isLinux = true,
                bundleCandidates = listOf(pki.caPem),
                sslCertFile = null,
            )
            val client = createHttpClient(desktopPlainEngine(trust))
            try {
                assertFailsWith<SSLHandshakeException> { client.get(server.url) }
            } finally {
                client.close()
            }
        }
    }

    @Test fun hostnameVerificationRemainsActiveForBundleTrustedCa(): Unit = runBlocking {
        TlsServer(pki.wrongHostServerStore).use { server ->
            val trust = desktopTrustManager(
                isLinux = true,
                bundleCandidates = listOf(pki.caPem),
                sslCertFile = null,
            )
            val client = createHttpClient(desktopPlainEngine(trust))
            try {
                assertFailsWith<SSLPeerUnverifiedException> { client.get(server.url) }
            } finally {
                client.close()
            }
        }
    }

    @Test fun pemBundleWithCommentsAndMalformedBlockStillLoadsValidCa(): Unit = runBlocking {
        val noisyPem = File(pki.dir, "noisy-bundle.crt").apply {
            writeText(
                """
                # Distribution CA bundle header comment
                
                -----BEGIN CERTIFICATE-----
                NOT_VALID_BASE64_DATA!!!
                -----END CERTIFICATE-----
                
                # Custom Root CA
                ${pki.caPem.readText()}
                # Trailing comment
                """.trimIndent(),
            )
        }
        TlsServer(pki.caSignedServerStore).use { server ->
            val trust = desktopTrustManager(
                isLinux = true,
                bundleCandidates = listOf(noisyPem),
                sslCertFile = null,
            )
            val client = createHttpClient(desktopPlainEngine(trust))
            try {
                assertEquals(200, client.get(server.url).status.value)
            } finally {
                client.close()
            }
        }
    }

    @Test fun sslCertFileEnvVarIsLoadedAlongsideSystemBundleAndPreservesJvmRoots(): Unit = runBlocking {
        val defaultTrust = defaultJvmTrustManager()
        val emptyBundle = File(pki.dir, "empty.crt").apply { writeText("# no certs\n") }
        val trust = desktopTrustManager(
            isLinux = true,
            bundleCandidates = listOf(emptyBundle),
            sslCertFile = pki.caPem.absolutePath,
            defaultTrust = defaultTrust,
        )
        assertTrue(trust.acceptedIssuers.size >= defaultTrust.acceptedIssuers.size + 1)
        val defaultIssuers = defaultTrust.acceptedIssuers.toSet()
        assertTrue(trust.acceptedIssuers.toSet().containsAll(defaultIssuers))

        TlsServer(pki.caSignedServerStore).use { server ->
            val client = createHttpClient(desktopPlainEngine(trust))
            try {
                assertEquals(200, client.get(server.url).status.value)
            } finally {
                client.close()
            }
        }
    }

    @Test fun emptyLeadingBundleFallsThroughAndUtf8BomPemLoadsFirstCert(): Unit = runBlocking {
        val zeroByteBundle = File(pki.dir, "zero-byte.crt").apply { writeBytes(ByteArray(0)) }
        val bomPem = File(pki.dir, "bom-ca.pem").apply {
            writeText("\uFEFF" + pki.caPem.readText(), Charsets.UTF_8)
        }
        TlsServer(pki.caSignedServerStore).use { server ->
            val trust = desktopTrustManager(
                isLinux = true,
                bundleCandidates = listOf(zeroByteBundle, bomPem),
                sslCertFile = null,
            )
            val client = createHttpClient(desktopPlainEngine(trust))
            try {
                assertEquals(200, client.get(server.url).status.value)
            } finally {
                client.close()
            }
        }
    }

    @Test fun nonLinuxOrMissingBundleReturnsDefaultTrustManagerUnchanged() {
        val defaultTrust = defaultJvmTrustManager()
        assertSame(
            defaultTrust,
            desktopTrustManager(
                isLinux = false,
                bundleCandidates = listOf(pki.caPem),
                sslCertFile = pki.caPem.absolutePath,
                defaultTrust = defaultTrust,
            ),
        )
        assertSame(
            defaultTrust,
            desktopTrustManager(
                isLinux = true,
                bundleCandidates = listOf(File(pki.dir, "does-not-exist.crt")),
                sslCertFile = null,
                defaultTrust = defaultTrust,
            ),
        )
    }

    private class TlsServer(private val keyStore: KeyStore) : AutoCloseable {
        private val server = SSLContext.getInstance("TLS").run {
            val km = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(keyStore, PASSWORD) }
            init(km.keyManagers, null, null)
            serverSocketFactory.createServerSocket(0, 10, InetAddress.getByName("127.0.0.1")) as SSLServerSocket
        }
        val port: Int get() = server.localPort
        val url: String get() = "https://127.0.0.1:$port"
        private val sockets = ConcurrentLinkedQueue<SSLSocket>()
        private val sessions = ConcurrentLinkedQueue<Thread>()
        private val worker = thread(isDaemon = true, name = "synthetic-tls") {
            while (!server.isClosed) {
                val socket = try { server.accept() as SSLSocket } catch (_: java.io.IOException) { break }
                sockets.add(socket)
                sessions.add(thread(isDaemon = true, name = "synthetic-tls-session") {
                    socket.use {
                        socket.soTimeout = 5000
                        try {
                            socket.startHandshake()
                            val reader = socket.inputStream.bufferedReader()
                            val headers = generateSequence { reader.readLine()?.takeIf(String::isNotEmpty) }.take(100).toList()
                            if (headers.isEmpty()) return@use
                            val wsKey = headers.firstOrNull { it.startsWith("Sec-WebSocket-Key:", true) }?.substringAfter(':')?.trim()
                            val out = socket.outputStream
                            if (wsKey != null) {
                                val accept = Base64.getEncoder().encodeToString(
                                    MessageDigest.getInstance("SHA-1").digest((wsKey + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").toByteArray()),
                                )
                                out.write("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: $accept\r\n\r\n".toByteArray())
                                out.write(byteArrayOf(0x81.toByte(), 2) + "ok".toByteArray() + byteArrayOf(0x88.toByte(), 0))
                            } else {
                                out.write("HTTP/1.1 200 OK\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                            }
                            out.flush()
                        } catch (_: java.io.IOException) {
                            // Rejected handshakes are asserted by the client.
                        }
                    }
                })
            }
        }

        override fun close() {
            server.close()
            worker.join(6000)
            sockets.forEach { it.close() }
            sessions.forEach { it.join(6000) }
        }
    }

    private class SyntheticPki {
        val dir: File = Files.createTempDirectory("kyllene-trust-test").toFile().also { root ->
            Runtime.getRuntime().addShutdownHook(Thread { root.deleteRecursively() })
        }
        val caPem: File = File(dir, "test-ca.pem")
        val caSignedServerStore: KeyStore
        val wrongHostServerStore: KeyStore
        val unrelatedSelfSignedStore: KeyStore

        init {
            val caKs = File(dir, "ca.p12")
            keytool(
                "-genkeypair", "-alias", "ca", "-keyalg", "EC", "-groupname", "secp256r1",
                "-dname", "CN=Synthetic Test Root CA", "-validity", "2",
                "-ext", "BasicConstraints:critical=ca:true",
                "-ext", "KeyUsage:critical=keyCertSign,cRLSign",
                "-keystore", caKs.absolutePath, "-storetype", "PKCS12", "-storepass", PASSWORD_STR,
            )
            keytool(
                "-exportcert", "-rfc", "-alias", "ca",
                "-keystore", caKs.absolutePath, "-storetype", "PKCS12", "-storepass", PASSWORD_STR,
                "-file", caPem.absolutePath,
            )

            caSignedServerStore = signedServerKeyStore(caKs, "server-good", "DNS:localhost,IP:127.0.0.1")
            wrongHostServerStore = signedServerKeyStore(caKs, "server-wrong-host", "DNS:other.invalid")

            val selfKs = File(dir, "self-signed.p12")
            keytool(
                "-genkeypair", "-alias", "server", "-keyalg", "EC", "-groupname", "secp256r1",
                "-dname", "CN=Unrelated Self Signed", "-validity", "2",
                "-ext", "SAN=DNS:localhost,IP:127.0.0.1",
                "-keystore", selfKs.absolutePath, "-storetype", "PKCS12", "-storepass", PASSWORD_STR,
            )
            unrelatedSelfSignedStore = loadPkcs12(selfKs)
        }

        private fun signedServerKeyStore(caKs: File, name: String, san: String): KeyStore {
            val serverKs = File(dir, "$name.p12")
            val csr = File(dir, "$name.csr")
            val signed = File(dir, "$name.pem")
            keytool(
                "-genkeypair", "-alias", "server", "-keyalg", "EC", "-groupname", "secp256r1",
                "-dname", "CN=localhost", "-validity", "2",
                "-keystore", serverKs.absolutePath, "-storetype", "PKCS12", "-storepass", PASSWORD_STR,
            )
            keytool(
                "-certreq", "-alias", "server",
                "-keystore", serverKs.absolutePath, "-storetype", "PKCS12", "-storepass", PASSWORD_STR,
                "-file", csr.absolutePath,
            )
            keytool(
                "-gencert", "-rfc", "-alias", "ca",
                "-keystore", caKs.absolutePath, "-storetype", "PKCS12", "-storepass", PASSWORD_STR,
                "-infile", csr.absolutePath, "-outfile", signed.absolutePath,
                "-validity", "2",
                "-ext", "BasicConstraints=ca:false",
                "-ext", "KeyUsage:critical=digitalSignature",
                "-ext", "ExtendedKeyUsage=serverAuth",
                "-ext", "SAN=$san",
            )
            // Import the CA temporarily so keytool accepts the signed leaf reply, then store only the leaf in the server keystore.
            keytool(
                "-importcert", "-noprompt", "-alias", "ca", "-file", caPem.absolutePath,
                "-keystore", serverKs.absolutePath, "-storetype", "PKCS12", "-storepass", PASSWORD_STR,
            )
            keytool(
                "-importcert", "-noprompt", "-alias", "server", "-file", signed.absolutePath,
                "-keystore", serverKs.absolutePath, "-storetype", "PKCS12", "-storepass", PASSWORD_STR,
            )
            val loaded = loadPkcs12(serverKs)
            // Keep only the leaf cert on the server so the test proves trust comes strictly from the PEM bundle's Root CA.
            return KeyStore.getInstance("PKCS12").apply {
                load(null, PASSWORD)
                val key = loaded.getKey("server", PASSWORD)
                val leaf = loaded.getCertificateChain("server").first()
                setKeyEntry("server", key, PASSWORD, arrayOf(leaf))
            }
        }

        private fun loadPkcs12(file: File): KeyStore =
            KeyStore.getInstance("PKCS12").apply { file.inputStream().use { load(it, PASSWORD) } }

        private fun keytool(vararg args: String) {
            val bin = File(System.getProperty("java.home"), "bin")
            val exe = listOf("keytool.exe", "keytool").map { File(bin, it) }.first { it.isFile }
            val process = ProcessBuilder(listOf(exe.absolutePath) + args).redirectErrorStream(true).start()
            val output = process.inputStream.bufferedReader().readText()
            check(process.waitFor() == 0) { "keytool failed:\n$output" }
        }
    }

    companion object {
        private const val PASSWORD_STR = "test-only"
        private val PASSWORD get() = PASSWORD_STR.toCharArray()
        private val pki by lazy { SyntheticPki() }
    }
}
