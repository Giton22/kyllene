package dev.hermeskotlin.core.connection

import dev.hermeskotlin.core.auth.AuthApi
import dev.hermeskotlin.core.auth.PersistentCookiesStorage
import dev.hermeskotlin.core.gateway.GatewayUrl
import dev.hermeskotlin.core.network.GatewayFailure
import dev.hermeskotlin.core.network.createHttpClient
import dev.hermeskotlin.core.rpc.FakeTransport
import dev.hermeskotlin.core.rpc.GatewayCloseCodes
import dev.hermeskotlin.core.rpc.HandshakeRejectedException
import dev.hermeskotlin.core.rpc.TransportClosedException
import dev.hermeskotlin.core.rpc.handshakeStatus
import dev.hermeskotlin.core.storage.InMemoryKeyValueStore
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.network.sockets.ConnectTimeoutException
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import io.ktor.http.Headers
import kotlinx.coroutines.test.TestScope

class GatewayConnectionTest {

    private val url = GatewayUrl.parse("https://hermes.example.ts.net")
    private val json = headersOf(HttpHeaders.ContentType, "application/json")

    private fun auth(status: HttpStatusCode = HttpStatusCode.OK): AuthApi {
        val cookies = PersistentCookiesStorage(InMemoryKeyValueStore())
        val engine = MockEngine { respond("""{"ticket":"T","ttl_seconds":30}""", status, json) }
        return AuthApi(createHttpClient(engine, cookies), cookies)
    }

    @Test
    fun connectsWithTicketAndPublishesReady() = runTest {
        val transport = FakeTransport()
        var usedTicket: String? = null
        val connection = GatewayConnection(auth(), { _, ticket -> usedTicket = ticket; transport }, backgroundScope)

        connection.start(url)
        transport.push(FakeTransport.READY)

        val connected = connection.state.first { it is ConnectionState.Connected } as ConnectionState.Connected
        assertEquals("T", usedTicket)
        assertEquals("e1", connected.ready["replay_epoch"].toString().trim('"'))
        connection.stop()
    }

    @Test
    fun connectedGatewayTracksTheSocketAcrossGatewaySwitches() = runTest {
        val second = GatewayUrl.parse("https://other.example")
        val firstSocket = FakeTransport()
        val secondSocket = FakeTransport()
        val connection = GatewayConnection(
            auth(), { gateway, _ -> if (gateway == url) firstSocket else secondSocket }, backgroundScope,
        )
        connection.start(url)
        firstSocket.push(FakeTransport.READY)
        connection.state.first { it is ConnectionState.Connected }
        assertTrue(connection.isConnectedTo(url.value))
        assertFalse(connection.isConnectedTo(second.value))

        connection.start(second)
        assertFalse(connection.isConnectedTo(url.value))
        assertFalse(connection.isConnectedTo(second.value))
        secondSocket.push(FakeTransport.READY)
        val connected = assertIs<ConnectionState.Connected>(connection.state.first { it is ConnectionState.Connected })
        assertEquals(second, connected.gateway)
        assertTrue(connection.isConnectedTo(second.value))
        assertFalse(connection.isConnectedTo(url.value))
    }

    @Test
    fun expiredSessionStopsWithSessionExpired() = runTest {
        val connection = GatewayConnection(auth(HttpStatusCode.Unauthorized), { _, _ -> error("must not open") }, backgroundScope)
        connection.start(url)
        assertIs<ConnectionState.SessionExpired>(connection.state.first { it is ConnectionState.SessionExpired })
    }

    @Test
    fun hostGuardRejectionIsTerminal() = runTest {
        val connection = GatewayConnection(
            auth(),
            { _, _ -> FakeTransport().also { it.serverClose(GatewayCloseCodes.REQUEST_GUARD, "host_mismatch") } },
            backgroundScope,
        )
        connection.start(url)
        assertIs<ConnectionState.Failed>(connection.state.first { it is ConnectionState.Failed })
    }

    @Test
    fun repeatedHandshake403BecomesFailedAfterFreshTicketRetries() = runTest {
        var attempts = 0
        val connection = GatewayConnection(
            auth(),
            { _, _ ->
                attempts++
                throw HandshakeRejectedException(403, IllegalStateException("Expected HTTP 101 response but was '403 Forbidden'"))
            },
            backgroundScope,
        )
        connection.start(url)
        assertIs<ConnectionState.Failed>(connection.state.first { it is ConnectionState.Failed })
        assertEquals(3, attempts)
    }

    @Test
    fun handshakeRedirectToALoginPageIsTerminal() = runTest {
        var attempts = 0
        val connection = GatewayConnection(
            auth(),
            { _, _ ->
                attempts++
                throw HandshakeRejectedException(302, IllegalStateException("Expected HTTP 101 response but was '302 Found'"))
            },
            backgroundScope,
        )
        connection.start(url)
        val failed = assertIs<ConnectionState.Failed>(connection.state.first { it is ConnectionState.Failed })
        assertEquals(1, attempts)
        assertTrue("Cloudflare Access" in failed.reason)
    }

    @Test
    fun aMissingChatEndpointPointsAtTheProxy() = runTest {
        val connection = GatewayConnection(
            auth(),
            { _, _ -> throw HandshakeRejectedException(404, IllegalStateException("Expected HTTP 101 response but was '404 Not Found'")) },
            backgroundScope,
        )
        connection.start(url)
        val failed = assertIs<ConnectionState.Failed>(connection.state.first { it is ConnectionState.Failed })
        assertEquals("This dashboard has no chat endpoint (/api/ws). Check that the proxy forwards /api/ws.", failed.reason)
    }

    @Test
    fun handshakeStatusIsParsedFromOkHttpMessage() {
        assertEquals(403, handshakeStatus("Expected HTTP 101 response but was '403 Forbidden'"))
        assertEquals(null, handshakeStatus("Connection reset"))
    }

    @Test
    fun droppedConnectionSchedulesReconnect() = runTest {
        val first = FakeTransport()
        val transports = ArrayDeque(listOf(first, FakeTransport()))
        val connection = GatewayConnection(auth(), { _, _ -> transports.removeFirst() }, backgroundScope)
        connection.start(url)
        first.push(FakeTransport.READY)
        connection.state.first { it is ConnectionState.Connected }

        first.serverClose(1006, "abnormal")

        assertIs<ConnectionState.Reconnecting>(connection.state.first { it is ConnectionState.Reconnecting })
        connection.stop()
    }

    @Test
    fun goingIdleWhileTheSocketWaitsForReadyReachesItsHeartbeat() = runTest {
        val transport = FakeTransport()
        val opened = CompletableDeferred<Unit>()
        val connection = GatewayConnection(auth(), { _, _ -> opened.complete(Unit); transport }, backgroundScope)
        connection.start(url)
        opened.await()
        testScheduler.runCurrent()

        // The socket is open and its client built, but gateway.ready hasn't come yet: the screen goes off now.
        assertFalse(connection.idle.value)
        connection.setIdle(true)
        assertTrue(connection.idle.value)
        transport.push(FakeTransport.READY)
        connection.state.first { it is ConnectionState.Connected }

        // Idle, the first ping waits a minute; at the 15 s pace three would be out by now.
        testScheduler.advanceTimeBy(59_000)
        testScheduler.runCurrent()
        assertEquals(0, transport.sent.value.count { it["method"]?.jsonPrimitive?.contentOrNull == "gateway.ping" })
        connection.setIdle(false)
        assertFalse(connection.idle.value)
        connection.stop()
    }

    @Test
    fun aTicketMintThatGotNoAnswerSaysNothingAnswered() = runTest {
        val cookies = PersistentCookiesStorage(InMemoryKeyValueStore())
        val engine = MockEngine { throw ConnectTimeoutException("Connect timeout has expired [url=https://hermes.example.ts.net/]") }
        val connection = GatewayConnection(AuthApi(createHttpClient(engine, cookies), cookies), { _, _ -> error("must not open") }, backgroundScope)
        connection.start(url)

        val reconnecting = assertIs<ConnectionState.Reconnecting>(connection.state.first { it is ConnectionState.Reconnecting })
        assertEquals(GatewayFailure.Unreachable(GatewayFailure.Unreachable.Kind.ConnectTimeout), reconnecting.failure)
        // The words logs and older checks read stay as they were.
        assertTrue(reconnecting.reason.startsWith("Can't reach gateway: "))
        connection.stop()
    }

    @Test
    fun nothingAnsweringWithNoNetworkOnTheDeviceSaysTheDeviceIsOffline() = runTest {
        suspend fun miss(online: Boolean): GatewayFailure {
            val cookies = PersistentCookiesStorage(InMemoryKeyValueStore())
            val engine = MockEngine { throw ConnectTimeoutException("Connect timeout has expired [url=https://hermes.example.ts.net/]") }
            val auth = AuthApi(createHttpClient(engine, cookies), cookies)
            val connection = GatewayConnection(auth, { _, _ -> error("must not open") }, backgroundScope, network = { online })
            connection.start(url)
            return assertIs<ConnectionState.Reconnecting>(connection.state.first { it is ConnectionState.Reconnecting }).failure
                .also { connection.stop() }
        }
        assertEquals(GatewayFailure.Unreachable(GatewayFailure.Unreachable.Kind.Offline), miss(online = false))
        // With a network, the address alone didn't answer.
        assertEquals(GatewayFailure.Unreachable(GatewayFailure.Unreachable.Kind.ConnectTimeout), miss(online = true))
    }

    @Test
    fun anAnswerWhileTheDeviceSaysItIsOfflineStillSaysWhatAnswered() = runTest {
        val connection = GatewayConnection(auth(HttpStatusCode.BadGateway), { _, _ -> error("must not open") }, backgroundScope, network = { false })
        connection.start(url)

        val reconnecting = assertIs<ConnectionState.Reconnecting>(connection.state.first { it is ConnectionState.Reconnecting })
        assertEquals(GatewayFailure.ServerError(502), reconnecting.failure)
        connection.stop()
    }

    @Test
    fun aLoopbackAddressThatStoppedAnsweringStaysUnreachableEvenWhenTheDeviceHasNoExternalNetwork() = runTest {
        val cookies = PersistentCookiesStorage(InMemoryKeyValueStore())
        val engine = MockEngine { throw ConnectTimeoutException("Connect timeout has expired") }
        val connection = GatewayConnection(AuthApi(createHttpClient(engine, cookies), cookies), { _, _ -> error("must not open") }, backgroundScope, network = { false })
        connection.start(GatewayUrl.parse("http://127.0.0.1:9119"))

        val reconnecting = assertIs<ConnectionState.Reconnecting>(connection.state.first { it is ConnectionState.Reconnecting })
        assertEquals(GatewayFailure.Unreachable(GatewayFailure.Unreachable.Kind.ConnectTimeout), reconnecting.failure)
        connection.stop()
    }

    @Test
    fun aTicketMintTheGatewayAnsweredWith5xxSaysWhichStatus() = runTest {
        val connection = GatewayConnection(auth(HttpStatusCode.BadGateway), { _, _ -> error("must not open") }, backgroundScope)
        connection.start(url)

        val reconnecting = assertIs<ConnectionState.Reconnecting>(connection.state.first { it is ConnectionState.Reconnecting })
        assertEquals(GatewayFailure.ServerError(502), reconnecting.failure)
        connection.stop()
    }

    private suspend fun TestScope.ticketTurnedDown(body: String, headers: Headers): GatewayFailure {
        val cookies = PersistentCookiesStorage(InMemoryKeyValueStore())
        val engine = MockEngine { respond(body, HttpStatusCode.Forbidden, headers) }
        val connection = GatewayConnection(AuthApi(createHttpClient(engine, cookies), cookies), { _, _ -> error("must not open") }, backgroundScope)
        connection.start(url)
        return assertIs<ConnectionState.Reconnecting>(connection.state.first { it is ConnectionState.Reconnecting }).failure
            .also { connection.stop() }
    }

    @Test
    fun aTicketCloudflareAccessTurnedDownSaysSoAndHermesOwnRefusalStaysForbidden() = runTest {
        val cloudflare = headersOf(HttpHeaders.ContentType to listOf("text/html"), HttpHeaders.Server to listOf("cloudflare"))
        assertEquals(GatewayFailure.AccessBlocked(403, tokenSent = false), ticketTurnedDown("<html>Forbidden</html>", cloudflare))
        // The dashboard's own Host/Origin guard answers JSON.
        assertEquals(GatewayFailure.Forbidden, ticketTurnedDown("""{"detail":"Invalid host header"}""", json))
    }

    @Test
    fun aSocketThatCouldNotConnectSaysNothingAnswered() = runTest {
        val connection = GatewayConnection(auth(), { _, _ -> throw ConnectTimeoutException("Connect timeout has expired") }, backgroundScope)
        connection.start(url)

        val reconnecting = assertIs<ConnectionState.Reconnecting>(connection.state.first { it is ConnectionState.Reconnecting })
        assertEquals(GatewayFailure.Unreachable(GatewayFailure.Unreachable.Kind.ConnectTimeout), reconnecting.failure)
        connection.stop()
    }

    @Test
    fun aSocketThatDroppedSaysItClosed() = runTest {
        val connection = GatewayConnection(auth(), { _, _ -> throw TransportClosedException(1006, null) }, backgroundScope)
        connection.start(url)

        val reconnecting = assertIs<ConnectionState.Reconnecting>(connection.state.first { it is ConnectionState.Reconnecting })
        assertEquals(GatewayFailure.Closed(1006), reconnecting.failure)
        connection.stop()
    }

    @Test
    fun eachWayTheChatConnectionIsTurnedDownCarriesItsCause() = runTest {
        suspend fun failedWith(error: Exception): ConnectionState.Failed {
            val connection = GatewayConnection(auth(), { _, _ -> throw error }, backgroundScope)
            connection.start(url)
            return assertIs<ConnectionState.Failed>(connection.state.first { it is ConnectionState.Failed }).also { connection.stop() }
        }
        val forbidden = IllegalStateException("Expected HTTP 101 response but was '403 Forbidden'")
        assertEquals(GatewayFailure.Forbidden, failedWith(HandshakeRejectedException(403, forbidden)).failure)
        assertEquals(GatewayFailure.Forbidden, failedWith(TransportClosedException(GatewayCloseCodes.REQUEST_GUARD, "host_mismatch")).failure)
        val found = IllegalStateException("Expected HTTP 101 response but was '302 Found'")
        assertEquals(GatewayFailure.LoginRedirect, failedWith(HandshakeRejectedException(302, found)).failure)
        val missing = IllegalStateException("Expected HTTP 101 response but was '404 Not Found'")
        assertEquals(GatewayFailure.NoWebSocketRoute, failedWith(HandshakeRejectedException(404, missing)).failure)
    }

    @Test
    fun aGatewayThatNeverSaysItIsReadyDidNotRespond() = runTest {
        val connection = GatewayConnection(auth(), { _, _ -> FakeTransport() }, backgroundScope, readyTimeoutMs = 50)
        connection.start(url)

        val reconnecting = assertIs<ConnectionState.Reconnecting>(connection.state.first { it is ConnectionState.Reconnecting })
        assertEquals(GatewayFailure.NoResponse, reconnecting.failure)
        connection.stop()
    }

    @Test
    fun readyTimeoutSchedulesReconnect() = runTest {
        // The socket connects but gateway.ready never arrives: that attempt must fail like any other
        // and retry with a fresh ticket, not end the loop silently as a cancellation.
        var opens = 0
        val connection = GatewayConnection(auth(), { _, _ -> opens++; FakeTransport() }, backgroundScope, readyTimeoutMs = 50)
        connection.start(url)

        val second = connection.state.first { it is ConnectionState.Reconnecting && it.attempt >= 2 }

        assertEquals(2, opens)
        connection.stop()
    }

    private fun socketsThatAreOpened(opened: MutableList<FakeTransport>): suspend (GatewayUrl, String) -> FakeTransport =
        { _, _ -> FakeTransport().also { opened += it; it.push(FakeTransport.READY) } }

    @Test
    fun aPausedConnectionClosesTheSocketAndOpensItAgainWhenResumed() = runTest {
        val opened = mutableListOf<FakeTransport>()
        val connection = GatewayConnection(auth(), socketsThatAreOpened(opened), backgroundScope)
        connection.start(url)
        connection.state.first { it is ConnectionState.Connected }

        connection.setPaused(true)
        assertEquals(ConnectionState.Idle, connection.state.value)
        assertEquals(1, opened.size)

        connection.setPaused(false)
        val connected = assertIs<ConnectionState.Connected>(connection.state.first { it is ConnectionState.Connected })
        assertEquals(url, connected.gateway)
        assertEquals(2, opened.size)
        connection.stop()
    }

    @Test
    fun pausingAConnectionThatWasNeverStartedDoesNothing() = runTest {
        val opened = mutableListOf<FakeTransport>()
        val connection = GatewayConnection(auth(), socketsThatAreOpened(opened), backgroundScope)

        connection.setPaused(true)
        connection.setPaused(false)

        assertEquals(ConnectionState.Idle, connection.state.value)
        assertTrue(opened.isEmpty())
    }

    @Test
    fun stoppingAPausedConnectionForgetsTheGateway() = runTest {
        val opened = mutableListOf<FakeTransport>()
        val connection = GatewayConnection(auth(), socketsThatAreOpened(opened), backgroundScope)
        connection.start(url)
        connection.state.first { it is ConnectionState.Connected }
        connection.setPaused(true)

        // Signing out, say: nothing may reopen the socket when the pause ends.
        connection.stop()
        connection.setPaused(false)

        assertEquals(ConnectionState.Idle, connection.state.value)
        assertEquals(1, opened.size)
    }

    @Test
    fun startingAPausedConnectionConnectsAndTheEndOfThePauseOpensNothingMore() = runTest {
        val opened = mutableListOf<FakeTransport>()
        val connection = GatewayConnection(auth(), socketsThatAreOpened(opened), backgroundScope)
        connection.start(url)
        connection.state.first { it is ConnectionState.Connected }
        connection.setPaused(true)

        connection.start(url)
        connection.state.first { it is ConnectionState.Connected }
        connection.setPaused(false)

        assertIs<ConnectionState.Connected>(connection.state.value)
        assertEquals(2, opened.size)
        connection.stop()
    }

    @Test
    fun pausingTwiceKeepsTheGatewayToResume() = runTest {
        val opened = mutableListOf<FakeTransport>()
        val connection = GatewayConnection(auth(), socketsThatAreOpened(opened), backgroundScope)
        connection.start(url)
        connection.state.first { it is ConnectionState.Connected }

        connection.setPaused(true)
        connection.setPaused(true)
        connection.setPaused(false)

        assertIs<ConnectionState.Connected>(connection.state.first { it is ConnectionState.Connected })
        assertEquals(2, opened.size)
        connection.stop()
    }
}
