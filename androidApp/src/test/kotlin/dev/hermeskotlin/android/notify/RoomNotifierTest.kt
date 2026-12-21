package dev.hermeskotlin.android.notify

import android.app.Application
import dev.hermeskotlin.android.wear.WearCompanion
import dev.hermeskotlin.core.auth.AuthApi
import dev.hermeskotlin.core.auth.PersistentCookiesStorage
import dev.hermeskotlin.core.bots.BotsApi
import dev.hermeskotlin.core.chat.ChatHost
import dev.hermeskotlin.core.connection.ConnectionState
import dev.hermeskotlin.core.connection.GatewayConnection
import dev.hermeskotlin.core.gateway.GatewayRepository
import dev.hermeskotlin.core.gateway.GatewayUrl
import dev.hermeskotlin.core.network.createHttpClient
import dev.hermeskotlin.core.rooms.RoomsApi
import dev.hermeskotlin.core.rpc.RpcTransport
import dev.hermeskotlin.core.sessions.SessionsApi
import dev.hermeskotlin.core.settings.CallTarget
import dev.hermeskotlin.core.settings.SettingsStore
import dev.hermeskotlin.core.storage.InMemoryKeyValueStore
import dev.hermeskotlin.core.storage.KeyValueStore
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockEngineConfig
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], application = Application::class)
class RoomNotifierTest {

    private val app = RuntimeEnvironment.getApplication()
    private val url = GatewayUrl.parse("https://hermes.example.ts.net")

    private class FakeRoomTransport(
        private val scope: CoroutineScope,
        private val answer: (String) -> String,
    ) : RpcTransport {
        private val inbound = Channel<String>(Channel.UNLIMITED).apply {
            trySend("""{"jsonrpc":"2.0","method":"event","params":{"type":"gateway.ready","payload":{}}}""")
        }
        val methods = mutableListOf<String>()

        override val incoming: Flow<String> = inbound.receiveAsFlow()

        override suspend fun send(text: String) {
            val frame = Json.parseToJsonElement(text).jsonObject
            val id = frame["id"] ?: return
            val method = frame["method"]?.jsonPrimitive?.content ?: return
            methods += method
            val reply = answer(method)
            scope.launch {
                inbound.send(
                    if (reply.startsWith("!")) """{"jsonrpc":"2.0","id":$id,"error":{"code":-32601,"message":"${reply.drop(1)}"}}"""
                    else """{"jsonrpc":"2.0","id":$id,"result":$reply}""",
                )
            }
        }

        override suspend fun close(code: Short, reason: String) {
            inbound.close()
        }
    }

    private object NoOpWear : WearCompanion {
        override val ringer: ChatNotifications.AlsoRings? = null
        override fun start() = Unit
        override suspend fun publishCallDisplay(gateway: String?, target: CallTarget?, picture: ByteArray?, pictureKnown: Boolean) = Unit
    }

    private data class Harness(
        val connection: GatewayConnection,
        val settings: SettingsStore,
        val transport: FakeRoomTransport,
        val notifier: RoomNotifier,
    )

    private suspend fun TestScope.harness(
        notifyReplies: Boolean = true,
        answer: (String) -> String = { if (it == "groups.list") """{"rooms":[]}""" else "{}" },
    ): Harness {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val config = MockEngineConfig().apply {
            this.dispatcher = dispatcher
            addHandler {
                respond("""{"ticket":"T","ttl_seconds":30}""", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
            }
        }
        val cookies = PersistentCookiesStorage(InMemoryKeyValueStore())
        val client = createHttpClient(MockEngine(config), cookies)
        val transport = FakeRoomTransport(backgroundScope, answer)
        val connection = GatewayConnection(AuthApi(client, cookies), { _, _ -> transport }, backgroundScope)
        connection.start(url)
        connection.state.first { it is ConnectionState.Connected }
        val settings = SettingsStore(InMemoryKeyValueStore(), backgroundScope)
        settings.settings.filterNotNull().first()
        settings.update { it.copy(notifyReplies = notifyReplies) }
        val visibility = AppVisibility(app)
        val notifications = ChatNotifications(app)
        val sessions = SessionsApi(client)
        val host = ChatHost(connection, sessions, backgroundScope)
        val bots = BotNotifier(app, BotsApi(connection), connection, visibility, host, sessions, GatewayRepository(InMemoryKeyValueStore()), settings, notifications, NoOpWear)
        val notifier = RoomNotifier(RoomsApi(connection), connection, visibility, settings, notifications, bots, scope = backgroundScope)
        notifier.start()
        runCurrent()
        return Harness(connection, settings, transport, notifier)
    }

    @Test
    fun idleBacksOffRoomListPollingAndWakesOnActive() = runTest {
        val h = harness()
        assertEquals(1, h.transport.methods.count { it == "groups.list" })

        // Going idle after 2 s (like HermesApplication's debounce) switches to the 120 s idle cadence without an extra poll.
        advanceTimeBy(2_000)
        h.connection.setIdle(true)
        runCurrent()
        assertEquals(1, h.transport.methods.count { it == "groups.list" })

        advanceTimeBy(115_000)
        runCurrent()
        assertEquals(1, h.transport.methods.count { it == "groups.list" })

        advanceTimeBy(6_000)
        runCurrent()
        assertEquals(2, h.transport.methods.count { it == "groups.list" })

        // Leaving idle while still out of sight (e.g., voice call or assistant panel) polls promptly and restores 30 s cadence.
        h.connection.setIdle(false)
        runCurrent()
        assertEquals(3, h.transport.methods.count { it == "groups.list" })
        advanceTimeBy(31_000)
        runCurrent()
        assertEquals(4, h.transport.methods.count { it == "groups.list" })
    }

    @Test
    fun replyNotificationsOffAndUnsupportedGatewayStopPolling() = runTest {
        val quiet = harness(notifyReplies = false)
        advanceTimeBy(120_000)
        runCurrent()
        assertEquals(0, quiet.transport.methods.count { it == "groups.list" })

        val unsupported = harness(notifyReplies = true) { "!method not found: groups.list" }
        assertEquals(1, unsupported.transport.methods.count { it == "groups.list" })
        advanceTimeBy(180_000)
        runCurrent()
        assertEquals(1, unsupported.transport.methods.count { it == "groups.list" })
    }

    @Test
    fun unloadedSettingsDoNotPollBeforeNotifyRepliesLoadsFalse() = runTest {
        val gate = CompletableDeferred<Unit>()
        val backing = InMemoryKeyValueStore()
        backing.put("settings.v1", """{"notifyReplies":false}""")
        val delayedStore = object : KeyValueStore {
            override suspend fun get(key: String): String? {
                gate.await()
                return backing.get(key)
            }
            override suspend fun put(key: String, value: String) = backing.put(key, value)
            override suspend fun remove(key: String) = backing.remove(key)
        }
        val dispatcher = StandardTestDispatcher(testScheduler)
        val config = MockEngineConfig().apply {
            this.dispatcher = dispatcher
            addHandler {
                respond("""{"ticket":"T","ttl_seconds":30}""", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
            }
        }
        val cookies = PersistentCookiesStorage(InMemoryKeyValueStore())
        val client = createHttpClient(MockEngine(config), cookies)
        val transport = FakeRoomTransport(backgroundScope) { """{"rooms":[]}""" }
        val connection = GatewayConnection(AuthApi(client, cookies), { _, _ -> transport }, backgroundScope)
        connection.start(url)
        connection.state.first { it is ConnectionState.Connected }
        val settings = SettingsStore(delayedStore, backgroundScope)
        val visibility = AppVisibility(app)
        val notifications = ChatNotifications(app)
        val sessions = SessionsApi(client)
        val host = ChatHost(connection, sessions, backgroundScope)
        val bots = BotNotifier(app, BotsApi(connection), connection, visibility, host, sessions, GatewayRepository(InMemoryKeyValueStore()), settings, notifications, NoOpWear)
        val notifier = RoomNotifier(RoomsApi(connection), connection, visibility, settings, notifications, bots, scope = backgroundScope)
        notifier.start()
        runCurrent()

        // While settings have not loaded yet, no groups.list poll should fire.
        assertEquals(0, transport.methods.count { it == "groups.list" })

        gate.complete(Unit)
        advanceTimeBy(60_000)
        runCurrent()
        assertEquals(0, transport.methods.count { it == "groups.list" })
    }

    @Test
    fun unsupportedMethodResetsAfterReconnect() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val config = MockEngineConfig().apply {
            this.dispatcher = dispatcher
            addHandler {
                respond("""{"ticket":"T","ttl_seconds":30}""", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
            }
        }
        val cookies = PersistentCookiesStorage(InMemoryKeyValueStore())
        val client = createHttpClient(MockEngine(config), cookies)
        var failUnsupported = true
        val transports = mutableListOf<FakeRoomTransport>()
        val connection = GatewayConnection(
            AuthApi(client, cookies),
            { _, _ ->
                FakeRoomTransport(backgroundScope) {
                    if (failUnsupported) "!custom error message" else """{"rooms":[]}"""
                }.also { transports += it }
            },
            backgroundScope,
        )
        connection.start(url)
        connection.state.first { it is ConnectionState.Connected }
        val settings = SettingsStore(InMemoryKeyValueStore(), backgroundScope)
        settings.settings.filterNotNull().first()
        settings.update { it.copy(notifyReplies = true) }
        val visibility = AppVisibility(app)
        val notifications = ChatNotifications(app)
        val sessions = SessionsApi(client)
        val host = ChatHost(connection, sessions, backgroundScope)
        val bots = BotNotifier(app, BotsApi(connection), connection, visibility, host, sessions, GatewayRepository(InMemoryKeyValueStore()), settings, notifications, NoOpWear)
        val notifier = RoomNotifier(RoomsApi(connection), connection, visibility, settings, notifications, bots, scope = backgroundScope)
        notifier.start()
        runCurrent()

        // First connection returns JSON-RPC -32601 with custom wording: stops polling on this socket.
        assertEquals(1, transports[0].methods.count { it == "groups.list" })
        advanceTimeBy(90_000)
        runCurrent()
        assertEquals(1, transports[0].methods.count { it == "groups.list" })

        // Reconnect on a new socket resets unsupported and resumes polling.
        failUnsupported = false
        transports[0].close(1000, "reconnect")
        connection.state.first { it !is ConnectionState.Connected }
        advanceTimeBy(2_000)
        connection.state.first { it is ConnectionState.Connected }
        runCurrent()
        assertEquals(1, transports[1].methods.count { it == "groups.list" })
    }
}
