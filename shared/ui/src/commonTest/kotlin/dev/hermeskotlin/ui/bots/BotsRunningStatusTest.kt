package dev.hermeskotlin.ui.bots

import dev.hermeskotlin.core.auth.AuthApi
import dev.hermeskotlin.core.auth.PersistentCookiesStorage
import dev.hermeskotlin.core.bots.BotChats
import dev.hermeskotlin.core.bots.BotHealth
import dev.hermeskotlin.core.bots.BotsApi
import dev.hermeskotlin.core.bots.RuntimeCheck
import dev.hermeskotlin.core.bots.SidebarModeStore
import dev.hermeskotlin.core.chat.AttentionTracker
import dev.hermeskotlin.core.chat.ChatHost
import dev.hermeskotlin.core.connection.ConnectionState
import dev.hermeskotlin.core.connection.GatewayConnection
import dev.hermeskotlin.core.cron.CronApi
import dev.hermeskotlin.core.gateway.SavedGateway
import dev.hermeskotlin.core.models.ModelsApi
import dev.hermeskotlin.core.network.createHttpClient
import dev.hermeskotlin.core.profiles.ProfilesApi
import dev.hermeskotlin.core.rpc.RpcTransport
import dev.hermeskotlin.core.sessions.ActiveSessions
import dev.hermeskotlin.core.sessions.SeenStore
import dev.hermeskotlin.core.sessions.SessionsApi
import dev.hermeskotlin.core.storage.InMemoryKeyValueStore
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockEngineConfig
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds

/**
 * Verifies BotsViewModel.runningBots across fresh hydration, live turn events, and multi-profile polling
 * so a busy regular chat in the same profile never marks the canonical Bot Chat row as thinking.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class BotsRunningStatusTest {

    private val dispatcher = UnconfinedTestDispatcher()
    private val gateway = SavedGateway("https://hermes.example.ts.net")
    private val json = headersOf(HttpHeaders.ContentType, "application/json")

    @BeforeTest fun setUp() = Dispatchers.setMain(StandardTestDispatcher(dispatcher.scheduler))
    @AfterTest fun tearDown() = Dispatchers.resetMain()

    private class StatusGateway(
        private val scope: CoroutineScope,
        private val authority: Boolean,
        var rosterJson: String,
        var activeByProfile: MutableMap<String?, List<Pair<String, String>>> = mutableMapOf(),
    ) : RpcTransport {
        private val inbound = Channel<String>(Channel.UNLIMITED).apply {
            val payload = if (authority) """{"session_authority":true}""" else "{}"
            trySend("""{"jsonrpc":"2.0","method":"event","params":{"type":"gateway.ready","payload":$payload}}""")
        }

        override val incoming: Flow<String> = inbound.receiveAsFlow()

        override suspend fun send(text: String) {
            val message = Json.parseToJsonElement(text).jsonObject
            val id = message["id"] ?: return
            val method = message["method"]?.jsonPrimitive?.content ?: return
            val params = message["params"]?.jsonObject ?: JsonObject(emptyMap())
            val reply = when (method) {
                "profiles.list" -> rosterJson
                "session.active_list" -> activeListReply(params["profile"]?.jsonPrimitive?.contentOrNull)
                "session.resume" -> resumeReply(params["session_id"]?.jsonPrimitive?.contentOrNull)
                "session.list" -> """{"sessions":[]}"""
                else -> "{}"
            }
            scope.launch {
                inbound.send("""{"jsonrpc":"2.0","id":$id,"result":$reply}""")
            }
        }

        private fun resumeReply(storedId: String?): String {
            val id = storedId ?: "unknown"
            val running = activeByProfile.values.flatten().any { (key, status) ->
                key == id && (status == "working" || status == "waiting")
            }
            return """{"session_id":"rt-$id","running":$running}"""
        }

        private fun activeListReply(profile: String?): String {
            val rows = if (authority) {
                activeByProfile[profile].orEmpty()
            } else {
                activeByProfile.values.flatten()
            }
            val sessions = rows.joinToString(",") { (storedId, status) ->
                """{"id":"rt-$storedId","session_key":"$storedId","status":"$status","title":""}"""
            }
            return """{"sessions":[$sessions]}"""
        }

        fun emit(type: String, sessionId: String? = null, payload: String = "{}") {
            val session = sessionId?.let { ""","session_id":"$it"""" }.orEmpty()
            inbound.trySend("""{"jsonrpc":"2.0","method":"event","params":{"type":"$type"$session,"payload":$payload}}""")
        }

        fun dropConnection() {
            inbound.close()
        }

        override suspend fun close(code: Short, reason: String) {
            inbound.close()
        }
    }

    private data class Harness(
        val vm: BotsViewModel,
        val attention: AttentionTracker,
        val host: ChatHost,
        val connection: GatewayConnection,
        val currentSocket: () -> StatusGateway,
        val connectCount: () -> Int,
    )

    private suspend fun setup(
        authority: Boolean,
        rosterJson: String,
        activeByProfile: MutableMap<String?, List<Pair<String, String>>>,
        scope: CoroutineScope,
    ): Harness {
        var nowMs = 1_000L
        var connects = 0
        lateinit var latestSocket: StatusGateway
        val config = MockEngineConfig()
        config.dispatcher = dispatcher
        config.addHandler { request ->
            val body = when {
                request.url.encodedPath.endsWith("api/cron/jobs") -> """{"jobs":[]}"""
                request.url.encodedPath.endsWith("/messages") -> """{"session_id":"s","messages":[]}"""
                else -> """{"ticket":"T","ttl_seconds":30}"""
            }
            respond(body, HttpStatusCode.OK, json)
        }
        val cookies = PersistentCookiesStorage(InMemoryKeyValueStore())
        val client = createHttpClient(MockEngine(config), cookies)
        val connection = GatewayConnection(
            auth = AuthApi(client, cookies),
            openSocket = { _, _ ->
                connects++
                StatusGateway(scope, authority, rosterJson, activeByProfile).also { latestSocket = it }
            },
            scope = scope,
        )
        connection.start(gateway.gatewayUrl)
        (connection.state.first { it is ConnectionState.Connected } as ConnectionState.Connected).client.ready.await()
        val api = BotsApi(connection)
        val active = ActiveSessions(
            connection = connection,
            scope = scope,
            pollMs = 60_000,
            settleMs = 50,
            clock = { nowMs += 100; nowMs },
        )
        val host = ChatHost(connection, SessionsApi(client), scope, active = active)
        val attention = AttentionTracker(connection, host, active, scope, clock = { nowMs += 100; nowMs })
        val vm = BotsViewModel(
            api = api,
            chats = BotChats(api),
            connection = connection,
            seenStore = SeenStore(InMemoryKeyValueStore()) { 1000.0 },
            modes = SidebarModeStore(InMemoryKeyValueStore()),
            sessions = SessionsApi(client),
            profiles = ProfilesApi(client),
            health = BotHealth(connection, host, scope) { RuntimeCheck(ok = true) },
            cron = CronApi(client),
            models = ModelsApi(connection),
            host = host,
            attention = attention,
            active = active,
        )
        return Harness(vm, attention, host, connection, { latestSocket }, { connects })
    }

    private val twoBotRoster =
        """{"profiles":[{"name":"work","canonical_session":{"id":"work-bot","preview":"Bot reply"},"last_session":{"id":"work-regular","preview":"Regular chat"}},{"name":"ops","canonical_session":{"id":"ops-bot","preview":"Ops reply"},"last_session":{"id":"ops-regular","preview":"Ops regular"}}],"bot_mode_protocol":true}"""

    private fun freshHydrationIgnoresBusyRegularSession(authority: Boolean) = runTest(dispatcher, timeout = 10.seconds) {
        val active = mutableMapOf<String?, List<Pair<String, String>>>(
            "work" to listOf("work-regular" to "working"),
            "ops" to listOf("ops-bot" to "working"),
        )
        val harness = setup(authority, twoBotRoster, active, backgroundScope)
        val collectJob = backgroundScope.launch { harness.vm.runningBots.collect {} }

        harness.vm.bind(gateway.gatewayUrl)
        harness.vm.setVisible(true)
        runCurrent()
        assertEquals(2, harness.vm.state.value.all.size, "roster should load immediately: state=${harness.vm.state.value}")
        advanceTimeBy(200)
        runCurrent()

        // Only ops has its canonical Bot Chat running; work has an active regular chat and an idle Bot Chat.
        assertEquals(setOf("ops"), harness.vm.runningBots.value)
        assertEquals(true, harness.attention.running.value["work-regular"])

        harness.vm.setVisible(false)
        collectJob.cancel()
        advanceTimeBy(6_000)
        runCurrent()
    }

    @Test
    fun freshHydrationOnSessionAuthorityIgnoresBusyRegularSession() = freshHydrationIgnoresBusyRegularSession(authority = true)

    @Test
    fun freshHydrationOnLegacyGatewayIgnoresBusyRegularSession() = freshHydrationIgnoresBusyRegularSession(authority = false)

    @Test
    fun liveTurnEventsTrackOnlyCanonicalBotChatAndClearWhenBotChatEnds() = runTest(dispatcher, timeout = 10.seconds) {
        val active = mutableMapOf<String?, List<Pair<String, String>>>()
        val harness = setup(authority = true, twoBotRoster, active, backgroundScope)
        val collectJob = backgroundScope.launch { harness.vm.runningBots.collect {} }

        harness.vm.bind(gateway.gatewayUrl)
        harness.vm.setVisible(true)
        runCurrent()
        assertEquals(2, harness.vm.state.value.all.size, "roster should load immediately: state=${harness.vm.state.value}")
        advanceTimeBy(200)
        runCurrent()
        assertEquals(emptySet(), harness.vm.runningBots.value)

        // Regular chat starts a turn: Bot Chat row must remain idle while regular chat stays tracked as running.
        harness.attention.watched("rt-work-regular", "work-regular", running = true, openRequests = emptyList(), profile = "work")
        active["work"] = listOf("work-regular" to "working")
        harness.currentSocket().emit("message.start", sessionId = "rt-work-regular")
        advanceTimeBy(200)
        runCurrent()
        assertEquals(emptySet(), harness.vm.runningBots.value)
        assertEquals(true, harness.attention.running.value["work-regular"])

        // Canonical Bot Chat starts a turn: Bot Chat row becomes active.
        harness.attention.watched("rt-work-bot", "work-bot", running = true, openRequests = emptyList(), profile = "work")
        active["work"] = listOf("work-regular" to "working", "work-bot" to "working")
        harness.currentSocket().emit("message.start", sessionId = "rt-work-bot")
        advanceTimeBy(200)
        runCurrent()
        assertEquals(setOf("work"), harness.vm.runningBots.value)

        // Canonical Bot Chat finishes while the regular chat is still running: Bot Chat row clears.
        active["work"] = listOf("work-regular" to "working")
        harness.currentSocket().emit("message.complete", sessionId = "rt-work-bot")
        advanceTimeBy(200)
        runCurrent()
        assertEquals(emptySet(), harness.vm.runningBots.value)
        assertEquals(true, harness.attention.running.value["work-regular"])

        harness.vm.setVisible(false)
        collectJob.cancel()
        advanceTimeBy(6_000)
        runCurrent()
    }

    @Test
    fun reloadReconnectAndChatSwitchPreserveCanonicalBotChatStatus() = runTest(dispatcher, timeout = 10.seconds) {
        val active = mutableMapOf<String?, List<Pair<String, String>>>(
            "work" to listOf("work-regular" to "working"),
        )
        val harness = setup(authority = true, twoBotRoster, active, backgroundScope)
        val collectJob = backgroundScope.launch { harness.vm.runningBots.collect {} }

        harness.vm.bind(gateway.gatewayUrl)
        harness.vm.setVisible(true)
        runCurrent()
        advanceTimeBy(200)
        runCurrent()
        assertEquals(emptySet(), harness.vm.runningBots.value)
        assertEquals(true, harness.attention.running.value["work-regular"])

        // Open the busy regular chat through ChatHost, then switch to the idle canonical Bot Chat.
        val regular = harness.host.open(gateway.gatewayUrl, "work-regular", null, profile = "work")
        regular.state.first { it.runtimeSessionId == "rt-work-regular" && it.running }
        advanceTimeBy(200)
        runCurrent()
        assertEquals(emptySet(), harness.vm.runningBots.value)
        assertEquals(true, harness.attention.running.value["work-regular"])

        val botChat = harness.host.open(gateway.gatewayUrl, "work-bot", null, profile = "work")
        botChat.state.first { it.runtimeSessionId == "rt-work-bot" && !it.running }
        advanceTimeBy(200)
        runCurrent()
        assertEquals(emptySet(), harness.vm.runningBots.value)
        assertEquals(true, harness.attention.running.value["work-regular"])

        // Reload roster and re-open sidebar while the regular chat is still running.
        harness.vm.refresh()
        harness.currentSocket().emit("sessions.changed")
        harness.vm.setVisible(false)
        runCurrent()
        harness.vm.setVisible(true)
        advanceTimeBy(600)
        runCurrent()
        assertEquals(emptySet(), harness.vm.runningBots.value)
        assertEquals(true, harness.attention.running.value["work-regular"])

        // Drop the socket and reconnect with ops's canonical Bot Chat now working alongside work-regular.
        active["ops"] = listOf("ops-bot" to "working")
        harness.currentSocket().dropConnection()
        advanceTimeBy(1_500)
        runCurrent()
        assertEquals(2, harness.connectCount())
        (harness.connection.state.first { it is ConnectionState.Connected } as ConnectionState.Connected).client.ready.await()
        advanceTimeBy(300)
        runCurrent()
        assertEquals(setOf("ops"), harness.vm.runningBots.value)
        assertEquals(true, harness.attention.running.value["work-regular"])
        assertEquals(true, harness.attention.running.value["ops-bot"])

        harness.vm.setVisible(false)
        collectJob.cancel()
        advanceTimeBy(6_000)
        runCurrent()
    }
}
