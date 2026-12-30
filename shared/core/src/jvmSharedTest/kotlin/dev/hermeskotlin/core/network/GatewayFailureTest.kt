package dev.hermeskotlin.core.network

import dev.hermeskotlin.core.network.GatewayFailure.Tls
import dev.hermeskotlin.core.network.GatewayFailure.Unreachable
import dev.hermeskotlin.core.rpc.GatewayCloseCodes
import dev.hermeskotlin.core.rpc.HandshakeRejectedException
import dev.hermeskotlin.core.rpc.HeartbeatTimeoutException
import dev.hermeskotlin.core.rpc.TransportClosedException
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.network.sockets.ConnectTimeoutException
import io.ktor.client.request.get
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.SerializationException
import java.io.IOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.PortUnreachableException
import java.net.ProtocolException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.security.cert.CertPathValidatorException
import java.security.cert.CertificateExpiredException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import io.ktor.client.request.header
import dev.hermeskotlin.core.gateway.CF_ACCESS_CLIENT_ID
import dev.hermeskotlin.core.gateway.PANGOLIN_ACCESS_TOKEN_ID
import kotlin.test.assertNull

class GatewayFailureTest {

    private fun handshake(message: String, cause: Throwable) = SSLHandshakeException(message).apply { initCause(cause) }

    @Test
    fun eachErrorSaysWhyTheConnectionFailed() {
        val table: List<Pair<Throwable, GatewayFailure>> = listOf(
            UnknownHostException("Unable to resolve host \"home.example.ts.net\"") to Unreachable(Unreachable.Kind.HostNotFound),
            ConnectException("Connection refused") to Unreachable(Unreachable.Kind.Refused),
            // OkHttp's wrapping, as the WebSocket upgrade throws it.
            IOException("Failed to connect to home.example.ts.net/100.64.0.7:443", ConnectException("Connection refused")) to
                Unreachable(Unreachable.Kind.Refused),
            NoRouteToHostException("No route to host") to Unreachable(Unreachable.Kind.NoRoute),
            PortUnreachableException("ICMP Port Unreachable") to Unreachable(Unreachable.Kind.NoRoute),
            ConnectTimeoutException("Connect timeout has expired [url=https://home.example.ts.net/]") to Unreachable(Unreachable.Kind.ConnectTimeout),
            SocketTimeoutException("failed to connect to /192.168.1.20 (port 9119) after 15000ms") to Unreachable(Unreachable.Kind.ConnectTimeout),
            // No route from this device to that address (a VPN's, say): the local network may still work.
            SocketException("Network is unreachable (connect failed)") to Unreachable(Unreachable.Kind.NoRoute),
            ConnectException("failed to connect to /100.64.0.7 (port 443): connect failed: ENETUNREACH (Network is unreachable)") to
                Unreachable(Unreachable.Kind.NoRoute),
            handshake("PKIX path building failed", CertPathValidatorException("unable to find valid certification path")) to Tls(Tls.Kind.Untrusted),
            SSLHandshakeException("java.security.cert.CertPathValidatorException: Trust anchor for certification path not found.") to
                Tls(Tls.Kind.Untrusted),
            handshake("certificate expired", CertificateExpiredException("NotAfter: Mon Jan 01 00:00:00 UTC 2024")) to Tls(Tls.Kind.Expired),
            SSLPeerUnverifiedException("Hostname home.example.ts.net not verified") to Tls(Tls.Kind.HostnameMismatch),
            SSLHandshakeException("Received fatal alert: certificate_required") to Tls(Tls.Kind.ClientCertRequired),
            SSLHandshakeException("Connection closed by peer") to Tls(Tls.Kind.Handshake),
            // A certificate check that failed after the socket did connect is still about the certificate.
            handshake("Remote host terminated the handshake", ConnectException("reset")) to Tls(Tls.Kind.Handshake),
            SocketTimeoutException("Read timed out") to GatewayFailure.NoResponse,
            HeartbeatTimeoutException() to GatewayFailure.NoResponse,
            ProtocolException("Expected 'Connection' header value 'Upgrade' but was 'close'") to GatewayFailure.UnexpectedReply,
            SerializationException("Unexpected JSON token") to GatewayFailure.UnexpectedReply,
            HandshakeRejectedException(404, IllegalStateException("Expected HTTP 101 response but was '404 Not Found'")) to GatewayFailure.NoWebSocketRoute,
            HandshakeRejectedException(403, IllegalStateException("Expected HTTP 101 response but was '403 Forbidden'")) to GatewayFailure.Forbidden,
            HandshakeRejectedException(302, IllegalStateException("Expected HTTP 101 response but was '302 Found'")) to GatewayFailure.LoginRedirect,
            HandshakeRejectedException(502, IllegalStateException("Expected HTTP 101 response but was '502 Bad Gateway'")) to GatewayFailure.ServerError(502),
            TransportClosedException(GatewayCloseCodes.TICKET_REJECTED, null) to GatewayFailure.TicketRejected,
            TransportClosedException(GatewayCloseCodes.REQUEST_GUARD, "host_mismatch") to GatewayFailure.Forbidden,
            TransportClosedException(1011, "internal error") to GatewayFailure.Closed(1011),
            TransportClosedException(null, null) to GatewayFailure.Closed(null),
            // A message alone is no evidence: older tests faked a refusal this way, and it stays Other.
            IllegalStateException("Connection refused") to GatewayFailure.Other,
            IOException("unexpected end of stream") to GatewayFailure.Other,
        )
        for ((error, expected) in table) assertEquals(expected, gatewayFailure(error), "$error")
    }

    @Test
    fun httpStatusesSayWhoAnswered() {
        assertEquals(GatewayFailure.ServerError(503), httpFailure(503))
        assertEquals(GatewayFailure.SessionExpired, httpFailure(401))
        assertEquals(GatewayFailure.Forbidden, httpFailure(403))
        assertEquals(GatewayFailure.LoginRedirect, httpFailure(302))
        assertEquals(GatewayFailure.Other, httpFailure(404))
        assertEquals(true, GatewayFailure.ServerError(502).gatewayDown)
        assertEquals(false, GatewayFailure.ServerError(500).gatewayDown)
    }

    @Test
    fun aShownErrorKeepsTheHostAndLosesTicketsAndTokens() {
        val reason = "Failed to connect to wss://home.example.ts.net/api/ws?ticket=SECRET-TICKET&x=1 " +
            "(https://user:pw@192.168.1.20:9119/api/auth/ws-ticket?token=SECRET-TOKEN) ticket=SECRET-BARE"
        val shown = redactedError(reason)
        for (secret in listOf("SECRET-TICKET", "SECRET-TOKEN", "SECRET-BARE", "pw@", "/api/ws")) assertFalse(secret in shown, "$secret in $shown")
        assertEquals("Failed to connect to home.example.ts.net (192.168.1.20 ticket=…", shown)
        assertEquals("Connection refused", redactedError("Connection refused"))

        val headerErrors = listOf(
            "Header value 'TOP-SECRET-VALUE\nline2' contains illegal character '\\n' (code 10)",
            "Unexpected char 0x0a at 10 in P-Access-Token value: TOP-SECRET-VALUE",
        )
        for (err in headerErrors) {
            assertFalse("TOP-SECRET-VALUE" in redactedError(err), "secret leaked in ${redactedError(err)}")
        }
    }

    private suspend fun call(engine: MockEngine) = apiCall { createHttpClient(engine).get("https://home.example.ts.net/api/status") }

    @Test
    fun aCallCarriesWhyItFailed() = runTest {
        val lost = call(MockEngine { throw UnknownHostException("home.example.ts.net") })
        assertEquals(Unreachable(Unreachable.Kind.HostNotFound), assertIs<ApiResult.Unavailable>(lost).failure)

        val untrusted = call(MockEngine { throw handshake("PKIX path building failed", CertPathValidatorException("no path")) })
        assertEquals(Tls(Tls.Kind.Untrusted), assertIs<ApiResult.Unavailable>(untrusted).failure)

        for (status in listOf(HttpStatusCode.BadGateway, HttpStatusCode.ServiceUnavailable)) {
            val result = call(MockEngine { respond("", status) })
            assertEquals(GatewayFailure.ServerError(status.value), assertIs<ApiResult.Unavailable>(result).failure)
        }
        // Answers that aren't outages stay what they were.
        assertEquals(ApiResult.SessionExpired, call(MockEngine { respond("", HttpStatusCode.Unauthorized) }))
        assertIs<ApiResult.Failed>(call(MockEngine { respond("", HttpStatusCode.Found, headersOf(HttpHeaders.Location, "https://login.example.com/")) }))
    }

    @Test
    fun cloudflareAccessTurningACallDownSaysWhetherItHadAToken() = runTest {
        val page = headersOf(HttpHeaders.ContentType to listOf("text/html"), HttpHeaders.Server to listOf("cloudflare"))
        val engine = MockEngine { respond("<html>Forbidden</html>", HttpStatusCode.Forbidden, page) }
        val without = assertIs<ApiResult.Failed>(call(engine))
        assertEquals(GatewayFailure.AccessBlocked(403, tokenSent = false), without.failure)
        val with = apiCall {
            createHttpClient(engine).get("https://home.example.ts.net/api/status") { header(CF_ACCESS_CLIENT_ID, "id.access") }
        }
        assertEquals(GatewayFailure.AccessBlocked(403, tokenSent = true), assertIs<ApiResult.Failed>(with).failure)
        // A 403 from Hermes itself says no more than its status.
        val hermes = call(MockEngine { respond("""{"detail":"Invalid host header"}""", HttpStatusCode.Forbidden, headersOf(HttpHeaders.ContentType, "application/json")) })
        assertNull(assertIs<ApiResult.Failed>(hermes).failure)
    }

    @Test
    fun pangolinRedirectWithTokenSaysPangolinAccessBlocked() = runTest {
        val redirect = headersOf(HttpHeaders.Location, "https://pangolin.example.com/auth")
        val engine = MockEngine { respond("", HttpStatusCode.Found, redirect) }
        val without = assertIs<ApiResult.Failed>(call(engine))
        assertNull(without.failure)
        val with = apiCall {
            createHttpClient(engine).get("https://home.example.ts.net/api/status") { header(PANGOLIN_ACCESS_TOKEN_ID, "p-id") }
        }
        assertEquals(GatewayFailure.PangolinAccessBlocked(302), assertIs<ApiResult.Failed>(with).failure)
    }
}
