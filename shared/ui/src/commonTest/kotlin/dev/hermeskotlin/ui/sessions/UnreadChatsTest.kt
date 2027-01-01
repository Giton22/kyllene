package dev.hermeskotlin.ui.sessions

import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.runtime.snapshots.Snapshot
import dev.hermeskotlin.core.auth.AuthApi
import dev.hermeskotlin.core.auth.PersistentCookiesStorage
import dev.hermeskotlin.core.chat.AttentionTracker
import dev.hermeskotlin.core.chat.ChatHost
import dev.hermeskotlin.core.chat.DraftStore
import dev.hermeskotlin.core.chat.LastChatStore
import dev.hermeskotlin.core.connection.GatewayConnection
import dev.hermeskotlin.core.gateway.SavedGateway
import dev.hermeskotlin.core.network.createHttpClient
import dev.hermeskotlin.core.profiles.ProfilesApi
import dev.hermeskotlin.core.projects.ProjectsApi
import dev.hermeskotlin.core.rpc.RpcTransport
import dev.hermeskotlin.core.sessions.ActiveSessions
import dev.hermeskotlin.core.sessions.SeenStore
import dev.hermeskotlin.core.sessions.SessionsApi
import dev.hermeskotlin.core.storage.InMemoryKeyValueStore
import dev.hermeskotlin.core.threads.ThreadsApi
import dev.hermeskotlin.core.threads.ThreadsRepository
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
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** What the unread dots cost: each history row is worth reading once, however often the list changes. */
@OptIn(ExperimentalCoroutinesApi::class)
class UnreadChatsTest {

    private val dispatcher = UnconfinedTestDispatcher()
    private val gateway = SavedGateway("https://hermes.example.ts.net")
    private val json = headersOf(HttpHeaders.ContentType, "application/json")

    @BeforeTest fun setUp() = Dispatchers.setMain(dispatcher)
    @AfterTest fun tearDown() = Dispatchers.resetMain()

    /** A stored chat, read up to [READ]. Its newest row dates its last activity. */
    private class Chat(val id: String) {
        val rows = mutableListOf<String>()
        var activity = READ
        /** Rows the summary counts and the history leaves out. */
        var uncounted = 0
        var title = id
        private var nextId = 1

        fun add(fields: String) {
            activity++
            rows += """{"id":${nextId++},"timestamp":$activity,$fields}"""
        }

        fun tools(count: Int) = repeat(count) { add(""""role":"tool","content":"Only a tool result"""") }
        fun reply() = add(""""role":"assistant","content":"Done."""")
        fun read() {
            rows += """{"id":${nextId++},"timestamp":$READ,"role":"assistant","content":"Read before."}"""
        }

        fun summary() =
            """{"id":"$id","title":"$title","last_active":$activity,"last_read_at":$READ,"message_count":${rows.size + uncounted}}"""
    }

    private data class Read(val chat: String, val offset: Int, val limit: Int)

    private val a = Chat("a")
    private val b = Chat("b")

    /** Each history page asked for, in order. */
    private val reads = mutableListOf<Read>()

    /** A history read waits on this, when set. */
    private var gate: CompletableDeferred<Unit>? = null
    private var fails: (Read) -> Boolean = { false }

    /** What a search finds, as the rows were when it was asked. */
    private var found: String? = null

    /** Answers `session.active_list` from [live] (stored id to status). */
    private class FakeSocket : RpcTransport {
        val live = mutableMapOf<String, String>()
        private val inbound = Channel<String>(Channel.UNLIMITED).apply {
            trySend("""{"jsonrpc":"2.0","method":"event","params":{"type":"gateway.ready","payload":{}}}""")
        }
        override val incoming: Flow<String> = inbound.receiveAsFlow()

        override suspend fun send(text: String) {
            val message = Json.parseToJsonElement(text).jsonObject
            val id = message["id"] ?: return
            val result = if (message["method"]?.jsonPrimitive?.content == "session.active_list") {
                live.entries.joinToString(",", """{"sessions":[""", "]}") { (key, status) -> """{"id":"rt-$key","session_key":"$key","status":"$status"}""" }
            } else {
                "{}"
            }
            inbound.send("""{"jsonrpc":"2.0","id":$id,"result":$result}""")
        }

        override suspend fun close(code: Short, reason: String) {
            inbound.close()
        }
    }

    private val socket = FakeSocket()

    /** The list on screen with the chats [a] and [b], as they are now. */
    private fun TestScope.list(): SessionsViewModel {
        val config = MockEngineConfig()
        config.dispatcher = dispatcher
        config.addHandler { request ->
            val path = request.url.encodedPath
            when {
                path == "/api/sessions" -> respond("""{"sessions":[${a.summary()},${b.summary()}],"total":2}""", HttpStatusCode.OK, json)
                path == "/api/sessions/search" -> respond("""{"results":[$found]}""", HttpStatusCode.OK, json)
                path.endsWith("/messages") -> {
                    val chat = listOf(a, b).first { path == "/api/sessions/${it.id}/messages" }
                    val read = Read(chat.id, request.url.parameters["offset"]?.toInt() ?: 0, request.url.parameters["limit"]!!.toInt())
                    reads += read
                    gate?.await()
                    val page = chat.rows.dropLast(read.offset).takeLast(read.limit)
                    if (fails(read)) respond("{}", HttpStatusCode.ServiceUnavailable, json)
                    else respond("""{"session_id":"${chat.id}","messages":$page}""", HttpStatusCode.OK, json)
                }
                path == "/api/auth/ws-ticket" -> respond("""{"ticket":"T","ttl_seconds":30}""", HttpStatusCode.OK, json)
                else -> respond("""{"display_name":"Me"}""", HttpStatusCode.OK, json)
            }
        }
        val cookies = PersistentCookiesStorage(InMemoryKeyValueStore())
        val client = createHttpClient(MockEngine(config), cookies)
        val auth = AuthApi(client, cookies)
        val api = SessionsApi(client)
        val scope = CoroutineScope(backgroundScope.coroutineContext)
        val connection = GatewayConnection(auth, { _, _ -> socket }, scope)
        connection.start(gateway.gatewayUrl)
        val attention = AttentionTracker(connection, ChatHost(connection, api, scope), ActiveSessions(connection, scope), scope)
        val vm = SessionsViewModel(
            api, auth, connection, LastChatStore(InMemoryKeyValueStore()), ProfilesApi(client),
            attention, SeenStore(InMemoryKeyValueStore()) { READ }, DraftStore(InMemoryKeyValueStore()), ProjectsApi(connection, client),
            ThreadsRepository(ThreadsApi(connection), api, ProfilesApi(client)),
        )
        backgroundScope.launch { vm.statuses.collect {} }
        vm.bind(gateway)
        advanceTimeBy(SETTLED)
        vm.setVisible(true)
        advanceTimeBy(SETTLED)
        return vm
    }

    private fun TestScope.refresh(vm: SessionsViewModel) {
        vm.refresh()
        advanceTimeBy(SETTLED)
    }

    private fun SessionsViewModel.dot(chat: Chat) = statuses.value[chat.id]?.newReply == true

    /** How many rows of [chat] came down, a row read twice counted twice. */
    private fun rowsRead(chat: Chat) = reads.filter { it.chat == chat.id }.sumOf { minOf(it.limit, (chat.rows.size - it.offset).coerceAtLeast(0)) }

    @Test
    fun aLongSilentRunIsReadOnceWhileOtherChatsMoveOn() = runTest(dispatcher) {
        a.tools(300)
        val vm = list()
        // Nothing to show in all that was read, and older rows unknown: the summary's word stands.
        assertEquals(true, vm.dot(a))
        assertEquals(240, rowsRead(a))
        val before = reads.size
        repeat(5) {
            b.title = "Renamed $it"
            refresh(vm)
        }
        assertEquals(before, reads.size)
        assertEquals(true, vm.dot(a))
    }

    @Test
    fun onlyNewRowsAreReadWhenASilentChatGoesOn() = runTest(dispatcher) {
        a.read()
        a.tools(100)
        val vm = list()
        assertEquals(false, vm.dot(a))
        reads.clear()

        a.tools(3)
        refresh(vm)
        // The three and the newest one known, which shows that nothing lies between.
        assertEquals(listOf(Read("a", 0, 4)), reads)
        assertEquals(false, vm.dot(a))

        reads.clear()
        a.reply()
        refresh(vm)
        assertEquals(listOf(Read("a", 0, 2)), reads)
        assertEquals(true, vm.dot(a))
    }

    @Test
    fun aReplyIsNotLookedForAgainUntilTheChatIsRead() = runTest(dispatcher) {
        a.read()
        a.reply()
        val vm = list()
        assertEquals(true, vm.dot(a))
        assertEquals(1, reads.size)
        repeat(4) {
            a.tools(20)
            refresh(vm)
        }
        assertEquals(1, reads.size)
        assertEquals(true, vm.dot(a))
    }

    @Test
    fun takingBackTheReplyTakesTheDotAway() = runTest(dispatcher) {
        a.read()
        a.tools(1)
        a.reply()
        val vm = list()
        assertEquals(true, vm.dot(a))
        a.rows.removeAt(a.rows.lastIndex)
        refresh(vm)
        assertEquals(false, vm.dot(a))
    }

    @Test
    fun aListChangeDoesNotStartARunningReadOver() = runTest(dispatcher) {
        a.read()
        a.reply()
        gate = CompletableDeferred()
        val vm = list()
        repeat(3) {
            b.title = "Renamed $it"
            refresh(vm)
        }
        assertEquals(1, reads.size)
        gate?.complete(Unit)
        advanceTimeBy(SETTLED)
        assertEquals(1, reads.size)
        assertEquals(true, vm.dot(a))
    }

    @Test
    fun aRunningChatIsReadOnceItsTurnEnds() = runTest(dispatcher) {
        a.read()
        val vm = list()
        socket.live["a"] = "working"
        advanceTimeBy(POLLED)
        repeat(4) {
            a.tools(5)
            refresh(vm)
        }
        assertEquals(emptyList(), reads)
        a.reply()
        refresh(vm)
        assertEquals(false, vm.dot(a))
        socket.live.remove("a")
        advanceTimeBy(POLLED)
        assertEquals(1, reads.size)
        assertEquals(true, vm.dot(a))
    }

    @Test
    fun aFailedPageIsTriedAgainWithoutTheOnesBeforeIt() = runTest(dispatcher) {
        a.read()
        a.tools(100)
        fails = { it.chat == "a" && it.offset == 70 }
        val vm = list()
        // Not known, so the summary's word stands.
        assertEquals(true, vm.dot(a))
        fails = { false }
        reads.clear()
        refresh(vm)
        assertEquals(false, vm.dot(a))
        // The newest row, to see that none came since, and the rows not read yet.
        assertEquals(1 + 31, rowsRead(a))
    }

    @Test
    fun aHistoryShorterThanItsSummaryIsNotReadForever() = runTest(dispatcher) {
        a.tools(30)
        a.uncounted = 2
        val vm = list()
        assertEquals(true, vm.dot(a))
        repeat(3) { refresh(vm) }
        val settled = reads.size
        repeat(5) { refresh(vm) }
        assertEquals(settled, reads.size)
        assertEquals(true, vm.dot(a))
        // The missing rows come in after all.
        a.uncounted = 0
        a.tools(2)
        refresh(vm)
        assertEquals(false, vm.dot(a))
    }

    @Test
    fun anOlderCopyOfTheRowInTheSearchResultsAsksForNothing() = runTest(dispatcher) {
        a.read()
        a.tools(1)
        found = a.summary()
        a.tools(1)
        val vm = list()
        val before = reads.size
        vm.query.setTextAndPlaceCursorAtEnd("find")
        Snapshot.sendApplyNotifications()
        advanceTimeBy(SETTLED)
        assertEquals(1, vm.state.value.searchResults?.size)
        assertEquals(before, reads.size)
        assertEquals(false, vm.dot(a))
    }

    @Test
    fun aPictureThatComesAfterItsToolCallWasReadStillShowsADot() = runTest(dispatcher) {
        a.read()
        a.add(""""role":"assistant","content":"","tool_calls":[{"id":"draw","function":{"name":"image_generate","arguments":"{}"}}]""")
        a.tools(1)
        val vm = list()
        assertEquals(false, vm.dot(a))
        a.add(""""role":"tool","tool_call_id":"draw","content":"{\"success\":true,\"image\":\"/tmp/fox.png\"}"""")
        refresh(vm)
        assertEquals(true, vm.dot(a))
    }

    private companion object {
        /** When every chat was last read (epoch seconds). */
        const val READ = 1_000.0

        /** Room for a list read and the history reads after it. */
        const val SETTLED = 1_000L

        /** Past the next look at the live statuses. */
        const val POLLED = 11_000L
    }
}
