package dev.hermeskotlin.ui.bots

import dev.hermeskotlin.core.auth.AuthApi
import dev.hermeskotlin.core.auth.PersistentCookiesStorage
import dev.hermeskotlin.core.bots.Bot
import dev.hermeskotlin.core.bots.BotChatBackend
import dev.hermeskotlin.core.bots.BotChatUnavailableException
import dev.hermeskotlin.core.bots.BotChats
import dev.hermeskotlin.core.bots.BotDraft
import dev.hermeskotlin.core.bots.BotHealth
import dev.hermeskotlin.core.bots.BotSession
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
import dev.hermeskotlin.ui.AppWindow
import dev.hermeskotlin.ui.inbox.Words
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockEngineConfig
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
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
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * A bot just made here, whose Bot Chat another client (Desktop, a second phone) opens in the moment between our
 * `session.create` and our rename: the bot's chat exists, and is the one to open, without a second intro and
 * without "Couldn't make the bot". On the session authority (the rename is a bare -32603 and the title lookup
 * finds the other chat) and on an older gateway (`session.title` answers 4022 "already in use").
 */
@OptIn(ExperimentalCoroutinesApi::class)
class BotsViewModelTakenTest {

    private val dispatcher = UnconfinedTestDispatcher()
    private val gateway = SavedGateway("https://hermes.example.ts.net")
    private val json = headersOf(HttpHeaders.ContentType, "application/json")

    @BeforeTest fun setUp() = Dispatchers.setMain(StandardTestDispatcher(dispatcher.scheduler))
    @AfterTest fun tearDown() = Dispatchers.resetMain()

    /**
     * A gateway on the session [authority] or not, with one profile `work` made by `profiles.create`. When our
     * `session.create` for its Bot Chat comes in, another client has just made the Bot Chat `theirs`: from then
     * on the roster has it (when [listed]), the title lookup finds it, and our rename is refused as each kind of
     * gateway does.
     */
    private class RaceGateway(
        private val scope: CoroutineScope,
        private val authority: Boolean,
        /** Whether the roster lists the other client's chat yet. */
        private val listed: Boolean = true,
        /** Whether our `session.create` fails outright instead (and no other client takes the chat). */
        private val createFails: Boolean = false,
        var fixedRoster: String? = null,
    ) : RpcTransport {
        /** While set, a roster read's answer (the roster as it was when asked) comes this many ms late. */
        var holdRosterMs: Long? = null

        /** While set, a roster read fails. */
        var rosterFails = false
        var editFails = false

        private val inbound = Channel<String>(Channel.UNLIMITED).apply {
            val payload = if (authority) """{"session_authority":true}""" else "{}"
            trySend("""{"jsonrpc":"2.0","method":"event","params":{"type":"gateway.ready","payload":$payload}}""")
        }

        val requests = mutableListOf<Pair<String, JsonObject>>()
        private var made = false
        private var theirs = false

        override val incoming: Flow<String> = inbound.receiveAsFlow()

        override suspend fun send(text: String) {
            val message = Json.parseToJsonElement(text).jsonObject
            val id = message["id"] ?: return
            val method = message["method"]?.jsonPrimitive?.content ?: return
            val params = message["params"]?.jsonObject ?: JsonObject(emptyMap())
            requests += method to params
            val reply = answer(method, params)
            val hold = holdRosterMs.takeIf { method == "profiles.list" }
            scope.launch {
                hold?.let { delay(it) }
                inbound.send(
                    if (reply is Refused) """{"jsonrpc":"2.0","id":$id,"error":{"code":${reply.code},"message":"${reply.message}"}}"""
                    else """{"jsonrpc":"2.0","id":$id,"result":$reply}""",
                )
            }
        }

        private data class Refused(val code: Int, val message: String)

        private fun answer(method: String, params: JsonObject): Any = when (method) {
            "profiles.create" -> { made = true; "{}" }
            "profiles.list" -> if (rosterFails) Refused(5000, "Session store is busy") else fixedRoster ?: roster()
            "profiles.configure" -> if (editFails) Refused(5000, "Profile busy") else """{"applied":{"ui_meta":true}}"""
            "setup.runtime_check" -> """{"ok":true}"""
            "session.create" -> if (createFails) Refused(5000, "Session store is busy") else {
                // The other client's titled create lands first.
                theirs = true
                """{"session_id":"rt-new","stored_session_id":"stored-new","revision":3,"execution_generation":1,"subscription_id":"sub-1"}"""
            }
            "session.mutate" ->
                if (params["operation"]?.jsonPrimitive?.contentOrNull == "rename") Refused(-32603, "internal error") else "{}"
            // hermes-agent v0.22.0 tui_gateway/methods_session.py `session.title`: the store's ValueError is 4022.
            "session.title" -> Refused(4022, "Title 'Bot Chat' is already in use by session theirs")
            "session.list" ->
                if (params["title"] != null && theirs) """{"sessions":[{"session_id":"theirs","title":"Bot Chat"}],"scope":"stored"}"""
                else """{"sessions":[]}"""
            else -> "{}"
        }

        private fun roster(): String {
            val chat = if (theirs && listed) ""","canonical_session":{"id":"theirs","message_count":2}""" else ""
            val work = if (made) """,{"name":"work","ui_meta":{"hermes-bots":{"title":"Work"}}$chat}""" else ""
            return """{"profiles":[{"name":"default","is_default":true}$work],"bot_mode_protocol":true}"""
        }

        override suspend fun close(code: Short, reason: String) {
            inbound.close()
        }

        fun emit(type: String, payload: String = "{}") {
            inbound.trySend("""{"jsonrpc":"2.0","method":"event","params":{"type":"$type","payload":$payload}}""")
        }

        fun sent(method: String): List<JsonObject> = requests.filter { it.first == method }.map { it.second }
    }

    private suspend fun viewModel(
        socket: RaceGateway,
        chats: BotChats? = null,
        onConnection: (GatewayConnection) -> Unit = {},
        cronJobs: () -> String = { """{"jobs":[]}""" },
        /** The socket of each connection after the first, for a test that loses the link. */
        nextSocket: () -> RaceGateway = { socket },
        history: suspend (String?, Int) -> Pair<HttpStatusCode, String> = { _, _ -> error("Unexpected history request") },
    ): BotsViewModel {
        val config = MockEngineConfig()
        config.dispatcher = dispatcher
        config.addHandler { request ->
            val (status, body) = when {
                request.url.encodedPath.endsWith("/mutation-snapshot") ->
                    HttpStatusCode.OK to """{"exists":true,"runtime_generation":1}"""
                request.url.encodedPath.endsWith("/messages") -> history(
                    request.url.parameters["profile"], request.url.parameters["offset"]?.toInt() ?: 0,
                )
                request.url.encodedPath.endsWith("api/cron/jobs") -> HttpStatusCode.OK to cronJobs()
                else -> HttpStatusCode.OK to """{"ticket":"T","ttl_seconds":30}"""
            }
            respond(body, status, json)
        }
        val cookies = PersistentCookiesStorage(InMemoryKeyValueStore())
        val client = createHttpClient(MockEngine(config), cookies)
        val scope = CoroutineScope(dispatcher)
        var opened = 0
        val connection = GatewayConnection(AuthApi(client, cookies), { _, _ -> if (opened++ == 0) socket else nextSocket() }, scope)
        connection.start(gateway.gatewayUrl)
        (connection.state.first { it is ConnectionState.Connected } as ConnectionState.Connected).client.ready.await()
        onConnection(connection)
        val api = BotsApi(connection)
        val host = ChatHost(connection, SessionsApi(client), scope)
        return BotsViewModel(
            api = api,
            chats = chats ?: BotChats(api),
            connection = connection,
            seenStore = SeenStore(InMemoryKeyValueStore()) { 1000.0 },
            modes = SidebarModeStore(InMemoryKeyValueStore()),
            sessions = SessionsApi(client),
            profiles = ProfilesApi(client),
            health = BotHealth(connection, host, scope) { RuntimeCheck(ok = true) },
            cron = CronApi(client),
            models = ModelsApi(connection),
            host = host,
            attention = AttentionTracker(connection, host, ActiveSessions(connection, scope), scope),
        )
    }

    @Test
    fun aLateRosterCannotMarkBotsOnAnotherGateway() = runTest(dispatcher) {
        val first = gateway.gatewayUrl
        val backend = object : BotChatBackend {
            override var gateway = first
            override suspend fun botChat(profile: String): BotSession? = null
            override suspend fun startBotChat(profile: String) = "fresh"
        }
        val chats = BotChats(backend)
        val roster = """{"profiles":[{"name":"work","canonical_session":{"id":"old"}}],"bot_mode_protocol":true}"""
        val socket = RaceGateway(CoroutineScope(dispatcher), authority = false, fixedRoster = roster)
        socket.holdRosterMs = 1000
        val vm = viewModel(socket, chats)
        vm.bind(first)
        runCurrent()
        assertEquals(1, socket.sent("profiles.list").size)
        backend.gateway = SavedGateway("https://second.example").gatewayUrl
        delay(1500)
        assertEquals("fresh", chats.open(Bot("work")))
    }

    @Test
    fun startingFreshRetiresOnlyTheOriginalGatewaysChat() = runTest(dispatcher) {
        val first = gateway.gatewayUrl
        val second = SavedGateway("https://second.example").gatewayUrl
        val backend = object : BotChatBackend {
            override var gateway = first
            override suspend fun botChat(profile: String): BotSession? = null
            override suspend fun startBotChat(profile: String) = "fresh"
        }
        val chats = BotChats(backend)
        val bot = Bot("work", canonicalSession = BotSession(id = "old"))
        val vm = viewModel(RaceGateway(CoroutineScope(dispatcher), authority = false), chats)
        vm.bind(first)
        runCurrent()
        chats.note(listOf(bot))
        var opened: String? = null
        vm.startFresh(bot) { opened = it }
        backend.gateway = second
        vm.bind(second)
        chats.note(listOf(bot))
        runCurrent()

        assertNull(opened)
        assertFailsWith<BotChatUnavailableException> { chats.open(Bot("work")) }
        backend.gateway = first
        assertEquals("fresh", chats.open(Bot("work")))
    }

    private fun aNewBotsChatTakenElsewhereOpensIt(authority: Boolean) = runTest(dispatcher) {
        val socket = RaceGateway(CoroutineScope(dispatcher), authority)
        val vm = viewModel(socket)
        vm.bind(gateway.gatewayUrl)
        runCurrent()

        var opened: Pair<Bot, String>? = null
        var done = 0
        vm.create(BotDraft(profile = "work", title = "Work"), onDone = { done++ }, onOpened = { bot, id -> opened = bot to id })
        runCurrent()
        vm.busy.first { it == null }
        runCurrent()

        // The bot was made on the gateway either way.
        assertEquals("work", socket.sent("profiles.create").single()["name"]?.jsonPrimitive?.contentOrNull)
        // The other client's Bot Chat opens, the bot's one chat, and it isn't greeted a second time.
        assertTrue(socket.sent("prompt.submit").isEmpty(), "intro sent: ${socket.sent("prompt.submit")}")
        assertNull(vm.state.value.notice, "notice shown: ${vm.state.value.notice}")
        assertEquals("work", opened?.first?.name, "opened: $opened")
        assertEquals("theirs", opened?.second, "opened: $opened")
        // No second chat was started for it.
        assertEquals(1, socket.sent("session.create").size)
        assertEquals(1, done)
    }

    /**
     * The roster doesn't list the other client's chat yet: the chat can't be found to open, which says so (as a tap
     * on the bot would), still without "Couldn't make the bot", an intro or a chat of ours left behind.
     */
    @Test
    fun aNewBotsChatTakenElsewhereThatCantBeFoundYetSaysSo() = runTest(dispatcher) {
        val socket = RaceGateway(CoroutineScope(dispatcher), authority = false, listed = false)
        val vm = viewModel(socket)
        vm.bind(gateway.gatewayUrl)
        runCurrent()

        var opened: Pair<Bot, String>? = null
        var done = 0
        vm.create(BotDraft(profile = "work", title = "Work"), onDone = { done++ }, onOpened = { bot, id -> opened = bot to id })
        runCurrent()
        vm.busy.first { it == null }
        runCurrent()

        assertTrue(socket.sent("prompt.submit").isEmpty(), "intro sent: ${socket.sent("prompt.submit")}")
        assertEquals(Words.Raw("Couldn't open Work's chat. Try again in a moment."), vm.state.value.notice)
        assertNull(opened)
        // Each chat we started was removed again when its title was taken.
        assertEquals(socket.sent("session.create").size, socket.sent("session.delete").size)
        assertEquals(1, done)
    }

    /** The bot is made but its chat can't be started for another reason: the editor, already closed, isn't closed twice. */
    @Test
    fun aNewBotWhoseChatFailsToStartClosesTheEditorOnce() = runTest(dispatcher) {
        val socket = RaceGateway(CoroutineScope(dispatcher), authority = false, createFails = true)
        val vm = viewModel(socket)
        vm.bind(gateway.gatewayUrl)
        runCurrent()

        var opened: Pair<Bot, String>? = null
        var done = 0
        vm.create(BotDraft(profile = "work", title = "Work"), onDone = { done++ }, onOpened = { bot, id -> opened = bot to id })
        runCurrent()
        vm.busy.first { it == null }
        runCurrent()

        assertTrue(socket.sent("prompt.submit").isEmpty(), "intro sent: ${socket.sent("prompt.submit")}")
        assertNull(opened)
        assertTrue(vm.state.value.notice != null, "no notice")
        assertEquals(1, done)
    }

    @Test
    fun rejectedEditKeepsTheEditorOpenUntilRetrySucceeds() = runTest(dispatcher) {
        val socket = RaceGateway(CoroutineScope(dispatcher), authority = true)
        val vm = viewModel(socket)
        vm.bind(gateway.gatewayUrl)
        runCurrent()
        var closed = 0
        val errors = mutableListOf<Words>()
        fun save() = vm.save(Bot(name = "work"), "Updated", null, emptyMap(), onError = { errors.add(it) }) { closed++ }

        socket.editFails = true
        save()
        runCurrent()
        assertEquals(0, closed)
        assertEquals(1, errors.size)
        assertNull(vm.busy.value)

        socket.editFails = false
        save()
        runCurrent()
        assertEquals(1, closed)
        assertEquals(1, errors.size)
        assertEquals(2, socket.sent("profiles.configure").size)
    }

    @Test
    fun rosterLoadsAndWatchesBeforeUnreadHistoryReturns() = runTest(dispatcher, timeout = 10.seconds) {
        val socket = RaceGateway(CoroutineScope(dispatcher), authority = false, fixedRoster = historyRoster())
        val reply = CompletableDeferred<String>()
        val historyStarted = CompletableDeferred<Unit>()
        var reads = 0
        val vm = viewModel(socket) { _, _ ->
            reads++
            historyStarted.complete(Unit)
            HttpStatusCode.OK to reply.await()
        }

        try {
            vm.bind(gateway.gatewayUrl)
            runCurrent()

            vm.refresh()
            historyStarted.await()
            assertFalse(vm.state.value.loading, "The roster must load while history is suspended")
            assertEquals(listOf("work"), vm.state.value.all.map { it.name })
            assertTrue(socket.sent("session.list").isNotEmpty())
            assertTrue(vm.state.value.unread.isEmpty())

            reply.complete("""{"session_id":"chat","messages":[{"role":"assistant","content":"Done.","timestamp":1100}]}""")
            vm.state.first { "work" in it.unread }

            vm.refresh()
            runCurrent()
            assertEquals(1, reads, "An unchanged unread chat does not need its history again")
        } finally {
            reply.complete("""{"session_id":"chat","messages":[]}""")
        }
    }

    private fun historyRoster(activity: Int = 1100, nextActivity: Int? = null): String {
        val next = nextActivity?.let {
            """,{"name":"after","canonical_session":{"id":"chat-after","last_active":$it,"message_count":1}}"""
        }.orEmpty()
        return """{"profiles":[{"name":"work","canonical_session":{"id":"chat","last_active":$activity,"message_count":800}}$next],"bot_mode_protocol":true}"""
    }

    private fun historyPage(vararg rows: String) =
        HttpStatusCode.OK to """{"session_id":"chat","messages":[${rows.joinToString(",")}]}"""

    private fun toolRows(offset: Int = 0, timestamp: Int? = 1100, withIds: Boolean = true) =
        Array(100) { index ->
            val id = if (withIds) """"id":${offset + index + 1},""" else ""
            """{$id"role":"tool","timestamp":$timestamp}"""
        }

    private val readableReply = """{"role":"assistant","content":"Done.","timestamp":1050}"""

    @Test
    fun aReplyOnPageTwoMakesTheBotUnread() = runTest(dispatcher, timeout = 10.seconds) {
        val socket = RaceGateway(CoroutineScope(dispatcher), authority = false, fixedRoster = historyRoster())
        val offsets = mutableListOf<Int>()
        val vm = viewModel(socket) { _, offset ->
            offsets += offset
            if (offset == 0) historyPage(*toolRows()) else historyPage(readableReply)
        }
        vm.bind(gateway.gatewayUrl)
        vm.state.first { "work" in it.unread }
        assertEquals(listOf(0, 100), offsets)
    }

    @Test
    fun aFailedFetchKeepsTheBadgeAndTheNextRefreshCanClearIt() = runTest(dispatcher, timeout = 10.seconds) {
        val socket = RaceGateway(CoroutineScope(dispatcher), authority = false, fixedRoster = historyRoster(nextActivity = 1050))
        var response = historyPage(readableReply)
        var nextResponse = historyPage(readableReply)
        var reads = 0
        val vm = viewModel(socket) { profile, _ ->
            if (profile == "after") nextResponse else {
                reads++
                response
            }
        }
        vm.bind(gateway.gatewayUrl)
        vm.state.first { it.unread == setOf("work", "after") }

        socket.fixedRoster = historyRoster(activity = 1200, nextActivity = 1150)
        response = HttpStatusCode.ServiceUnavailable to "{}"
        nextResponse = historyPage()
        vm.refresh()
        val afterFailure = vm.state.first { "after" !in it.unread }
        assertEquals(2, reads)
        assertEquals(setOf("work"), afterFailure.unread)

        response = historyPage("""{"role":"tool","timestamp":1200}""")
        vm.refresh()
        vm.state.first { it.unread.isEmpty() }
        assertEquals(3, reads)
    }

    @Test
    fun anUntimedToolRowDoesNotExtendAReadPage() = runTest(dispatcher, timeout = 10.seconds) {
        val offsets = scannedOffsets { offset ->
            if (offset == 0) {
                val rows = toolRows(timestamp = 900)
                rows[99] = """{"id":100,"role":"tool"}"""
                historyPage(*rows)
            } else historyPage()
        }
        assertEquals(listOf(0), offsets)
    }

    @Test
    fun aRepeatedPageWithoutRowIdsStopsTheScan() = runTest(dispatcher, timeout = 10.seconds) {
        val offsets = scannedOffsets { offset ->
            if (offset < 200) historyPage(*toolRows(withIds = false)) else historyPage()
        }
        assertEquals(listOf(0, 100), offsets)
    }

    @Test
    fun pagesWithoutTimestampsCannotKeepTheScanGoingForever() = runTest(dispatcher, timeout = 10.seconds) {
        val offsets = scannedOffsets { offset ->
            if (offset < 700) historyPage(*toolRows(offset, timestamp = null)) else historyPage()
        }
        assertEquals(listOf(0, 100, 200, 300, 400), offsets)
    }

    private suspend fun scannedOffsets(
        page: (Int) -> Pair<HttpStatusCode, String>,
    ): List<Int> {
        val socket = RaceGateway(CoroutineScope(dispatcher), authority = false, fixedRoster = historyRoster(nextActivity = 1050))
        val offsets = mutableListOf<Int>()
        val vm = viewModel(socket) { profile, offset ->
            if (profile == "after") historyPage(readableReply) else {
                offsets += offset
                page(offset)
            }
        }
        vm.bind(gateway.gatewayUrl)
        // The second bot's badge confirms the worker has finished the first bot's scan.
        assertEquals(setOf("after"), vm.state.first { "after" in it.unread }.unread)
        return offsets
    }

    @Test
    fun aPageThatReachesTheLastLookEndsTheScan() = runTest(dispatcher, timeout = 10.seconds) {
        // Pages go back in time: the oldest row here is from before the last look (1000), so nothing on the next
        // page is new, even though most of this one came after it.
        val offsets = scannedOffsets { offset ->
            if (offset == 0) {
                val rows = toolRows()
                rows[0] = """{"id":1,"role":"tool","timestamp":900}"""
                historyPage(*rows)
            } else historyPage(readableReply)
        }
        assertEquals(listOf(0), offsets)
    }

    @Test
    fun aHistoryThatCantBeReadBeforeAnyBadgeGoesByTheActivity() = runTest(dispatcher, timeout = 10.seconds) {
        val socket = RaceGateway(CoroutineScope(dispatcher), authority = false, fixedRoster = historyRoster(nextActivity = 1050))
        var history = HttpStatusCode.ServiceUnavailable to "{}"
        val vm = viewModel(socket) { profile, _ -> if (profile == "after") historyPage(readableReply) else history }
        vm.bind(gateway.gatewayUrl)
        // `work` was active after the last look (1100 > 1000) and its history couldn't say otherwise.
        assertEquals(setOf("work", "after"), vm.state.first { "after" in it.unread }.unread)

        // That was a guess: once the history can be read and shows only tool steps, the badge goes.
        history = historyPage("""{"role":"tool","timestamp":1100}""")
        vm.refresh()
        assertEquals(setOf("after"), vm.state.first { "work" !in it.unread }.unread)
    }

    @Test
    fun anOlderRosterReadThatAnswersLastIsDropped() = runTest(dispatcher, timeout = 10.seconds) {
        val socket = RaceGateway(CoroutineScope(dispatcher), authority = false, fixedRoster = historyRoster(nextActivity = 1050))
        val vm = viewModel(socket) { _, _ -> historyPage() }
        vm.bind(gateway.gatewayUrl)
        vm.state.first { it.all.size == 2 }

        // A read asked while both bots were there is slow to answer; meanwhile `after` is removed and a newer
        // read shows that.
        socket.holdRosterMs = 10_000
        vm.refresh()
        runCurrent()
        socket.holdRosterMs = null
        socket.fixedRoster = historyRoster()
        vm.refresh()
        assertEquals(listOf("work"), vm.state.first { it.all.size == 1 }.all.map { it.name })

        // The slow answer comes in (well inside the request's 30 s timeout) and changes nothing.
        delay(15_000)
        assertEquals(3, socket.sent("profiles.list").size)
        assertEquals(listOf("work"), vm.state.value.all.map { it.name })
        assertNull(vm.state.value.error)
    }

    @Test
    fun anOlderRosterReadThatFailsLastShowsNoError() = runTest(dispatcher, timeout = 10.seconds) {
        val socket = RaceGateway(CoroutineScope(dispatcher), authority = false, fixedRoster = historyRoster(nextActivity = 1050))
        val vm = viewModel(socket) { _, _ -> historyPage() }
        vm.bind(gateway.gatewayUrl)
        vm.state.first { it.all.size == 2 }

        // A read that will fail is slow to answer; a newer one shows the roster meanwhile.
        socket.holdRosterMs = 10_000
        socket.rosterFails = true
        vm.refresh()
        runCurrent()
        socket.holdRosterMs = null
        socket.rosterFails = false
        vm.refresh()
        runCurrent()

        // Its failure comes in after, and says nothing about the roster on screen.
        delay(15_000)
        assertEquals(3, socket.sent("profiles.list").size)
        assertNull(vm.state.value.error)
        assertEquals(listOf("work", "after"), vm.state.value.all.map { it.name })
    }

    @Test
    fun aRosterReadAskedBeforeAPinDoesNotUndoIt() = runTest(dispatcher, timeout = 10.seconds) {
        val socket = RaceGateway(CoroutineScope(dispatcher), authority = false, fixedRoster = historyRoster(nextActivity = 1050))
        val vm = viewModel(socket) { _, _ -> historyPage() }
        vm.bind(gateway.gatewayUrl)
        val after = vm.state.first { it.all.size == 2 }.all.single { it.name == "after" }
        fun afterPinned() = vm.state.value.all.single { it.name == "after" }.meta.pinned

        // A poll read, asked before the pin, answers in 1 s; the pin's own read takes 5 s.
        socket.holdRosterMs = 1_000
        vm.refresh()
        runCurrent()
        socket.holdRosterMs = 5_000
        socket.fixedRoster = historyRoster(nextActivity = 1050).replace(""""name":"after",""", """"name":"after","ui_meta":{"hermes-bots":{"pinned":true}},""")
        vm.setPinned(after, true)
        runCurrent()
        assertTrue(afterPinned())

        // The older answer lands first and doesn't unpin it on screen.
        delay(2_000)
        assertTrue(afterPinned())
        delay(5_000)
        assertTrue(afterPinned())
    }

    @Test
    fun aFreshChatWhoseHistoryCantBeReadGoesByTheActivity() = runTest(dispatcher, timeout = 10.seconds) {
        fun roster(chat: String) =
            """{"profiles":[{"name":"work","canonical_session":{"id":"$chat","last_active":1100,"message_count":3}},""" +
                """{"name":"after","canonical_session":{"id":"chat-after","last_active":1050,"message_count":1}}],"bot_mode_protocol":true}"""
        val socket = RaceGateway(CoroutineScope(dispatcher), authority = false, fixedRoster = roster("chat"))
        var history = historyPage("""{"role":"tool","timestamp":1100}""")
        val vm = viewModel(socket) { profile, _ -> if (profile == "after") historyPage(readableReply) else history }
        vm.bind(gateway.gatewayUrl)
        // `work`'s first chat was read: only tool steps since the last look.
        assertEquals(setOf("after"), vm.state.first { "after" in it.unread }.unread)

        // It starts a fresh chat, whose history can't be read yet: what the first chat said doesn't answer for it.
        socket.fixedRoster = roster("chat-2")
        history = HttpStatusCode.ServiceUnavailable to "{}"
        vm.refresh()
        assertEquals(setOf("work", "after"), vm.state.first { "work" in it.unread }.unread)
    }

    @Test
    fun aChatReadBeforeKeepsItsBadgeWhenItsHistoryCantBeReadAgain() = runTest(dispatcher, timeout = 10.seconds) {
        val socket = RaceGateway(CoroutineScope(dispatcher), authority = false, fixedRoster = historyRoster(nextActivity = 1050))
        var history = historyPage("""{"role":"tool","timestamp":1100}""")
        var reads = 0
        val vm = viewModel(socket) { profile, _ ->
            if (profile == "after") historyPage(readableReply) else {
                reads++
                history
            }
        }
        vm.bind(gateway.gatewayUrl)
        assertEquals(setOf("after"), vm.state.first { "after" in it.unread }.unread)

        // Another tool step in the same chat, and this time its history can't be read: it was read here before,
        // so the badge stays as it was rather than going by the activity.
        socket.fixedRoster = historyRoster(activity = 1200, nextActivity = 1050)
        history = HttpStatusCode.ServiceUnavailable to "{}"
        vm.refresh()
        while (reads < 2) delay(100)
        runCurrent()
        assertEquals(setOf("after"), vm.state.value.unread)
    }

    @Test
    fun onTheSessionAuthorityANewBotsChatTakenElsewhereOpensIt() = aNewBotsChatTakenElsewhereOpensIt(authority = true)

    @Test
    fun onAnOlderGatewayANewBotsChatTakenElsewhereOpensIt() = aNewBotsChatTakenElsewhereOpensIt(authority = false)

    @Test
    fun switchingGatewayClearsTheBotModelPicker() = runTest(dispatcher, timeout = 10.seconds) {
        val socket = RaceGateway(CoroutineScope(dispatcher), authority = false, fixedRoster = """{"profiles":[{"name":"work"}],"bot_mode_protocol":true}""")
        val vm = viewModel(socket)
        vm.bind(gateway.gatewayUrl)
        vm.loadModels(Bot(name = "work"))
        vm.modelPicker.first { !it.loading && (it.catalog != null || it.error != null) }

        vm.bind(SavedGateway("https://other.example.ts.net").gatewayUrl)
        assertEquals(dev.hermeskotlin.ui.chat.ModelPickerState(), vm.modelPicker.value)
    }

    @Test
    fun rosterPollPausesWhileIdleAndRefreshesOnReturn() = runTest(dispatcher, timeout = 10.seconds) {
        val socket = RaceGateway(CoroutineScope(dispatcher), authority = false, fixedRoster = """{"profiles":[{"name":"work"}],"bot_mode_protocol":true}""")
        lateinit var connection: GatewayConnection
        val vm = viewModel(socket, onConnection = { connection = it })
        vm.bind(gateway.gatewayUrl)
        vm.state.first { it.all.size == 1 }
        runCurrent()
        vm.setVisible(true)
        vm.setMode(dev.hermeskotlin.core.bots.SidebarMode.Bots, remember = false)
        runCurrent()

        connection.setIdle(true)
        runCurrent()
        val idleStart = socket.sent("profiles.list").size

        delay(120_000)
        runCurrent()
        assertEquals(idleStart, socket.sent("profiles.list").size)

        // Leaving idle refreshes immediately once and resumes the 30 s poll.
        connection.setIdle(false)
        runCurrent()
        assertEquals(idleStart + 1, socket.sent("profiles.list").size)
        delay(31_000)
        runCurrent()
        assertEquals(idleStart + 2, socket.sent("profiles.list").size)
        vm.setVisible(false)
    }

    @Test
    fun cronChangedWhileIdleRefreshesRoutinesOnReturnOutsideBotsTab() = runTest(dispatcher, timeout = 10.seconds) {
        val socket = RaceGateway(CoroutineScope(dispatcher), authority = false, fixedRoster = """{"profiles":[{"name":"work"}],"bot_mode_protocol":true}""")
        lateinit var connection: GatewayConnection
        var cronReads = 0
        val vm = viewModel(
            socket,
            onConnection = { connection = it },
            cronJobs = { cronReads++; """{"jobs":[]}""" },
        )
        vm.bind(gateway.gatewayUrl)
        vm.state.first { it.all.size == 1 }
        vm.setVisible(true)
        while (cronReads < 1) delay(10)
        runCurrent()
        val beforeIdle = cronReads

        // Stay on Chats tab (sidebar open, not watching Bots roster), go idle, and receive cron.changed.
        connection.setIdle(true)
        runCurrent()
        socket.emit("cron.changed")
        delay(1_000)
        runCurrent()
        assertEquals(beforeIdle, cronReads)

        // Leaving idle refreshes routines promptly even though the Bots tab is not open.
        connection.setIdle(false)
        delay(10)
        runCurrent()
        assertEquals(beforeIdle + 1, cronReads)
        vm.setVisible(false)
    }

    /** A bots sidebar whose roster has the bot `work`, closed again at the end of [block], pass or fail: open, it polls forever. */
    private suspend fun withSidebar(cronJobs: () -> String, block: suspend (BotsViewModel, RaceGateway) -> Unit) {
        val socket = RaceGateway(CoroutineScope(dispatcher), authority = false, fixedRoster = """{"profiles":[{"name":"work"}],"bot_mode_protocol":true}""")
        val vm = viewModel(socket, cronJobs = cronJobs)
        vm.bind(gateway.gatewayUrl)
        vm.state.first { it.all.size == 1 }
        try {
            block(vm, socket)
        } finally {
            vm.setVisible(false)
        }
    }

    @Test
    fun routinesAreNotReadWhileTheSidebarIsClosed() = runTest(dispatcher, timeout = 10.seconds) {
        var cronReads = 0
        withSidebar(cronJobs = { cronReads++; "[]" }) { vm, socket ->
            // The scheduler's ticks, while the user reads a chat.
            repeat(20) {
                socket.emit("cron.changed")
                delay(5_000)
            }
            assertEquals(0, cronReads)

            // The sidebar opens: one read brings what all of them changed.
            vm.setVisible(true)
            delay(10)
            assertEquals(1, cronReads)

            // Opened again with nothing new, it has nothing to read.
            vm.setVisible(false)
            delay(10)
            vm.setVisible(true)
            delay(1_000)
            assertEquals(1, cronReads)
        }
    }

    @Test
    fun aBurstOfChangedRoutinesIsReadOnTheMinute() = runTest(dispatcher, timeout = 10.seconds) {
        var cronReads = 0
        var jobs = "[]"
        withSidebar(cronJobs = { cronReads++; jobs }) { vm, socket ->
            vm.setVisible(true)
            delay(1_000)
            assertEquals(1, cronReads)

            // Eleven within the minute, the last with a routine that failed.
            repeat(11) {
                if (it == 10) jobs = failedBrief
                socket.emit("cron.changed")
                delay(5_000)
            }
            assertEquals(1, cronReads)
            delay(5_000)
            assertEquals(2, cronReads)
            assertEquals(setOf("work"), vm.failingRoutines.first { it.isNotEmpty() }.keys)
        }
    }

    private val failedBrief = """[{"id":"r","name":"[bot:work] Brief","profile":"work","last_status":"error","last_error":"No model"}]"""

    @Test
    fun aWorkingBotsRowDoesNotReadAllRoutinesAtEachChange() = runTest(dispatcher, timeout = 10.seconds) {
        var cronReads = 0
        withSidebar(cronJobs = { cronReads++; "[]" }) { vm, socket ->
            vm.setMode(dev.hermeskotlin.core.bots.SidebarMode.Bots, remember = false)
            vm.setVisible(true)
            delay(1_000)
            assertEquals(1, cronReads)

            // Two minutes of work, each step with a new row for the bot.
            repeat(60) {
                socket.fixedRoster = """{"profiles":[{"name":"work","last_session":{"id":"chat","last_active":${1100 + it},"message_count":${10 + it}}}],"bot_mode_protocol":true}"""
                socket.emit("sessions.changed")
                delay(2_000)
            }
            assertTrue(vm.state.value.all.single().lastSession?.messageCount?.let { it > 50 } == true)
            assertEquals(3, cronReads)
        }
    }

    /** The gateway tells of the jobs of the profile it runs as only. */
    @Test
    fun anotherProfilesFailedRoutineShowsWithinAMinuteWithoutAnEvent() = runTest(dispatcher, timeout = 10.seconds) {
        var cronReads = 0
        var jobs = "[]"
        withSidebar(cronJobs = { cronReads++; jobs }) { vm, _ ->
            // The Chats side, whose Bots tab counts what needs the user.
            val watching = CoroutineScope(dispatcher).launch { vm.needsYou.collect {} }
            vm.setVisible(true)
            delay(1_000)
            jobs = failedBrief
            delay(61_000)
            assertEquals(listOf("work"), vm.needsYou.value.map { it.bot.name })
            assertEquals(2, cronReads)

            // Out of sight nothing is read, and what changed there meanwhile is, as the sidebar opens.
            vm.setVisible(false)
            jobs = "[]"
            delay(600_000)
            assertEquals(2, cronReads)
            vm.setVisible(true)
            delay(100)
            assertEquals(3, cronReads)
            assertEquals(emptyList(), vm.needsYou.value)

            // Nor is it with the desktop's window in the tray, where the sidebar stays open.
            AppWindow.shown.value = false
            try {
                jobs = failedBrief
                delay(600_000)
                assertEquals(3, cronReads)
            } finally {
                AppWindow.shown.value = true
            }
            delay(1_000)
            assertEquals(4, cronReads)
            assertEquals(listOf("work"), vm.needsYou.value.map { it.bot.name })
            watching.cancel()
        }
    }

    @Test
    fun theBotsTabsCountStaysRightOnHub() = runTest(dispatcher, timeout = 10.seconds) {
        var cronReads = 0
        var jobs = "[]"
        withSidebar(cronJobs = { cronReads++; jobs }) { vm, socket ->
            val watching = CoroutineScope(dispatcher).launch { vm.needsYou.collect {} }
            vm.setMode(dev.hermeskotlin.core.bots.SidebarMode.Bots, remember = false)
            vm.setVisible(true, onHub = true)
            delay(1_000)
            assertEquals(1, cronReads)
            assertEquals(emptyList(), vm.needsYou.value)

            // Hub covers the bots' rows, so an agent at work doesn't have them read.
            val rosters = socket.sent("profiles.list").size
            repeat(10) {
                socket.emit("sessions.changed")
                delay(2_000)
            }
            assertEquals(rosters, socket.sent("profiles.list").size)

            // A routine fails, and later works again.
            jobs = failedBrief
            delay(60_000)
            assertEquals(listOf("work"), vm.needsYou.value.map { it.bot.name })
            jobs = "[]"
            delay(60_000)
            assertEquals(emptyList(), vm.needsYou.value)
            assertEquals(3, cronReads)
            watching.cancel()
        }
    }

    @Test
    fun aRoutineThatFailedWhileTheLinkWasDownIsMarkedOnceItIsBack() = runTest(dispatcher, timeout = 10.seconds) {
        fun socket() = RaceGateway(CoroutineScope(dispatcher), authority = false, fixedRoster = """{"profiles":[{"name":"work"}],"bot_mode_protocol":true}""")
        lateinit var connection: GatewayConnection
        var cronReads = 0
        var jobs = "[]"
        val vm = viewModel(socket(), onConnection = { connection = it }, cronJobs = { cronReads++; jobs }, nextSocket = ::socket)
        vm.bind(gateway.gatewayUrl)
        vm.state.first { it.all.size == 1 }
        try {
            // The Chats side, whose Bots tab counts the failing routines.
            vm.setVisible(true)
            delay(5_000)
            assertEquals(1, cronReads)

            connection.stop()
            delay(5_000)
            jobs = """[{"id":"r","name":"[bot:work] Brief","profile":"work","last_status":"error","last_error":"No model"}]"""
            connection.start(gateway.gatewayUrl)
            delay(1_000)
            assertEquals(2, cronReads)
            assertEquals(setOf("work"), vm.failingRoutines.first { it.isNotEmpty() }.keys)

            // Down and back with the sidebar closed: read once it opens.
            vm.setVisible(false)
            connection.stop()
            jobs = "[]"
            connection.start(gateway.gatewayUrl)
            delay(120_000)
            assertEquals(2, cronReads)
            vm.setVisible(true)
            delay(1_000)
            assertEquals(3, cronReads)
            assertEquals(emptyMap(), vm.failingRoutines.value)
        } finally {
            vm.setVisible(false)
        }
    }

    @Test
    fun routinesThatCouldNotBeReadAreReadAgain() = runTest(dispatcher, timeout = 10.seconds) {
        var cronReads = 0
        withSidebar(cronJobs = {
            if (++cronReads == 1) "cut off" else """[{"id":"r","name":"[bot:work] Brief","profile":"work","last_status":"error","last_error":"No model"}]"""
        }) { vm, _ ->
            vm.setVisible(true)
            delay(1_000)
            assertEquals(1, cronReads)
            delay(60_000)
            assertEquals(2, cronReads)
            assertEquals(setOf("work"), vm.failingRoutines.first { it.isNotEmpty() }.keys)
        }
    }
}
