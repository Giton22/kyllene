package dev.hermeskotlin.ui.inbox

import dev.hermeskotlin.core.auth.AuthApi
import dev.hermeskotlin.core.auth.PersistentCookiesStorage
import dev.hermeskotlin.core.connection.ConnectionState
import dev.hermeskotlin.core.connection.GatewayConnection
import dev.hermeskotlin.core.cron.CronApi
import dev.hermeskotlin.core.gateway.GatewayRepository
import dev.hermeskotlin.core.gateway.SavedGateway
import dev.hermeskotlin.core.inbox.InboxApi
import dev.hermeskotlin.core.inbox.InboxStore
import dev.hermeskotlin.core.inbox.NativeInboxApi
import dev.hermeskotlin.core.network.createHttpClient
import dev.hermeskotlin.core.push.PushApi
import dev.hermeskotlin.core.push.PushGateway
import dev.hermeskotlin.core.push.PushKeys
import dev.hermeskotlin.core.push.PushRegistration
import dev.hermeskotlin.core.push.PushSetup
import dev.hermeskotlin.core.rpc.RpcTransport
import dev.hermeskotlin.core.settings.SettingsStore
import dev.hermeskotlin.core.storage.InMemoryKeyValueStore
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockEngineConfig
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class NativeInboxViewModelTest {

    private val dispatcher = UnconfinedTestDispatcher()
    private val one = SavedGateway("https://one.example.ts.net")
    private val two = SavedGateway("https://two.example.ts.net")
    private val json = headersOf(HttpHeaders.ContentType, "application/json")

    @BeforeTest fun setUp() = Dispatchers.setMain(dispatcher)
    @AfterTest fun tearDown() = Dispatchers.resetMain()

    private object Keys : PushKeys {
        override val deviceId = "device-1"
        override fun registration(name: String): PushRegistration = error("not registering in tests")
        override fun pinned(gatewayUrl: String): PushGateway? = null
        override fun accepts(keys: PushGateway) = false
        override fun pin(gatewayUrl: String, keys: PushGateway) = Unit
        override fun retire(gatewayUrl: String) = Unit
        override fun retired(gatewayUrl: String) = emptySet<String>()
        override fun forgetRetired(gatewayUrl: String, deviceId: String) = Unit
        override fun pinnedGatewayUrl(): String? = null
    }

    /**
     * A gateway socket answering each call through [answer] (method, params): a JSON result, or `error:<code>`
     * for a JSON-RPC error. Every call is kept in [calls]; the herald-push plugin's `command.dispatch` is a call too.
     */
    private class Gateway(private val answer: (String, JsonObject) -> String) : RpcTransport {
        private val inbound = Channel<String>(Channel.UNLIMITED).apply {
            trySend("""{"jsonrpc":"2.0","method":"event","params":{"type":"gateway.ready","payload":{}}}""")
        }
        val calls = mutableListOf<Pair<String, JsonObject>>()

        /** While set, each call waits for it before it is answered. */
        var gate: CompletableDeferred<Unit>? = null

        override val incoming: Flow<String> = inbound.receiveAsFlow()

        override suspend fun send(text: String) {
            val message = Json.parseToJsonElement(text).jsonObject
            val id = message["id"] ?: return
            val method = message["method"]?.jsonPrimitive?.content ?: return
            val params = message["params"]?.jsonObject ?: JsonObject(emptyMap())
            calls += method to params
            gate?.await()
            val reply = answer(method, params)
            inbound.send(
                if (reply.startsWith("error:")) """{"jsonrpc":"2.0","id":$id,"error":{"code":${reply.removePrefix("error:")},"message":"no"}}"""
                else """{"jsonrpc":"2.0","id":$id,"result":$reply}""",
            )
        }

        override suspend fun close(code: Short, reason: String) {
            inbound.close()
        }

        fun sent(method: String) = calls.filter { it.first == method }.map { it.second }
    }

    private suspend fun TestScope.connect(socket: Gateway, client: io.ktor.client.HttpClient? = null): GatewayConnection {
        val config = MockEngineConfig()
        config.dispatcher = dispatcher
        config.addHandler { respond("""{"ticket":"T","ttl_seconds":30}""", HttpStatusCode.OK, json) }
        val cookies = PersistentCookiesStorage(InMemoryKeyValueStore())
        val http = client ?: createHttpClient(MockEngine(config), cookies)
        val connection = GatewayConnection(AuthApi(http, cookies), { _, _ -> socket }, backgroundScope)
        connection.start(one.gatewayUrl)
        connection.state.first { it is ConnectionState.Connected }
        return connection
    }

    /** The native Inbox alone: no push registration, settings or plugin anywhere in reach of it. */
    private suspend fun TestScope.viewModel(socket: Gateway): NativeInboxViewModel {
        val connection = connect(socket)
        return NativeInboxViewModel(NativeInboxApi(connection), connection)
    }

    private fun item(session: String, at: Double, unread: Boolean = false, running: Boolean = false) =
        """{"session_id":"$session","job_id":"job-$session","job_name":"Briefing $session","delivered_at":$at,"preview":"Rain later.","unread":$unread,"running":$running}"""

    private fun list(vararg items: String, unread: Int) = """{"items":[${items.joinToString(",")}],"unread_count":$unread}"""

    /** A gateway whose Inbox holds what [held] says now: `inbox.read` moves a run between read and unread. */
    private class Held(var items: MutableMap<String, Boolean>) {
        fun answer(method: String, params: JsonObject): String = when (method) {
            "inbox.list" -> {
                val rows = items.entries.mapIndexed { i, (id, unread) ->
                    """{"session_id":"$id","job_id":"j","job_name":"Briefing $id","delivered_at":${1_000 - i},"preview":"Rain.","unread":$unread,"running":false}"""
                }
                """{"items":[${rows.joinToString(",")}],"unread_count":${items.values.count { it }}}"""
            }
            "inbox.read" -> {
                val id = params["session_id"]!!.jsonPrimitive.content
                val read = (params["read"] as JsonPrimitive).content == "true"
                items[id] = !read
                """{"session_id":"$id","unread":${!read}}"""
            }
            else -> "{}"
        }
    }

    @Test
    fun theGatewaysReportsShowWithoutAnyPushRegistration() = runTest(dispatcher) {
        val socket = Gateway { _, _ -> list(item("old", 100.0), item("new", 200.0, unread = true), unread = 1) }
        val vm = viewModel(socket)
        vm.bind(one)
        val state = vm.state.value
        assertTrue(state.supported)
        assertEquals(listOf("new", "old"), state.items.map { it.sessionId })
        assertEquals(1, state.unreadCount)
        assertEquals(listOf(NativeInboxApi.PAGE), socket.sent("inbox.list").map { it["limit"]!!.jsonPrimitive.content.toInt() })
    }

    @Test
    fun aGatewayWithoutAnInboxHidesTheSectionAndIsNotAskedAgain() = runTest(dispatcher) {
        val socket = Gateway { _, _ -> "error:-32601" }
        val vm = viewModel(socket)
        vm.bind(one)
        assertFalse(vm.state.value.supported)
        assertEquals(emptyList(), vm.state.value.items)
        assertNull(vm.state.value.message)
        // Coming into sight again doesn't ask a gateway that said it has none.
        vm.setVisible(true)
        vm.setVisible(false)
        vm.setVisible(true)
        assertEquals(1, socket.sent("inbox.list").size)
        // Another gateway may have it.
        vm.bind(two)
        assertEquals(2, socket.sent("inbox.list").size)
    }

    @Test
    fun aReadThatFailsOnceIsNoSectionAndNoBannerAndTheNextLookIsAnotherTry() = runTest(dispatcher) {
        var fail = true
        val socket = Gateway { _, _ -> if (fail) "error:-32000" else list(item("a", 100.0), unread = 0) }
        val vm = viewModel(socket)
        vm.bind(one)
        assertFalse(vm.state.value.supported)
        assertNull(vm.state.value.message)
        assertNull(vm.state.value.error)
        assertFalse(vm.state.value.loading)
        fail = false
        vm.setVisible(true)
        assertEquals(listOf("a"), vm.state.value.items.map { it.sessionId })
        // A later failure leaves what was listed, with why under its label rather than in a banner.
        fail = true
        vm.setVisible(false)
        vm.setVisible(true)
        assertEquals(listOf("a"), vm.state.value.items.map { it.sessionId })
        assertTrue(vm.state.value.supported)
        assertNotNull(vm.state.value.error)
        assertNull(vm.state.value.message)
        // And the next look that works takes it away.
        fail = false
        vm.setVisible(false)
        vm.setVisible(true)
        assertNull(vm.state.value.error)
    }

    @Test
    fun aLookUnderWayIsLoadingUntilTheGatewayAnswers() = runTest(dispatcher) {
        val socket = Gateway { _, _ -> list(item("a", 100.0, unread = true), unread = 1) }
        val vm = viewModel(socket)
        val gate = CompletableDeferred<Unit>()
        socket.gate = gate
        vm.bind(one)
        assertTrue(vm.state.value.loading)
        assertFalse(vm.state.value.supported)
        gate.complete(Unit)
        assertFalse(vm.state.value.loading)
        assertEquals(listOf("a"), vm.state.value.items.map { it.sessionId })
    }

    @Test
    fun markingReadIsShownAtOnceWrittenToTheGatewayAndMarkingUnreadTakesItBack() = runTest(dispatcher) {
        val gateway = Held(mutableMapOf("a" to true, "b" to false))
        val socket = Gateway(gateway::answer)
        val vm = viewModel(socket)
        vm.bind(one)
        assertEquals(1, vm.state.value.unreadCount)
        val a = vm.state.value.items.first { it.sessionId == "a" }
        vm.setRead(a, read = true)
        assertEquals(0, vm.state.value.unreadCount)
        assertFalse(vm.state.value.items.first { it.sessionId == "a" }.unread)
        val write = socket.sent("inbox.read").single()
        assertEquals("a", write["session_id"]!!.jsonPrimitive.content)
        assertEquals("true", write["read"]!!.jsonPrimitive.content)
        assertEquals(false, gateway.items["a"])

        vm.setRead(vm.state.value.items.first { it.sessionId == "a" }, read = false)
        assertEquals(1, vm.state.value.unreadCount)
        assertEquals("false", socket.sent("inbox.read").last()["read"]!!.jsonPrimitive.content)
        // Nothing to write for a state it is in already.
        vm.setRead(vm.state.value.items.first { it.sessionId == "a" }, read = false)
        assertEquals(2, socket.sent("inbox.read").size)
    }

    @Test
    fun aReadTheGatewayRefusesIsTakenBackAndSaid() = runTest(dispatcher) {
        val socket = Gateway { method, _ -> if (method == "inbox.read") "error:-32000" else list(item("a", 100.0, unread = true), unread = 1) }
        val vm = viewModel(socket)
        vm.bind(one)
        vm.setRead(vm.state.value.items.single(), read = true)
        assertTrue(vm.state.value.items.single().unread)
        assertEquals(1, vm.state.value.unreadCount)
        assertNotNull(vm.state.value.message)
        vm.dismissMessage()
        assertNull(vm.state.value.message)
    }

    @Test
    fun openingAnUnreadReportHandsItOverAndCountsItReadWhileARunningOneIsLeftAlone() = runTest(dispatcher) {
        val socket = Gateway(Held(mutableMapOf("a" to true, "b" to true))::answer)
        val vm = viewModel(socket)
        vm.bind(one)
        val opened = mutableListOf<String>()
        backgroundScope.launch { vm.opened.collect { opened += it.sessionId } }
        vm.open(vm.state.value.items.first { it.sessionId == "a" })
        assertEquals(listOf("a"), opened)
        assertEquals(listOf("a"), socket.sent("inbox.read").map { it["session_id"]!!.jsonPrimitive.content })
        assertEquals(1, vm.state.value.unreadCount)
        // A report already read is opened without a write.
        vm.open(vm.state.value.items.first { it.sessionId == "a" })
        assertEquals(listOf("a", "a"), opened)
        assertEquals(1, socket.sent("inbox.read").size)
        // One still running has no result to have read yet.
        vm.open(vm.state.value.items.first { it.sessionId == "b" }.copy(running = true))
        assertEquals(listOf("a", "a", "b"), opened)
        assertEquals(1, socket.sent("inbox.read").size)
    }

    @Test
    fun anotherGatewayStartsCleanAndTheLastOnesListIsDropped() = runTest(dispatcher) {
        var held = true
        val socket = Gateway { _, _ -> list(item(if (held) "first" else "second", 100.0), unread = 0) }
        val vm = viewModel(socket)
        vm.bind(one)
        assertEquals(listOf("first"), vm.state.value.items.map { it.sessionId })
        held = false
        vm.bind(two)
        assertEquals(listOf("second"), vm.state.value.items.map { it.sessionId })
    }

    /** The herald-push feed and the native one on one connection, with this phone's push as [pushAnywhere] says. */
    private suspend fun TestScope.both(socket: Gateway, pushAnywhere: Boolean): Pair<InboxViewModel, NativeInboxViewModel> {
        val config = MockEngineConfig()
        config.dispatcher = dispatcher
        config.addHandler { request ->
            if (request.url.encodedPath == "/api/cron/jobs") respond("""[{"id":"a","name":"A"}]""", HttpStatusCode.OK, json)
            else respond("""{"ticket":"T","ttl_seconds":30}""", HttpStatusCode.OK, json)
        }
        val cookies = PersistentCookiesStorage(InMemoryKeyValueStore())
        val client = createHttpClient(MockEngine(config), cookies)
        val connection = connect(socket, client)
        val settings = SettingsStore(InMemoryKeyValueStore(), backgroundScope)
        settings.settings.first { it != null }
        settings.update { it.copy(pushAnywhere = pushAnywhere) }
        val pushApi = PushApi(connection)
        val push = PushSetup(pushApi, Keys, connection, GatewayRepository(InMemoryKeyValueStore()), settings, backgroundScope) { "Test" }
        val herald = InboxViewModel(InboxApi(pushApi, Keys), InboxStore(InMemoryKeyValueStore(), dispatcher), CronApi(client), push, connection, settings)
        return herald to NativeInboxViewModel(NativeInboxApi(connection), connection)
    }

    private fun plugin(arg: String): String = when {
        arg.startsWith("cron inbox") ->
            """{"ok":true,"runs":[{"bot":"default","job":"a","run":"2026-10-12_00-00-01","label":"a","status":"ok","at":50,"text":"Report"}]}"""
        else -> """{"ok":true,"jobs":{},"failures":false,"default":"off"}"""
    }

    private fun dispatch(params: JsonObject): String =
        """{"type":"plugin","output":${JsonPrimitive(plugin(params["arg"]?.jsonPrimitive?.content.orEmpty())).toString()}}"""

    @Test
    fun withNotificationsAnywhereOffTheGatewaysReportsStillShowAndTheHeraldFeedKeepsItsNotice() = runTest(dispatcher) {
        val socket = Gateway { method, params ->
            when (method) {
                "inbox.list" -> list(item("a", 100.0, unread = true), unread = 1)
                "command.dispatch" -> dispatch(params)
                else -> "{}"
            }
        }
        val (herald, native) = both(socket, pushAnywhere = false)
        herald.bind(one)
        native.bind(one)
        assertEquals(InboxBlock.PushOff, herald.state.value.block)
        assertEquals(listOf("a"), native.state.value.items.map { it.sessionId })
        assertEquals(1, native.state.value.unreadCount)
    }

    @Test
    fun aGatewayWithoutAnInboxHidesOnlyTheNativeSectionAndTheHeraldFeedStaysOn() = runTest(dispatcher) {
        val socket = Gateway { method, params ->
            when (method) {
                "inbox.list" -> "error:-32601"
                "command.dispatch" -> dispatch(params)
                else -> "{}"
            }
        }
        val (herald, native) = both(socket, pushAnywhere = true)
        herald.bind(one)
        native.bind(one)
        assertFalse(native.state.value.supported)
        assertNull(native.state.value.message)
        assertNull(herald.state.value.error)
        assertEquals(listOf("a"), herald.state.value.runs.map { it.job })
    }
}
