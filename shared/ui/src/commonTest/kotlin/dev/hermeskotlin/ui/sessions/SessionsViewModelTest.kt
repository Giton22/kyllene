package dev.hermeskotlin.ui.sessions

import androidx.compose.runtime.snapshots.Snapshot
import dev.hermeskotlin.core.auth.AuthApi
import dev.hermeskotlin.core.projects.ProjectsApi
import dev.hermeskotlin.core.threads.ThreadsApi
import dev.hermeskotlin.core.threads.ThreadsRepository
import dev.hermeskotlin.core.auth.PersistentCookiesStorage
import dev.hermeskotlin.core.chat.AttentionTracker
import dev.hermeskotlin.core.chat.ChatHost
import dev.hermeskotlin.core.chat.DraftStore
import dev.hermeskotlin.core.chat.LastChatStore
import dev.hermeskotlin.core.sessions.ActiveSessions
import dev.hermeskotlin.core.sessions.CaughtUp
import dev.hermeskotlin.core.sessions.LaunchProfile
import dev.hermeskotlin.core.sessions.SeenStore
import dev.hermeskotlin.core.connection.GatewayConnection
import dev.hermeskotlin.core.rpc.RpcTransport
import dev.hermeskotlin.core.gateway.SavedGateway
import dev.hermeskotlin.core.media.MediaApi
import dev.hermeskotlin.core.network.createHttpClient
import dev.hermeskotlin.core.profiles.ProfilesApi
import dev.hermeskotlin.core.cache.InMemoryOfflineDao
import dev.hermeskotlin.core.cache.OfflineCache
import dev.hermeskotlin.core.cache.PlainSealer
import dev.hermeskotlin.core.cache.Sealer
import kotlin.coroutines.EmptyCoroutineContext
import dev.hermeskotlin.core.sessions.ChatListGatewayFilter
import dev.hermeskotlin.core.sessions.ChatListPrefsStore
import dev.hermeskotlin.core.sessions.SessionListFilter
import dev.hermeskotlin.core.sessions.SessionMessage
import dev.hermeskotlin.core.sessions.SessionSummary
import dev.hermeskotlin.core.sessions.SessionsApi
import dev.hermeskotlin.core.storage.InMemoryKeyValueStore
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockEngineConfig
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.http.isSuccess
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
import kotlinx.io.IOException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Instant
import dev.hermeskotlin.ui.resources.*

@OptIn(ExperimentalCoroutinesApi::class)
class SessionsViewModelTest {

    private val dispatcher = UnconfinedTestDispatcher()
    private val gateway = SavedGateway("https://hermes.example.ts.net")
    private val json = headersOf(HttpHeaders.ContentType, "application/json")

    @BeforeTest fun setUp() = Dispatchers.setMain(dispatcher)
    @AfterTest fun tearDown() = Dispatchers.resetMain()

    private fun viewModel(
        deleteStatus: HttpStatusCode = HttpStatusCode.OK,
        listStatus: HttpStatusCode = HttpStatusCode.OK,
        total: Int = 2,
        socket: RpcTransport? = null,
        /** The body of each PATCH to a session, in order. */
        patches: MutableList<String> = mutableListOf(),
        patchStatus: HttpStatusCode = HttpStatusCode.OK,
        cache: OfflineCache? = null,
        /** The list can't be read while this says so, whatever [listStatus] is. */
        listFails: () -> Boolean = { false },
        /** The profiles can't be read while this says so. */
        profilesFail: () -> Boolean = { false },
        /** Whether [socket] connects at once; when not, the test starts it through [onConnection]. */
        connectNow: Boolean = true,
        onConnection: (GatewayConnection) -> Unit = {},
        /** The body of each folder made on the gateway, in order. */
        madeFolders: MutableList<String> = mutableListOf(),
        seen: SeenStore = SeenStore(InMemoryKeyValueStore()) { 0.0 },
        /** The list's rows, as JSON. */
        rows: String = """{"id":"a","title":"Alpha","pinned":true},{"id":"b","title":"Beta"}""",
        /** The list's rows at each read, for a list that changes; [rows] by default. */
        rowsNow: () -> String = { rows },
        history: suspend (Int) -> String = { "" },
        /** The whole `/api/sessions` body for each read (its `archived`, `offset` and `limit`), in place of [rowsNow]. */
        listPage: ((archived: String?, offset: Int, limit: Int) -> String)? = null,
        /** The `archived` filter and `offset` of each `/api/sessions` read, in order. */
        listRequests: MutableList<Pair<String?, Int>> = mutableListOf(),
        /** The `min_messages` parameter of each `/api/sessions` read, in order. */
        listMinMessages: MutableList<String?> = mutableListOf(),
        /** The `limit` of each `/api/sessions` read, in order. */
        listLimits: MutableList<Int> = mutableListOf(),
        /** The `/api/sessions/search` results JSON, when a test exercises search. */
        searchRows: String = "",
        /** Optional hook run before answering DELETE/PATCH requests, for simulating slow batches. */
        beforeMutate: suspend () -> Unit = {},
        /** Optional hook run before answering `/api/sessions` GET requests, for simulating slow refreshes. */
        beforeList: suspend () -> Unit = {},
        accountName: suspend (String) -> String = { "Me" },
        /** The saved filters and order, for the next launch. */
        listPrefs: ChatListPrefsStore? = null,
    ): SessionsViewModel {
        // On the test dispatcher, so no request is still finishing on another thread when a test ends
        // (and resuming onto Dispatchers.Main while the next test sets it).
        val config = MockEngineConfig()
        config.dispatcher = dispatcher
        config.addHandler { request ->
            when {
                request.url.encodedPath == "/api/sessions/a/messages" -> {
                    val messages = history(request.url.parameters["offset"]?.toInt() ?: 0)
                    respond("""{"session_id":"a","messages":[$messages]}""", HttpStatusCode.OK, json)
                }
                request.url.encodedPath == "/api/auth/me" ->
                    respond("""{"display_name":"${accountName(request.url.host)}"}""", HttpStatusCode.OK, json)
                request.url.encodedPath == "/api/sessions" -> {
                    beforeList()
                    val offset = request.url.parameters["offset"]?.toInt() ?: 0
                    val limit = request.url.parameters["limit"]?.toInt() ?: 20
                    listRequests += request.url.parameters["archived"] to offset
                    listMinMessages += request.url.parameters["min_messages"]
                    listLimits += limit
                    respond(
                        listPage?.invoke(request.url.parameters["archived"], offset, limit)
                            ?: """{"sessions":[${rowsNow()}],"total":$total}""",
                        if (listFails()) HttpStatusCode.InternalServerError else listStatus, json,
                    )
                }
                request.url.encodedPath == "/api/sessions/search" -> {
                    respond("""{"results":[$searchRows]}""", HttpStatusCode.OK, json)
                }
                request.url.encodedPath == "/api/auth/ws-ticket" -> respond("""{"ticket":"T","ttl_seconds":30}""", HttpStatusCode.OK, json)
                request.url.encodedPath.startsWith("/api/profiles") ->
                    if (profilesFail()) respond("", HttpStatusCode.ServiceUnavailable)
                    else respond("""{"profiles":[{"name":"default","is_default":true}],"current":"default"}""", HttpStatusCode.OK, json)
                // A gateway without snapshots, so writes go without an identity (SessionsApiTest covers that).
                request.url.encodedPath.endsWith("/mutation-snapshot") -> respond("""{"detail":"Not Found"}""", HttpStatusCode.NotFound, json)
                request.url.encodedPath == "/api/files" -> {
                    respond(
                        """{"path":"/home/me","entries":[{"name":"notes.txt","is_directory":false},{"name":"projects","is_directory":true}]}""",
                        HttpStatusCode.OK, json,
                    )
                }
                request.url.encodedPath == "/api/files/mkdir" -> {
                    madeFolders += request.body.toByteArray().decodeToString()
                    respond("""{"ok":true}""", HttpStatusCode.OK, json)
                }
                request.method == HttpMethod.Delete -> {
                    beforeMutate()
                    respond("""{"detail":"Store is busy"}""", deleteStatus, json)
                }
                request.method == HttpMethod.Patch -> {
                    beforeMutate()
                    patches += request.body.toByteArray().decodeToString()
                    respond(if (patchStatus.isSuccess()) "{}" else """{"detail":"Store is busy"}""", patchStatus, json)
                }
                else -> respond("""{"display_name":"Me"}""", HttpStatusCode.OK, json)
            }
        }
        val cookies = PersistentCookiesStorage(InMemoryKeyValueStore())
        val client = createHttpClient(MockEngine(config), cookies)
        val auth = AuthApi(client, cookies)
        val connection = GatewayConnection(auth, { _, _ -> socket ?: error("not connecting in tests") }, CoroutineScope(dispatcher))
        if (socket != null && connectNow) connection.start(gateway.gatewayUrl)
        onConnection(connection)
        val scope = CoroutineScope(dispatcher)
        val attention = AttentionTracker(connection, ChatHost(connection, SessionsApi(client), scope), ActiveSessions(connection, scope), scope)
        return SessionsViewModel(
            SessionsApi(client), auth, connection, LastChatStore(InMemoryKeyValueStore()), ProfilesApi(client),
            attention, seen, DraftStore(InMemoryKeyValueStore()), ProjectsApi(connection, client),
            ThreadsRepository(ThreadsApi(connection), SessionsApi(client), ProfilesApi(client)),
            cache,
            MediaApi(client),
            listPrefs = listPrefs,
            launchProfile = LaunchProfile(ProfilesApi(client)),
        )
    }

    /** Pushes a change every 2 s for a minute, as a gateway with a working agent does. */
    private suspend fun TestScope.aMinuteOfChanges(socket: LiveGateway, payload: String = "{}") = repeat(30) {
        socket.pushEvent("sessions.changed", payload)
        advanceTimeBy(2_000)
    }

    @Test
    fun aRunOfChangesReadsTheListAtASteadyPaceAndTheLastOneIsRead() = runTest(dispatcher) {
        val socket = LiveGateway(emptyMap())
        val reads = mutableListOf<Int>()
        var title = "Old"
        val vm = viewModel(socket = socket, listLimits = reads, rowsNow = { """{"id":"a","title":"$title"}""" })
        vm.bind(gateway)
        vm.awaitLoaded()
        vm.setVisible(true)
        advanceTimeBy(20_000)

        reads.clear()
        // The first change of a run shows at once.
        title = "First"
        socket.pushEvent("sessions.changed")
        advanceTimeBy(500)
        assertEquals("First", vm.state.value.sessions.single().title)
        aMinuteOfChanges(socket)
        assertTrue(reads.size in 10..13, "open: ${reads.size} reads in a minute")
        title = "Last"
        socket.pushEvent("sessions.changed")
        advanceTimeBy(5_500)
        assertEquals("Last", vm.state.value.sessions.single().title)

        vm.setVisible(false)
        advanceTimeBy(20_000)
        reads.clear()
        aMinuteOfChanges(socket)
        assertTrue(reads.size in 5..7, "closed: ${reads.size} reads in a minute")
    }

    @Test
    fun aChangeWhileTheListIsBeingReadWaitsForItInsteadOfStartingItOver() = runTest(dispatcher) {
        val socket = LiveGateway(emptyMap())
        val reads = mutableListOf<Int>()
        var slow = false
        var asked = 0
        // A link on which a page takes longer than the next change.
        val vm = viewModel(
            socket = socket, listLimits = reads, beforeList = { if (slow) { asked++; delay(7_000) } },
            rowsNow = { """{"id":"a","title":"Read ${reads.size}"}""" },
        )
        vm.bind(gateway)
        vm.awaitLoaded()
        vm.setVisible(true)
        advanceTimeBy(20_000)

        reads.clear()
        slow = true
        aMinuteOfChanges(socket)
        assertTrue(reads.size >= 4, "only ${reads.size} of $asked reads came through")
        assertTrue(asked - reads.size <= 1, "$asked asked, ${reads.size} finished")
    }

    @Test
    fun aChangeDuringTheUsersOwnRefreshDoesNotStartItOver() = runTest(dispatcher) {
        val socket = LiveGateway(emptyMap())
        var slow = false
        var title = "Old"
        val vm = viewModel(socket = socket, beforeList = { if (slow) delay(7_000) }, rowsNow = { """{"id":"a","title":"$title"}""" })
        vm.bind(gateway)
        vm.awaitLoaded()
        vm.setVisible(true)
        advanceTimeBy(20_000)

        slow = true
        title = "New"
        vm.refresh()
        advanceTimeBy(1_000)
        socket.pushEvent("sessions.changed")
        // The refresh was asked 7.5 s ago; started over at the change, it would still be out.
        advanceTimeBy(6_500)
        assertEquals("New", vm.state.value.sessions.single().title)
    }

    @Test
    fun outOfSightTheListWaitsForTheUserToComeBack() = runTest(dispatcher) {
        val socket = LiveGateway(emptyMap())
        val reads = mutableListOf<Int>()
        lateinit var connection: GatewayConnection
        val vm = viewModel(socket = socket, listLimits = reads, onConnection = { connection = it })
        vm.bind(gateway)
        vm.awaitLoaded()
        advanceTimeBy(20_000)

        connection.setIdle(true)
        reads.clear()
        aMinuteOfChanges(socket)
        assertEquals(0, reads.size)
        connection.setIdle(false)
        advanceTimeBy(1_000)
        assertEquals(1, reads.size)
    }

    @Test
    fun aChangeInAnotherProfileDoesNotReadThisOnesList() = runTest(dispatcher) {
        val socket = LiveGateway(emptyMap())
        val reads = mutableListOf<Int>()
        val vm = viewModel(socket = socket, listLimits = reads)
        // The launch profile, which the gateway calls "default".
        vm.bind(gateway)
        vm.awaitLoaded()
        advanceTimeBy(20_000)
        reads.clear()
        aMinuteOfChanges(socket, """{"profiles":["work"]}""")
        assertEquals(0, reads.size)
        socket.pushEvent("sessions.changed", """{"profiles":["default","work"]}""")
        advanceTimeBy(500)
        assertEquals(1, reads.size)

        vm.bind(gateway, profile = "work")
        vm.awaitLoaded()
        advanceTimeBy(20_000)
        reads.clear()
        socket.pushEvent("sessions.changed", """{"profiles":["default"]}""")
        advanceTimeBy(15_000)
        assertEquals(0, reads.size)
        socket.pushEvent("sessions.changed", """{"profiles":["work"]}""")
        advanceTimeBy(500)
        assertEquals(1, reads.size)
    }

    @Test
    fun aChangeWhoseReadWasLostIsReadOnceTheListAnswers() = runTest(dispatcher) {
        val socket = LiveGateway(emptyMap())
        var lost = false
        var title = "Old"
        val vm = viewModel(
            socket = socket, rowsNow = { """{"id":"a","title":"$title"}""" },
            beforeList = { if (lost) throw IOException("no route") },
        )
        vm.bind(gateway)
        vm.awaitLoaded()
        advanceTimeBy(20_000)

        lost = true
        title = "New"
        socket.pushEvent("sessions.changed")
        advanceTimeBy(1_000)
        assertEquals("Old", vm.state.value.sessions.single().title)
        lost = false
        advanceTimeBy(11_000)
        assertEquals("New", vm.state.value.sessions.single().title)
    }

    /** A list that shows [title] unless a read of it is [lost] on the way, and the link it hears changes on. */
    private inner class FlakyList(var title: String = "Old", var lost: Boolean = false, var takesMs: Long = 0, var savingTakesMs: Long = 0) {
        lateinit var socket: LiveGateway
        lateinit var connection: GatewayConnection
        val vm = viewModel(
            // A new socket for each connection, so a dropped link comes back.
            socket = object : RpcTransport {
                override val incoming get() = LiveGateway(emptyMap()).also { socket = it }.incoming
                override suspend fun send(text: String) = socket.send(text)
                override suspend fun close(code: Short, reason: String) = socket.close(code, reason)
            },
            rowsNow = { """{"id":"a","title":"$title"}""" }, onConnection = { connection = it },
            beforeList = {
                delay(takesMs)
                if (lost) throw IOException("no route")
            },
            cache = OfflineCache(InMemoryOfflineDao(), object : Sealer by PlainSealer {
                override suspend fun seal(plain: String): ByteArray {
                    delay(savingTakesMs)
                    return PlainSealer.seal(plain)
                }
            }, EmptyCoroutineContext) { 7_000L },
        )
        val shown get() = vm.state.value.sessions.single().title

        fun change(to: String) {
            title = to
            socket.pushEvent("sessions.changed")
        }
    }

    private suspend fun TestScope.flakyList(open: Boolean) = FlakyList().apply {
        vm.bind(gateway)
        vm.awaitLoaded()
        vm.setVisible(open)
        advanceTimeBy(20_000)
    }

    @Test
    fun aChangeIsStillReadWhenTheReadOnOpeningTheListIsLost() = runTest(dispatcher) {
        val list = flakyList(open = true)
        list.change("First")
        advanceTimeBy(2_000)
        assertEquals("First", list.shown)
        // Within the pace, so it still waits when the list is opened over it.
        list.change("Last")
        advanceTimeBy(100)
        list.lost = true
        list.vm.refreshQuietly()
        advanceTimeBy(200)
        list.lost = false
        advanceTimeBy(11_000)
        assertEquals("Last", list.shown)
    }

    @Test
    fun aChangeFromOutOfSightIsStillReadWhenTheReadOnReturningIsLost() = runTest(dispatcher) {
        val list = flakyList(open = false)
        list.change("First")
        advanceTimeBy(3_000)
        list.connection.setIdle(true)
        list.change("Last")
        advanceTimeBy(2_000)
        list.lost = true
        list.connection.setIdle(false)
        list.vm.setVisible(true)
        list.vm.refreshQuietly()
        advanceTimeBy(1_000)
        list.lost = false
        advanceTimeBy(11_000)
        assertEquals("Last", list.shown)
    }

    @Test
    fun theListOpenedDuringAReadThatIsLostIsReadAgain() = runTest(dispatcher) {
        val list = flakyList(open = false)
        list.takesMs = 1_000
        list.title = "Last"
        list.lost = true
        list.vm.refreshQuietly()
        advanceTimeBy(500)
        // Opened while that read is out: it does for both, unless it fails.
        list.vm.setVisible(true)
        list.vm.refreshQuietly()
        advanceTimeBy(1_000)
        assertEquals("Old", list.shown)
        list.lost = false
        advanceTimeBy(12_000)
        assertEquals("Last", list.shown)
    }

    @Test
    fun aChangeIsStillReadWhenItsReadIsCutShortByOneThatIsLost() = runTest(dispatcher) {
        val list = flakyList(open = true)
        list.takesMs = 3_000
        list.change("Last")
        advanceTimeBy(1_000)
        // The user pulls to refresh while the change is being read.
        list.lost = true
        list.vm.refresh()
        advanceTimeBy(3_500)
        assertEquals("Old", list.shown)
        list.lost = false
        advanceTimeBy(15_000)
        assertEquals("Last", list.shown)
    }

    @Test
    fun aChangeIsStillReadWhenItsRowsAreCutShortOnTheWayToTheListByAReadThatIsLost() = runTest(dispatcher) {
        val list = flakyList(open = true)
        list.savingTakesMs = 3_000
        list.change("Last")
        advanceTimeBy(1_000)
        // Read, but still being kept on the device: the list doesn't show it yet.
        assertEquals("Old", list.shown)
        list.lost = true
        list.vm.refresh()
        advanceTimeBy(500)
        list.lost = false
        advanceTimeBy(15_000)
        assertEquals("Last", list.shown)
    }

    @Test
    fun whatHappenedWhileTheLinkWasDownIsStillReadWhenTheReadOnReconnectIsLost() = runTest(dispatcher) {
        val list = flakyList(open = true)
        list.title = "Last"
        list.lost = true
        list.socket.close(1000, "")
        // The link is back after a second.
        advanceTimeBy(1_500)
        assertEquals("Old", list.shown)
        list.lost = false
        advanceTimeBy(11_000)
        assertEquals("Last", list.shown)
    }

    @Test
    fun theFirstChangeInAProfileJustTakenUpDoesNotWaitOutTheLastOnesPace() = runTest(dispatcher) {
        val list = flakyList(open = true)
        list.change("First")
        advanceTimeBy(1_000)
        list.vm.bind(gateway, profile = "work")
        list.vm.awaitLoaded()
        advanceTimeBy(1_000)
        list.change("Last")
        advanceTimeBy(500)
        assertEquals("Last", list.shown)
    }

    @Test
    fun theOpenChatReadToItsEndCountsItsRowsActivityAsSeen() = runTest(dispatcher) {
        // The reply was stamped 1300 on this phone; the gateway's last activity (a title, a tool) came after it.
        val seen = SeenStore(InMemoryKeyValueStore()) { 1000.0 }
        val vm = viewModel(seen = seen, rows = """{"id":"a","title":"Alpha","last_active":1305.0},{"id":"b","title":"Beta","last_active":1400.0}""")
        vm.bind(gateway)
        seen.markLooked(gateway.gatewayUrl, "a", 1300.0)
        assertTrue(assertNotNull(vm.seen.value).isUnread(vm.state.value.sessions.first { it.id == "a" }))

        seen.setCaughtUp(CaughtUp(gateway.gatewayUrl, null, "a"))

        assertEquals(1305.0, seen.lastLook(gateway.gatewayUrl, "a"))
        assertFalse(assertNotNull(vm.seen.value).isUnread(vm.state.value.sessions.first { it.id == "a" }))
        // Only the chat that's caught up, and only on its own gateway and profile.
        assertEquals(1000.0, seen.lastLook(gateway.gatewayUrl, "b"))
        seen.setCaughtUp(CaughtUp(gateway.gatewayUrl, "other", "b"))
        assertEquals(1000.0, seen.lastLook(gateway.gatewayUrl, "b"))
    }

    @Test
    fun aListThatCantBeReadShowsTheSavedOneAndSaysSo() = runTest(dispatcher) {
        val cache = OfflineCache(InMemoryOfflineDao(), PlainSealer, EmptyCoroutineContext) { 7_000L }
        cache.saveList(gateway.gatewayUrl, null, SessionListFilter.Recent, listOf(SessionSummary("old", title = "Saved chat")))
        val vm = viewModel(listStatus = HttpStatusCode.InternalServerError, cache = cache)

        vm.bind(gateway)

        val state = vm.state.value
        assertEquals(listOf("Saved chat"), state.sessions.map { it.displayTitle })
        assertEquals(7_000L, state.savedCopyAt)
        assertEquals(null, state.error)
        assertFalse(state.loading)
        assertFalse(state.canLoadMore)
    }

    @Test
    fun tryingAgainOnceTheGatewayAnswersDropsTheSavedCopyNotice() = runTest(dispatcher) {
        val cache = OfflineCache(InMemoryOfflineDao(), PlainSealer, EmptyCoroutineContext) { 7_000L }
        cache.saveList(gateway.gatewayUrl, null, SessionListFilter.Recent, listOf(SessionSummary("old")))
        var offline = true
        val vm = viewModel(cache = cache, listFails = { offline })
        vm.bind(gateway)
        assertEquals(7_000L, vm.state.value.savedCopyAt)

        offline = false
        vm.refresh()

        assertEquals(null, vm.state.value.savedCopyAt)
        assertEquals(listOf("a", "b"), vm.state.value.sessions.map { it.id })
    }

    @Test
    fun aRowChangedOnTheSavedCopyKeepsItsNotice() = runTest(dispatcher) {
        val cache = OfflineCache(InMemoryOfflineDao(), PlainSealer, EmptyCoroutineContext) { 7_000L }
        cache.saveList(gateway.gatewayUrl, null, SessionListFilter.Recent, listOf(SessionSummary("old", title = "Old")))
        val vm = viewModel(listStatus = HttpStatusCode.InternalServerError, cache = cache)
        vm.bind(gateway)

        vm.rename(vm.state.value.sessions.single(), "New")
        vm.refresh()

        assertEquals("New", vm.state.value.sessions.single().title)
        assertEquals(7_000L, vm.state.value.savedCopyAt)
    }

    @Test
    fun aListReadIsSavedAndReplacesTheSavedCopy() = runTest(dispatcher) {
        val cache = OfflineCache(InMemoryOfflineDao(), PlainSealer, EmptyCoroutineContext) { 7_000L }
        cache.saveList(gateway.gatewayUrl, null, SessionListFilter.Recent, listOf(SessionSummary("old")))
        val vm = viewModel(cache = cache)

        vm.bind(gateway)

        assertEquals(listOf("a", "b"), vm.state.value.sessions.map { it.id })
        assertEquals(null, vm.state.value.savedCopyAt)
        assertEquals(listOf("a", "b"), cache.savedList(gateway.gatewayUrl, null, SessionListFilter.Recent)?.sessions?.map { it.id })
    }

    @Test
    fun deletingAChatDropsItsSavedCopy() = runTest(dispatcher) {
        val cache = OfflineCache(InMemoryOfflineDao(), PlainSealer, EmptyCoroutineContext) { 7_000L }
        val vm = viewModel(cache = cache)
        vm.bind(gateway)
        cache.saveTranscript(gateway.gatewayUrl, null, "b", listOf(SessionMessage(id = 1, role = "user")), "b")

        vm.delete(vm.state.value.sessions.first { it.id == "b" })

        assertEquals(null, cache.savedTranscript(gateway.gatewayUrl, null, "b"))
        assertEquals(listOf("a"), cache.savedList(gateway.gatewayUrl, null, SessionListFilter.Recent)?.sessions?.map { it.id })
    }

    /** A gateway socket that says it's ready and lists [live] as live sessions (`stored id to status`). */
    private class LiveGateway(
        live: Map<String, String>,
        projects: Map<String, String> = emptyMap(),
        sessionAuthority: Boolean = false,
        private val gate: (suspend (String) -> Unit)? = null,
    ) : RpcTransport {
        /** The live sessions it lists, as `stored id to status`; a test changes them as a turn ends. */
        val live = live.toMutableMap()

        /**
         * What each `projects.*` method answers; a value starting `error:` turns the call down with that message.
         */
        val projects = projects.toMutableMap()

        /** The method of every call sent, in order. */
        val methods = mutableListOf<String>()

        private val inbound = Channel<String>(Channel.UNLIMITED).apply {
            val payload = if (sessionAuthority) """{"session_authority":true}""" else "{}"
            trySend("""{"jsonrpc":"2.0","method":"event","params":{"type":"gateway.ready","payload":$payload}}""")
        }

        /** How many times `session.active_list` was asked. */
        var asked = 0

        override val incoming: Flow<String> = inbound.receiveAsFlow()

        override suspend fun send(text: String) {
            val message = Json.parseToJsonElement(text).jsonObject
            val id = message["id"] ?: return
            val method = message["method"]?.jsonPrimitive?.content
            method?.let { methods += it }
            if (method != null) gate?.invoke(method)
            // A refusal that carries the gateway's machine-readable reason, as `session.workspace.move` or
            // `session.mutate` does.
            projects[method]?.takeIf { it.startsWith("reason:") }?.let { refusal ->
                val reason = refusal.removePrefix("reason:")
                inbound.send("""{"jsonrpc":"2.0","id":$id,"error":{"code":4001,"message":"$reason","data":{"reason":"$reason"}}}""")
                return
            }
            projects[method]?.takeIf { it.startsWith("busy:") }?.let { refusal ->
                inbound.send("""{"jsonrpc":"2.0","id":$id,"error":{"code":4009,"message":"${refusal.removePrefix("busy:")}","data":{"reason":"session_busy"}}}""")
                return
            }
            projects[method]?.takeIf { it.startsWith("error:") }?.let { reason ->
                inbound.send("""{"jsonrpc":"2.0","id":$id,"error":{"code":5063,"message":"${reason.removePrefix("error:")}"}}""")
                return
            }
            val result = if (method == "session.active_list") {
                asked++
                live.entries.joinToString(",", """{"sessions":[""", "]}") { (key, status) -> """{"id":"rt-$key","session_key":"$key","status":"$status"}""" }
            } else {
                // One line each: the socket's messages are newline-delimited.
                projects[method]?.replace("\n", "") ?: "{}"
            }
            inbound.send("""{"jsonrpc":"2.0","id":$id,"result":$result}""")
        }

        override suspend fun close(code: Short, reason: String) {
            inbound.close()
        }

        fun pushEvent(type: String, payload: String = "{}") {
            inbound.trySend("""{"jsonrpc":"2.0","method":"event","params":{"type":"$type","payload":$payload}}""")
        }
    }

    /** Loading finishes through the HTTP client's own coroutines, so wait on state rather than the test scheduler. */
    private suspend fun SessionsViewModel.awaitLoaded() = state.first { !it.loading }

    @Test
    fun bindLoadsFirstPage() = runTest(dispatcher) {
        val vm = viewModel()
        vm.bind(gateway)
        val state = vm.awaitLoaded()
        assertEquals(listOf("a", "b"), state.sessions.map { it.id })
        assertEquals(false, state.canLoadMore)
    }

    @Test
    fun profilesThatCouldntBeReadAreAskedForAgainOnceTheGatewayConnects() = runTest(dispatcher) {
        var offline = true
        var connection: GatewayConnection? = null
        val vm = viewModel(socket = LiveGateway(emptyMap()), profilesFail = { offline }, connectNow = false, onConnection = { connection = it })
        vm.bind(gateway)
        vm.awaitLoaded()
        assertEquals(null, vm.roster.value)

        // Herald opened out of reach; the gateway comes back.
        offline = false
        connection!!.start(gateway.gatewayUrl)

        assertEquals("default", vm.roster.first { it != null }?.launch)
    }

    @Test
    fun eachReadOfTheListIsSaidAsItIsAskedAndWhenItComesBack() = runTest(dispatcher) {
        val vm = viewModel()
        val reads = mutableListOf<ListRead>()
        backgroundScope.launch { vm.listReads.collect { reads += it } }
        vm.bind(gateway, profile = "work")
        vm.awaitLoaded()
        assertEquals(ListBinding(gateway, "work"), vm.binding.value)
        assertEquals(
            setOf(ListRead.Asked(gateway.gatewayUrl, "work", SessionListFilter.Recent), ListRead.Done(SessionListFilter.Recent)),
            reads.toSet(),
        )
    }

    @Test
    fun aReadThatFailsIsOnlyAsked() = runTest(dispatcher) {
        val vm = viewModel(listStatus = HttpStatusCode.InternalServerError)
        val reads = mutableListOf<ListRead>()
        backgroundScope.launch { vm.listReads.collect { reads += it } }
        vm.bind(gateway)
        vm.awaitLoaded()
        assertEquals(listOf<ListRead>(ListRead.Asked(gateway.gatewayUrl, null, SessionListFilter.Recent)), reads)
    }

    @Test
    fun aTurnThisPhoneNeverOpenedShowsRunningButOnlyForListedChats() = runTest(dispatcher) {
        // "b" runs on another client; "elsewhere" is live in another profile and isn't in this list.
        val vm = viewModel(socket = LiveGateway(mapOf("b" to "working", "a" to "idle", "elsewhere" to "waiting")))
        vm.bind(gateway)
        vm.awaitLoaded()
        vm.setVisible(true)
        val collector = backgroundScope.launch { vm.statuses.collect {} }
        val statuses = vm.statuses.first { it.isNotEmpty() }
        assertEquals(mapOf("b" to RowStatus(running = true)), statuses)
        collector.cancel()
    }

    /**
     * Chat "a" was read to its end at 1300, then a prompt runs in it. Each of [rows] is the list's row for it as
     * the turn goes on: the user's prompt, the first tool call, its result. Running and nothing else all through
     * the turn; once it ends, the reply the user hasn't seen is a New reply. The row stays `is_active` throughout,
     * as a loaded session does (#485).
     */
    private fun aTurnRuns(rows: List<String>, look: suspend (SeenStore) -> Unit) = runTest(dispatcher) {
        val seen = SeenStore(InMemoryKeyValueStore()) { 1000.0 }
        val socket = LiveGateway(mapOf("a" to "working"))
        var row = rows.first()
        val vm = viewModel(socket = socket, seen = seen, total = 1, rowsNow = { row })
        vm.bind(gateway)
        vm.awaitLoaded()
        look(seen)
        vm.setVisible(true)
        backgroundScope.launch { vm.statuses.collect {} }
        for (next in rows) {
            row = next
            vm.refresh()
            val lastActive = Regex(""""last_active":([0-9.]+)""").find(next)!!.groupValues[1].toDouble()
            vm.state.first { it.sessions.singleOrNull()?.lastActive == lastActive }
            val status = vm.statuses.first { it["a"]?.running == true }.getValue("a")
            assertTrue(AttentionFilter.Running.keeps(status), next)
            assertFalse(AttentionFilter.NeedsAttention.keeps(status), "$next: $status")
            assertEquals(listOf(Res.string.sessions_status_running), rowStatusWords(status, draft = false), next)
        }

        // The turn ends: the list's row is still loaded, and the reply waits to be read.
        socket.live["a"] = "idle"
        advanceTimeBy(11_000)
        // A chat with nothing to say drops out of the map, so wait for "not running" and fail if it went.
        val status = assertNotNull(vm.statuses.first { it["a"]?.running != true }["a"], "no longer a New reply")
        assertTrue(AttentionFilter.NeedsAttention.keeps(status), "$status")
        assertEquals(listOf(Res.string.sessions_status_new_reply), rowStatusWords(status, draft = false))
    }

    @Test
    fun aRunningTurnIsNotANewReplyOnAGatewayThatTracksReads() {
        // As a v0.23.3 Webapp listener (session authority) reports it: any activity after `last_read_at` is unread.
        fun row(lastActive: Double, unread: Boolean) =
            """{"id":"a","title":"Alpha","source":"local","last_active":$lastActive,"is_active":true,"unread":$unread,"last_read_at":1300.5}"""
        aTurnRuns(listOf(row(1300.0, unread = false), row(1305.0, unread = true), row(1306.0, unread = true), row(1314.0, unread = true))) { seen ->
            seen.markLooked(gateway.gatewayUrl, "a", 1300.0)
        }
    }

    @Test
    fun aRunningTurnIsNotANewReplyWithoutAReadWatermark() {
        // No `unread` or `last_read_at`: the phone's own look decides, for a chat from a local source.
        fun row(lastActive: Double) = """{"id":"a","title":"Alpha","source":"local","last_active":$lastActive,"is_active":true}"""
        aTurnRuns(listOf(row(1300.0), row(1305.0), row(1306.0), row(1314.0))) { seen ->
            seen.markLooked(gateway.gatewayUrl, "a", 1300.0)
        }
    }

    @Test
    fun aRunningTurnLeftForAnotherChatIsNotANewReplyUntilItEnds() {
        // A chat the Webapp made (`gui`), left while its first turn ran.
        fun row(lastActive: Double) =
            """{"id":"a","title":"Alpha","source":"gui","last_active":$lastActive,"is_active":true,"unread":false,"last_read_at":null}"""
        aTurnRuns(listOf(row(1300.0), row(1305.0), row(1306.0))) { seen ->
            seen.markLooked(gateway.gatewayUrl, "a", 1300.0, running = true)
        }
    }

    @Test
    fun theGatewayIsAskedForLiveStatusesOnlyWhileTheListShows() = runTest(dispatcher) {
        // The sidebar stays composed, so its statuses are collected while it's closed too.
        val socket = LiveGateway(mapOf("b" to "working"))
        val vm = viewModel(socket = socket)
        vm.bind(gateway)
        vm.awaitLoaded()
        val collector = backgroundScope.launch { vm.statuses.collect {} }
        advanceTimeBy(30_000)
        assertEquals(0, socket.asked)

        vm.setVisible(true)
        assertEquals(mapOf("b" to RowStatus(running = true)), vm.statuses.first { it.isNotEmpty() })
        assertTrue(socket.asked > 0)

        // Closed again: the asking stops, and the last statuses stand.
        vm.setVisible(false)
        advanceTimeBy(6_000)
        val stopped = socket.asked
        advanceTimeBy(60_000)
        assertEquals(stopped, socket.asked)
        assertEquals(mapOf("b" to RowStatus(running = true)), vm.statuses.value)
        collector.cancel()
    }

    @Test
    fun aProjectNarrowsTheListToItsChats() = runTest(dispatcher) {
        val socket = LiveGateway(
            live = emptyMap(),
            projects = mapOf(
                "projects.tree" to """{"projects":[
                    {"id":"__no_project__","label":"Home","isNoProject":true,"sessionCount":1},
                    {"id":"p1","label":"herald","path":"/srv/herald","sessionCount":1}]}""",
                "projects.project_sessions" to """{"project":{"id":"p1","repos":[{"groups":[{"sessions":[{"id":"z","title":"Older work","last_active":200},{"id":"a","title":"Alpha","last_active":100}]}]}]}}""",
            ),
        )
        val vm = viewModel(socket = socket)
        vm.bind(gateway)
        vm.awaitLoaded()
        val projects = vm.state.first { it.projects.isNotEmpty() }.projects
        assertEquals(listOf("p1", "__no_project__"), projects.map { it.id })

        vm.selectProject(projects.first())
        val narrowed = vm.state.first { it.projectSessions != null }
        assertEquals(listOf("z", "a"), narrowed.listed.map { it.id })
        // The project's rows don't carry `pinned`; the main list says "a" is pinned.
        assertTrue(narrowed.listed.first { it.id == "a" }.pinned)
        // The full list stays loaded for when the filter goes.
        assertEquals(listOf("a", "b"), narrowed.sessions.map { it.id })

        vm.selectProject(null)
        assertEquals(listOf("a", "b"), vm.state.value.listed.map { it.id })
    }

    @Test
    fun aNewFolderIsMadeInTheFolderBeingBrowsed() = runTest(dispatcher) {
        val made = mutableListOf<String>()
        val vm = viewModel(madeFolders = made)
        vm.bind(gateway)
        vm.awaitLoaded()

        assertEquals(null, vm.makeProjectFolder("~/projects/", "site"))
        assertEquals(listOf("""{"path":"~/projects/site"}"""), made)
    }

    @Test
    fun projectFoldersListsDirectoriesOverFilesApi() = runTest(dispatcher) {
        val socket = LiveGateway(live = emptyMap())
        val vm = viewModel(socket = socket)
        vm.bind(gateway)
        vm.awaitLoaded()

        assertEquals(dev.hermeskotlin.core.projects.FolderListing(listOf("projects")), vm.projectFolders("~/", ""))
    }

    @Test
    fun aChangeWhileTheListIsClosedShowsOnceItOpens() = runTest(dispatcher) {
        val socket = LiveGateway(live = emptyMap(), projects = mapOf("projects.tree" to tree(chats = 1)))
        val vm = viewModel(socket = socket)
        vm.bind(gateway)
        vm.awaitLoaded()
        vm.state.first { it.projects.isNotEmpty() }

        // A chat starts in the project while the sidebar is closed, moments after the last ask.
        socket.projects["projects.tree"] = tree(chats = 2)
        vm.refreshQuietly()
        vm.awaitLoaded()
        vm.setVisible(true)
        advanceTimeBy(1_000)
        assertEquals(2, vm.state.value.projects.first().sessionCount)
    }

    @Test
    fun aProjectRefreshWhileAnotherIsLoadingReadsAgain() = runTest(dispatcher) {
        val held = CompletableDeferred<Unit>()
        var reads = 0
        val socket = LiveGateway(
            live = emptyMap(),
            projects = mapOf("projects.tree" to tree(chats = 1)),
            gate = { method -> if (method == "projects.tree" && ++reads == 2) held.await() },
        )
        val vm = viewModel(socket = socket)
        vm.bind(gateway)
        vm.awaitLoaded()
        vm.state.first { it.projects.isNotEmpty() }
        vm.refresh()
        testScheduler.runCurrent()
        vm.refresh()
        held.complete(Unit)
        testScheduler.runCurrent()
        assertEquals(3, reads)
    }

    @Test
    fun aChangeInsideTheWaitIsAskedForOnceItEnds() = runTest(dispatcher) {
        val socket = LiveGateway(live = emptyMap(), projects = mapOf("projects.tree" to tree(chats = 1)))
        val vm = viewModel(socket = socket)
        vm.bind(gateway)
        vm.awaitLoaded()
        vm.setVisible(true)
        vm.state.first { it.projects.isNotEmpty() }

        socket.projects["projects.tree"] = tree(chats = 2)
        vm.refreshQuietly()
        vm.awaitLoaded()
        advanceTimeBy(30_001)
        assertEquals(2, vm.state.value.projects.first().sessionCount)
    }

    private fun tree(chats: Int) = """{"projects":[
        {"id":"p1","label":"herald","path":"/srv/herald","sessionCount":$chats},
        {"id":"__no_project__","label":"Home","isNoProject":true,"sessionCount":1}]}"""

    @Test
    fun undoInsideAProjectPutsTheRowBackInTheProject() = runTest(dispatcher) {
        val patches = mutableListOf<String>()
        val socket = LiveGateway(
            live = emptyMap(),
            projects = mapOf(
                "projects.tree" to """{"projects":[{"id":"p1","label":"herald","path":"/srv/herald","sessionIds":["z"]}]}""",
                "projects.project_sessions" to """{"project":{"id":"p1","repos":[{"groups":[{"sessions":[{"id":"z","title":"Older work"}]}]}]}}""",
            ),
        )
        val vm = viewModel(socket = socket, patches = patches)
        vm.bind(gateway)
        vm.awaitLoaded()
        vm.selectProject(vm.state.first { it.projects.isNotEmpty() }.projects.first())
        val older = vm.state.first { it.projectSessions != null }.listed.single()

        // "z" is only in the project's list, not in the loaded main list: Undo is still offered.
        vm.toggleArchived(older)
        assertTrue(vm.state.first { it.undo != null }.listed.isEmpty())
        vm.undoArchive(vm.state.value.undo!!)
        assertEquals(listOf("z"), vm.state.first { patches.size == 2 }.listed.map { it.id })
    }

    @Test
    fun aGatewayWithProjectsOffersANewOneBeforeThereAreAny() = runTest(dispatcher) {
        val socket = LiveGateway(
            live = emptyMap(),
            projects = mapOf("projects.tree" to """{"projects":[{"id":"__no_project__","label":"Home","isNoProject":true,"sessionCount":2}]}"""),
        )
        val vm = viewModel(socket = socket)
        vm.bind(gateway)
        vm.awaitLoaded()
        assertTrue(vm.state.first { it.canMakeProjects }.projects.isEmpty())

        // Made: the tree is asked again, and the new, still empty project shows, picked.
        socket.projects["projects.create"] = """{"project":{"id":"p_new","name":"Fresh"}}"""
        socket.projects["projects.tree"] = """{"projects":[{"id":"p_new","label":"Fresh","path":"/srv/fresh","isAuto":false,"sessionIds":[]},
            {"id":"__no_project__","label":"Home","isNoProject":true,"sessionCount":2}]}"""
        var done: Said? = Said.Verbatim("not yet")
        vm.createProject("Fresh", "/srv/fresh") { done = it }
        val made = vm.state.first { it.projects.isNotEmpty() }
        assertEquals(listOf("p_new", "__no_project__"), made.projects.map { it.id })
        assertEquals("p_new", vm.state.first { it.project != null }.project?.id)
        assertEquals(null, done)
        assertTrue("projects.create" in socket.methods)
    }

    @Test
    fun savingTheOpenFolderAsAProjectKeepsItOpen() = runTest(dispatcher) {
        val socket = LiveGateway(
            live = emptyMap(),
            projects = mapOf(
                "projects.tree" to """{"projects":[{"id":"/srv/site","label":"site","path":"/srv/site","isAuto":true,"sessionIds":["z"]}]}""",
                "projects.project_sessions" to """{"project":{"id":"x","repos":[{"groups":[{"sessions":[{"id":"z","title":"Older work"}]}]}]}}""",
                "projects.create" to """{"project":{"id":"p_site","name":"site"}}""",
            ),
        )
        val vm = viewModel(socket = socket)
        vm.bind(gateway)
        vm.awaitLoaded()
        vm.selectProject(vm.state.first { it.projects.isNotEmpty() }.projects.single())
        vm.state.first { it.projectSessions != null }

        // The saved folder comes back under a new id; the list stays on it rather than going back to every chat.
        socket.projects["projects.tree"] = """{"projects":[{"id":"p_site","label":"site","path":"/srv/site","isAuto":false,"sessionIds":["z"]}]}"""
        vm.createProject("site", "/srv/site") {}
        val after = vm.state.first { it.projects.singleOrNull()?.id == "p_site" && it.projectSessions != null }
        assertEquals("p_site", after.project?.id)
        assertEquals(listOf("z"), after.projectSessions?.map { it.id })
    }

    @Test
    fun movingAChatMakesTheGatewayRehomeItAndAsksForTheTreeAgain() = runTest(dispatcher) {
        val socket = LiveGateway(
            live = emptyMap(),
            projects = mapOf(
                "projects.tree" to """{"projects":[{"id":"p1","label":"herald","path":"/srv/herald","sessionIds":["z"]}]}""",
                "session.workspace.move" to """{"cwd":"/srv/herald","branch":"main","git_repo_root":"/srv/herald"}""",
            ),
        )
        val vm = viewModel(socket = socket)
        vm.bind(gateway)
        vm.awaitLoaded()
        val project = vm.state.first { it.projects.isNotEmpty() }.projects.single()
        val asked = socket.methods.count { it == "projects.tree" }

        vm.moveToProject(SessionSummary("z", title = "Older work", cwd = "/srv/site"), project)

        // No event says a chat changed projects, so the tree is asked again once, without showing pull-to-refresh.
        vm.state.first { socket.methods.count { it == "projects.tree" } > asked }
        testScheduler.advanceUntilIdle()
        assertEquals(asked + 1, socket.methods.count { it == "projects.tree" })
        assertFalse(vm.state.value.refreshing)
        assertEquals(1, socket.methods.count { it == "session.workspace.move" })
        assertNull(vm.state.value.message)
    }

    @Test
    fun aChatWhoseTurnIsRunningIsNotMovedAndSaysWhy() = runTest(dispatcher) {
        val socket = LiveGateway(
            live = emptyMap(),
            projects = mapOf(
                "projects.tree" to """{"projects":[{"id":"p1","label":"herald","path":"/srv/herald","sessionIds":["z"]}]}""",
                "session.workspace.move" to "busy:session busy",
            ),
        )
        val vm = viewModel(socket = socket)
        vm.bind(gateway)
        vm.awaitLoaded()
        val project = vm.state.first { it.projects.isNotEmpty() }.projects.single()

        vm.moveToProject(SessionSummary("z", title = "Older work", cwd = "/srv/site"), project)

        val after = vm.state.first { it.message != null }
        assertEquals(Res.string.sessions_move_running, assertIs<Said.Line>(after.message).res)
    }

    @Test
    fun movingAChatOnSessionAuthoritySurfacesSessionBusy() = runTest(dispatcher) {
        val socket = LiveGateway(
            live = emptyMap(),
            sessionAuthority = true,
            projects = mapOf(
                "projects.tree" to """{"projects":[{"id":"p1","label":"herald","path":"/srv/herald","sessionIds":["z"]}]}""",
                "session.resume" to """{"session_id":"z","stored_session_id":"z","subscription_id":"sub-1","revision":2,"execution_generation":1}""",
                "session.mutate" to "reason:session_busy",
                "session.detach" to """{"session_id":"z","subscription_id":"sub-1","detached":true}""",
            ),
        )
        val vm = viewModel(socket = socket)
        vm.bind(gateway)
        vm.awaitLoaded()
        val project = vm.state.first { it.projects.isNotEmpty() }.projects.single()

        vm.moveToProject(SessionSummary("z", title = "Older work", cwd = "/srv/site"), project)

        val after = vm.state.first { it.message != null }
        assertEquals(Res.string.sessions_move_running, assertIs<Said.Line>(after.message).res)
        assertTrue("session.workspace.move" !in socket.methods)
        assertEquals(1, socket.methods.count { it == "session.mutate" })
        assertEquals(1, socket.methods.count { it == "session.detach" })
    }

    @Test
    fun movingAChatWithSlowTreeRefreshAsksForProjectsTreeOnlyOnce() = runTest(dispatcher) {
        var treeCalls = 0
        val secondTree = kotlinx.coroutines.CompletableDeferred<Unit>()
        val socket = LiveGateway(
            live = emptyMap(),
            projects = mapOf(
                "projects.tree" to """{"projects":[{"id":"p1","label":"herald","path":"/srv/herald","sessionIds":["z"]}]}""",
                "session.workspace.move" to """{"cwd":"/srv/herald","branch":"main","git_repo_root":"/srv/herald"}""",
            ),
            gate = { method ->
                if (method == "projects.tree" && ++treeCalls == 2) secondTree.await()
            },
        )
        val vm = viewModel(socket = socket)
        vm.bind(gateway)
        vm.awaitLoaded()
        val project = vm.state.first { it.projects.isNotEmpty() }.projects.single()
        val asked = socket.methods.count { it == "projects.tree" }

        vm.moveToProject(SessionSummary("z", title = "Older work", cwd = "/srv/site"), project)
        testScheduler.runCurrent()
        assertFalse(vm.state.value.refreshing)
        secondTree.complete(Unit)
        testScheduler.advanceUntilIdle()

        assertEquals(asked + 1, socket.methods.count { it == "projects.tree" })
    }

    @Test
    fun aBareAuthorityRefusalFallsBackToPlainMoveFailureWords() = runTest(dispatcher) {
        val socket = LiveGateway(
            live = emptyMap(),
            sessionAuthority = true,
            projects = mapOf(
                "projects.tree" to """{"projects":[{"id":"p1","label":"herald","path":"/srv/herald","sessionIds":["z"]}]}""",
                "session.resume" to """{"session_id":"z","stored_session_id":"z","subscription_id":"sub-1","revision":1,"execution_generation":0}""",
                "session.mutate" to "reason:invalid_params",
                "session.detach" to """{"session_id":"z","subscription_id":"sub-1","detached":true}""",
            ),
        )
        val vm = viewModel(socket = socket)
        vm.bind(gateway)
        vm.awaitLoaded()
        val project = vm.state.first { it.projects.isNotEmpty() }.projects.single()

        vm.moveToProject(SessionSummary("z", title = "Older work", cwd = "/srv/site"), project)

        val after = vm.state.first { it.message != null }
        assertEquals(Res.string.sessions_move_failed, assertIs<Said.Line>(after.message).res)
    }

    @Test
    fun aLateMoveFailureAfterSwitchingProfileIsDropped() = runTest(dispatcher) {
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        val socket = LiveGateway(
            live = emptyMap(),
            projects = mapOf(
                "projects.tree" to """{"projects":[{"id":"p1","label":"herald","path":"/srv/herald","sessionIds":["z"]}]}""",
                "session.workspace.move" to "error:stale profile failure",
            ),
            gate = { method -> if (method == "session.workspace.move") gate.await() },
        )
        val vm = viewModel(socket = socket)
        vm.bind(gateway)
        vm.awaitLoaded()
        val project = vm.state.first { it.projects.isNotEmpty() }.projects.single()

        vm.moveToProject(SessionSummary("z", title = "Older work", cwd = "/srv/site"), project)
        testScheduler.runCurrent()
        // Switch profile before the in-flight move fails.
        vm.bind(gateway, profile = "work")
        vm.awaitLoaded()
        gate.complete(Unit)
        testScheduler.advanceUntilIdle()

        assertNull(vm.state.value.message)
    }

    @Test
    fun tappingMoveTwiceWhileInFlightSendsOnlyOneCall() = runTest(dispatcher) {
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        val socket = LiveGateway(
            live = emptyMap(),
            projects = mapOf(
                "projects.tree" to """{"projects":[{"id":"p1","label":"herald","path":"/srv/herald","sessionIds":["z"]}]}""",
                "session.workspace.move" to """{"cwd":"/srv/herald","branch":"main","git_repo_root":"/srv/herald"}""",
            ),
            gate = { method -> if (method == "session.workspace.move") gate.await() },
        )
        val vm = viewModel(socket = socket)
        vm.bind(gateway)
        vm.awaitLoaded()
        val project = vm.state.first { it.projects.isNotEmpty() }.projects.single()
        val chat = SessionSummary("z", title = "Older work", cwd = "/srv/site")

        vm.moveToProject(chat, project)
        vm.moveToProject(chat, project)
        testScheduler.runCurrent()
        gate.complete(Unit)
        testScheduler.advanceUntilIdle()

        assertEquals(1, socket.methods.count { it == "session.workspace.move" })
    }

    @Test
    fun aRefusedRenameGoesBackToTheOldName() = runTest(dispatcher) {
        val socket = LiveGateway(
            live = emptyMap(),
            projects = mapOf(
                "projects.tree" to """{"projects":[{"id":"p1","label":"herald","path":"/srv/herald","isAuto":false,"sessionIds":["z"]}]}""",
                "projects.update" to "error:name taken",
            ),
        )
        val vm = viewModel(socket = socket)
        vm.bind(gateway)
        vm.awaitLoaded()
        val project = vm.state.first { it.projects.isNotEmpty() }.projects.single()
        // Even with no tree to ask again, the name goes back.
        socket.projects["projects.tree"] = "error:tree down"
        vm.renameProject(project, "Taken")
        val after = vm.state.first { it.message != null }
        assertEquals("herald", after.projects.single().label)
        assertEquals(Said.Verbatim("name taken"), after.message)
    }

    @Test
    fun aRefusedProjectKeepsTheFormOpenWithTheReason() = runTest(dispatcher) {
        val socket = LiveGateway(live = emptyMap(), projects = mapOf("projects.create" to "error:folder already belongs to project 'herald'"))
        val vm = viewModel(socket = socket)
        vm.bind(gateway)
        vm.awaitLoaded()
        var done: Said? = null
        vm.createProject("Dup", "/srv/herald") { done = it }
        vm.state.first { done != null }
        assertTrue(assertIs<Said.Verbatim>(done).text.contains("already belongs"))
    }

    @Test
    fun renamingShowsAtOnceAndDeletingTheOpenProjectShowsEveryChat() = runTest(dispatcher) {
        val socket = LiveGateway(
            live = emptyMap(),
            projects = mapOf(
                "projects.tree" to """{"projects":[{"id":"p1","label":"herald","path":"/srv/herald","sessionIds":["z"]}]}""",
                "projects.project_sessions" to """{"project":{"id":"p1","repos":[{"groups":[{"sessions":[{"id":"z","title":"Older work"}]}]}]}}""",
            ),
        )
        val vm = viewModel(socket = socket)
        vm.bind(gateway)
        vm.awaitLoaded()
        val project = vm.state.first { it.projects.isNotEmpty() }.projects.single()
        vm.selectProject(project)
        vm.state.first { it.projectSessions != null }

        socket.projects["projects.tree"] = """{"projects":[{"id":"p1","label":"Herald app","path":"/srv/herald","sessionIds":["z"]}]}"""
        vm.renameProject(project, "Herald app")
        assertEquals("Herald app", vm.state.value.project?.label)
        assertEquals("Herald app", vm.state.value.projects.single().label)

        socket.projects["projects.tree"] = """{"projects":[{"id":"__no_project__","label":"Home","isNoProject":true,"sessionCount":3}]}"""
        vm.deleteProject(project)
        val after = vm.state.first { it.project == null && it.projects.isEmpty() }
        assertEquals(listOf("a", "b"), after.listed.map { it.id })
        assertTrue("projects.delete" in socket.methods)
    }

    @Test
    fun noChipsWhenEveryChatIsInHome() = runTest(dispatcher) {
        val socket = LiveGateway(
            live = emptyMap(),
            projects = mapOf("projects.tree" to """{"projects":[{"id":"__no_project__","label":"Home","isNoProject":true,"sessionCount":2}]}"""),
        )
        val vm = viewModel(socket = socket)
        vm.bind(gateway)
        vm.awaitLoaded()
        advanceTimeBy(1_000)
        assertTrue(vm.state.value.projects.isEmpty())
    }

    @Test
    fun aPageWithNothingNewStopsLoadingMore() = runTest(dispatcher) {
        val vm = viewModel(total = 200)
        vm.bind(gateway)
        assertTrue(vm.awaitLoaded().canLoadMore)

        vm.loadMore()

        val state = vm.state.first { !it.loadingMore }
        assertEquals(listOf("a", "b"), state.sessions.map { it.id })
        assertFalse(state.canLoadMore)
    }

    @Test
    fun aRefreshDuringLoadMoreClearsItsSpinner() = runTest(dispatcher) {
        val vm = viewModel(total = 200)
        vm.bind(gateway)
        vm.awaitLoaded()

        vm.loadMore()
        vm.refresh()

        assertFalse(vm.state.first { !it.refreshing }.loadingMore)
    }

    @Test
    fun failedDeleteRestoresTheRowAndExplains() = runTest(dispatcher) {
        val vm = viewModel(deleteStatus = HttpStatusCode.ServiceUnavailable)
        vm.bind(gateway)
        val beta = vm.awaitLoaded().sessions.first { it.id == "b" }

        vm.delete(beta)

        val state = vm.state.first { it.message != null }
        assertEquals(listOf("a", "b"), state.sessions.map { it.id })
        assertTrue("Store is busy" in assertIs<Said.Verbatim>(state.message).text)
    }

    @Test
    fun archivingOffersUndoWhichPutsTheRowBackWhereItWas() = runTest(dispatcher) {
        val patches = mutableListOf<String>()
        val vm = viewModel(patches = patches)
        vm.bind(gateway)
        val alpha = vm.awaitLoaded().sessions.first { it.id == "a" }

        vm.toggleArchived(alpha)
        val archived = vm.state.first { it.undo != null }
        assertEquals(listOf("b"), archived.sessions.map { it.id })
        assertEquals(Res.string.sessions_archived, archived.undo!!.message)

        vm.undoArchive(vm.state.value.undo!!)
        val restored = vm.state.first { patches.size == 2 }
        assertEquals(listOf("a", "b"), restored.sessions.map { it.id })
        assertEquals(null, restored.undo)
        assertTrue(""""archived":true""" in patches[0], patches[0])
        assertTrue(""""archived":false""" in patches[1], patches[1])
    }

    @Test
    fun undoTappedWhileTheToastFadesOutStillPutsTheRowBack() = runTest(dispatcher) {
        val patches = mutableListOf<String>()
        val vm = viewModel(patches = patches)
        vm.bind(gateway)
        val alpha = vm.awaitLoaded().sessions.first { it.id == "a" }

        vm.toggleArchived(alpha)
        val offer = vm.state.first { it.undo != null }.undo!!
        // The time is up: the offer is cleared, but the toast still shows it while it fades out.
        vm.dismissUndo()
        vm.undoArchive(offer)
        val restored = vm.state.first { patches.size == 2 }
        assertEquals(listOf("a", "b"), restored.sessions.map { it.id })

        // A second tap on the same fading toast takes nothing back twice.
        vm.undoArchive(offer)
        runCurrent()
        assertEquals(2, patches.size)
    }

    @Test
    fun undoOfAnOfferThatWasReplacedDoesNothing() = runTest(dispatcher) {
        val patches = mutableListOf<String>()
        val vm = viewModel(patches = patches)
        vm.bind(gateway)
        val loaded = vm.awaitLoaded().sessions

        vm.toggleArchived(loaded.first { it.id == "a" })
        val first = vm.state.first { it.undo != null }.undo!!
        vm.toggleArchived(loaded.first { it.id == "b" })
        vm.state.first { it.undo != null && it.undo !== first }

        // The toast for "a" was still fading out when "b"'s replaced it.
        vm.undoArchive(first)
        runCurrent()
        assertEquals(2, patches.size)
        assertEquals(emptyList(), vm.state.value.sessions.map { it.id })
    }

    @Test
    fun undoOfAnEqualOfferTheToastStillHoldsTakesTheNewOneBack() = runTest(dispatcher) {
        val patches = mutableListOf<String>()
        val vm = viewModel(patches = patches)
        vm.clock = object : Clock { override fun now() = Instant.fromEpochMilliseconds(1_000) }
        vm.bind(gateway)
        val beta = vm.awaitLoaded().sessions.first { it.id == "b" }

        vm.toggleArchived(beta)
        val first = vm.state.first { it.undo != null }.undo!!
        vm.undoArchive(first)
        vm.state.first { patches.size == 2 && it.sessions.any { row -> row.id == "b" } }

        // The same row archived again in the same instant: the new offer equals the old one, and the toast's
        // state keeps the old instance for an equal value, so that's the one its Undo passes.
        vm.toggleArchived(vm.state.value.sessions.first { it.id == "b" })
        val second = vm.state.first { patches.size == 3 && it.undo != null }.undo!!
        assertEquals(first, second)
        vm.undoArchive(first)
        runCurrent()
        assertEquals(4, patches.size)
        assertEquals(listOf("a", "b"), vm.state.value.sessions.map { it.id })
    }

    @Test
    fun aChatInNeitherListOffersNoUndo() = runTest(dispatcher) {
        val patches = mutableListOf<String>()
        val vm = viewModel(patches = patches)
        vm.bind(gateway)
        vm.awaitLoaded()
        // As the chat menu passes a chat opened from elsewhere: whether it's archived is only a guess.
        vm.toggleArchived(SessionSummary("elsewhere", title = "Opened from a notification"))
        vm.state.first { patches.size == 1 }
        advanceTimeBy(1_000)
        assertEquals(null, vm.state.value.undo)
    }

    @Test
    fun aFailedArchivePutsTheRowBackAndOffersNoUndo() = runTest(dispatcher) {
        val vm = viewModel(patchStatus = HttpStatusCode.ServiceUnavailable)
        vm.bind(gateway)
        vm.toggleArchived(vm.awaitLoaded().sessions.first { it.id == "b" })
        val state = vm.state.first { it.message != null }
        assertEquals(listOf("a", "b"), state.sessions.map { it.id })
        assertEquals(null, state.undo)
    }

    @Test
    fun successfulDeleteRemovesTheRow() = runTest(dispatcher) {
        val vm = viewModel()
        vm.bind(gateway)
        vm.delete(vm.awaitLoaded().sessions.first { it.id == "a" })
        assertEquals(listOf("b"), vm.state.value.sessions.map { it.id })
    }

    @Test
    fun unauthorizedListFlagsSessionExpired() = runTest(dispatcher) {
        val vm = viewModel(listStatus = HttpStatusCode.Unauthorized)
        vm.bind(gateway)
        assertTrue(vm.state.first { it.sessionExpired }.sessionExpired)
    }

    @Test
    fun consumingTheExpiryFlagClearsItForTheNextMount() = runTest(dispatcher) {
        val vm = viewModel(listStatus = HttpStatusCode.Unauthorized)
        vm.bind(gateway)
        assertTrue(vm.state.first { it.sessionExpired }.sessionExpired)

        vm.consumeSessionExpired()

        assertFalse(vm.state.value.sessionExpired)
    }
    /**
     * A gateway's archive as `GET /api/sessions?archived=only` serves it (hermes-agent `_session_rows` with
     * `include_pinned=True`): the page of [archived] rows at offset/limit, then every pinned row the page missed,
     * archived or not, back-filled on every page. The total counts the archived rows only.
     */
    private fun archivePage(archived: List<String>, pinnedUnarchived: List<String> = emptyList(), pinnedArchived: Set<String> = emptySet()) =
        { filter: String?, offset: Int, limit: Int ->
            val page = archived.drop(offset).take(limit)
            val backFilled = (archived.filter { it in pinnedArchived } - page.toSet()).map { """{"id":"$it","pinned":true,"archived":true}""" } +
                pinnedUnarchived.map { """{"id":"$it","pinned":true,"archived":false}""" }
            val rows = page.map { """{"id":"$it","pinned":${it in pinnedArchived},"archived":true}""" } + backFilled
            if (filter == "only") """{"sessions":[${rows.joinToString(",")}],"total":${archived.size}}"""
            else """{"sessions":[${pinnedUnarchived.joinToString(",") { """{"id":"$it","pinned":true}""" }}],"total":${pinnedUnarchived.size}}"""
        }

    @Test
    fun theArchivedListLeavesOutPinnedChatsThatArentArchived() = runTest(dispatcher) {
        val vm = viewModel(listPage = archivePage(listOf("old"), pinnedUnarchived = listOf("kept")))
        vm.bind(gateway)
        vm.awaitLoaded()

        vm.setFilter(SessionListFilter.Archived)

        val state = vm.state.first { !it.loading && it.filter == SessionListFilter.Archived }
        assertEquals(listOf("old"), state.sessions.map { it.id })
        assertTrue(state.sessions.all { it.archived })
        assertFalse(state.canLoadMore)
    }

    @Test
    fun pinnedChatsBackFilledIntoTheArchiveDontSkipArchivedRowsOnTheNextPage() = runTest(dispatcher) {
        val archived = (0 until 60).map { "arch" + it.toString().padStart(2, '0') }
        val reads = mutableListOf<Pair<String?, Int>>()
        val vm = viewModel(listPage = archivePage(archived, pinnedUnarchived = listOf("pin1", "pin2")), listRequests = reads)
        vm.bind(gateway)
        vm.awaitLoaded()
        vm.setFilter(SessionListFilter.Archived)
        assertTrue(vm.state.first { !it.loading && it.filter == SessionListFilter.Archived }.canLoadMore)

        vm.loadMore()

        val state = vm.state.first { !it.loadingMore }
        // The second page starts after the 50 archived rows the first one held.
        assertEquals(listOf<Pair<String?, Int>>("only" to 0, "only" to 50), reads.filter { it.first == "only" })
        assertEquals(archived, state.sessions.map { it.id })
        assertFalse(state.canLoadMore)
    }

    @Test
    fun anArchivedPinBackFilledOntoTheFirstPageDoesntSkipArchivedRowsOnTheNextPage() = runTest(dispatcher) {
        // An archived, pinned chat older than the first page comes back on it too, out of its place.
        val archived = (0 until 60).map { "arch" + it.toString().padStart(2, '0') }
        val reads = mutableListOf<Pair<String?, Int>>()
        val vm = viewModel(listPage = archivePage(archived, pinnedArchived = setOf("arch57")), listRequests = reads)
        vm.bind(gateway)
        vm.awaitLoaded()
        vm.setFilter(SessionListFilter.Archived)
        assertTrue(vm.state.first { !it.loading && it.filter == SessionListFilter.Archived }.canLoadMore)

        vm.loadMore()

        val state = vm.state.first { !it.loadingMore }
        assertEquals(archived.toSet(), state.sessions.map { it.id }.toSet())
        assertEquals(60, state.sessions.size)
        assertFalse(state.canLoadMore)
    }

    /**
     * A gateway's recent list ([rows], newest first) as `GET /api/sessions?archived=exclude` serves it: the page at
     * offset/limit, then every [pinned] row the page missed, on every page. The total counts [rows].
     */
    private fun recentPage(rows: List<String>, pinned: Set<String>) = { _: String?, offset: Int, limit: Int ->
        val page = rows.drop(offset).take(limit)
        val all = page + (rows.filter { it in pinned } - page.toSet())
        """{"sessions":[${all.joinToString(",") { """{"id":"$it","pinned":${it in pinned}}""" }}],"total":${rows.size}}"""
    }

    private val sixtyArchived = (0 until 60).map { "arch" + it.toString().padStart(2, '0') }

    /** The archive of [sixtyArchived] with two pinned chats that aren't archived back-filled, its first page loaded. */
    private suspend fun archiveWithPins(
        reads: MutableList<Pair<String?, Int>> = mutableListOf(),
        limits: MutableList<Int> = mutableListOf(),
        patches: MutableList<String> = mutableListOf(),
    ): SessionsViewModel {
        val vm = viewModel(
            listPage = archivePage(sixtyArchived, pinnedUnarchived = listOf("pin1", "pin2")),
            listRequests = reads, listLimits = limits, patches = patches,
        )
        vm.bind(gateway)
        vm.awaitLoaded()
        vm.setFilter(SessionListFilter.Archived)
        vm.state.first { !it.loading && it.filter == SessionListFilter.Archived }
        return vm
    }

    @Test
    fun pinsOlderThanTheFirstRecentPageDontSkipRowsOnTheNextPage() = runTest(dispatcher) {
        val rows = (0 until 60).map { "r" + it.toString().padStart(2, '0') } + listOf("old1", "old2")
        val reads = mutableListOf<Pair<String?, Int>>()
        val vm = viewModel(listPage = recentPage(rows, pinned = setOf("old1", "old2")), listRequests = reads)
        vm.bind(gateway)
        assertTrue(vm.awaitLoaded().canLoadMore)

        vm.loadMore()

        val state = vm.state.first { !it.loadingMore }
        // The pins stay on Recent, but the second page starts after the 50 rows the first one paged through.
        assertEquals(listOf<Pair<String?, Int>>("exclude" to 0, "exclude" to 50), reads)
        assertEquals(rows.toSet(), state.sessions.map { it.id }.toSet())
        assertEquals(62, state.sessions.size)
        assertFalse(state.canLoadMore)
    }

    @Test
    fun aSavedArchiveLeavesOutPinnedChatsThatArentArchived() = runTest(dispatcher) {
        // Saved before Kyllene left the back-filled pins out.
        val cache = OfflineCache(InMemoryOfflineDao(), PlainSealer, EmptyCoroutineContext) { 7_000L }
        cache.saveList(
            gateway.gatewayUrl, null, SessionListFilter.Archived,
            listOf(SessionSummary("old", archived = true), SessionSummary("kept", pinned = true)),
        )
        val vm = viewModel(listStatus = HttpStatusCode.InternalServerError, cache = cache)
        vm.bind(gateway)
        vm.awaitLoaded()

        vm.setFilter(SessionListFilter.Archived)

        val state = vm.state.first { !it.loading && it.filter == SessionListFilter.Archived }
        assertEquals(listOf("old"), state.sessions.map { it.id })
        assertEquals(7_000L, state.savedCopyAt)
    }

    @Test
    fun deletingAnArchivedChatStartsTheNextPageOneSooner() = runTest(dispatcher) {
        val reads = mutableListOf<Pair<String?, Int>>()
        val vm = archiveWithPins(reads)

        vm.delete(vm.state.value.sessions.first { it.id == "arch10" })
        vm.loadMore()

        vm.state.first { !it.loadingMore }
        // The gateway's archive moved up one past the deleted chat, so the row after the first page is now its 49th.
        assertEquals("only" to 49, reads.last())
    }

    @Test
    fun anUndoneUnarchiveLeavesTheNextPageWhereItWas() = runTest(dispatcher) {
        val reads = mutableListOf<Pair<String?, Int>>()
        val patches = mutableListOf<String>()
        val vm = archiveWithPins(reads, patches = patches)

        vm.toggleArchived(vm.state.value.sessions.first { it.id == "arch10" })
        vm.state.first { it.undo != null }
        vm.undoArchive(vm.state.value.undo!!)
        vm.state.first { patches.size == 2 }
        vm.loadMore()

        vm.state.first { !it.loadingMore }
        assertEquals("only" to 50, reads.last())
    }

    @Test
    fun aRefreshAfterTwoPagesAsksForBoth() = runTest(dispatcher) {
        val reads = mutableListOf<Pair<String?, Int>>()
        val limits = mutableListOf<Int>()
        val vm = archiveWithPins(reads, limits)
        vm.loadMore()
        vm.state.first { !it.loadingMore }

        vm.refresh()

        val state = vm.state.first { !it.refreshing }
        assertEquals("only" to 0, reads.last())
        assertEquals(100, limits.last())
        assertEquals(sixtyArchived, state.sessions.map { it.id })
        assertFalse(state.canLoadMore)
    }

    @Test
    fun bulkArchiveOffersMultiUndoAndRestoresAllRows() = runTest(dispatcher) {
        val patches = mutableListOf<String>()
        val vm = viewModel(
            patches = patches,
            total = 3,
            rows = """{"id":"a","title":"Alpha"},{"id":"b","title":"Beta"},{"id":"c","title":"Gamma"}""",
        )
        vm.bind(gateway)
        val loaded = vm.awaitLoaded().sessions
        val targets = loaded.filter { it.id == "a" || it.id == "c" }

        vm.setArchivedMany(targets, archived = true)
        val archived = vm.state.first { it.undo != null }
        assertEquals(listOf("b"), archived.sessions.map { it.id })
        assertEquals(2, archived.undo!!.count)
        assertEquals(Res.string.sessions_archived, archived.undo!!.message)

        vm.undoArchive(vm.state.value.undo!!)
        val restored = vm.state.first { patches.size == 4 }
        assertEquals(listOf("a", "b", "c"), restored.sessions.map { it.id })
        assertEquals(null, restored.undo)
    }

    @Test
    fun bulkPinUpdatesOnlyRowsThatNeedChanging() = runTest(dispatcher) {
        val patches = mutableListOf<String>()
        val vm = viewModel(
            patches = patches,
            total = 2,
            rows = """{"id":"a","title":"Alpha","pinned":true},{"id":"b","title":"Beta","pinned":false}""",
        )
        vm.bind(gateway)
        val loaded = vm.awaitLoaded().sessions

        vm.setPinnedMany(loaded, pinned = true)
        assertEquals(1, patches.size)
        assertTrue(vm.state.value.sessions.all { it.pinned })

        vm.setPinnedMany(vm.state.value.sessions, pinned = false)
        assertEquals(3, patches.size)
        assertTrue(vm.state.value.sessions.none { it.pinned })
    }

    @Test
    fun bulkDeleteRemovesAllSelectedRowsAndRollsBackOnFailure() = runTest(dispatcher) {
        val okVm = viewModel(
            total = 3,
            rows = """{"id":"a","title":"Alpha"},{"id":"b","title":"Beta"},{"id":"c","title":"Gamma"}""",
        )
        okVm.bind(gateway)
        val loaded = okVm.awaitLoaded().sessions
        okVm.deleteMany(loaded.filter { it.id != "b" })
        assertEquals(listOf("b"), okVm.state.value.sessions.map { it.id })

        val failVm = viewModel(
            deleteStatus = HttpStatusCode.ServiceUnavailable,
            total = 2,
            rows = """{"id":"a","title":"Alpha"},{"id":"b","title":"Beta"}""",
        )
        failVm.bind(gateway)
        failVm.deleteMany(failVm.awaitLoaded().sessions)
        val failedState = failVm.state.first { it.message != null }
        assertEquals(listOf("a", "b"), failedState.sessions.map { it.id })
    }

    @Test
    fun bulkDeleteDefersMidBatchRefreshEventsUntilBatchCompletes() = runTest(dispatcher) {
        val gate = CompletableDeferred<Unit>()
        var serverRows = """{"id":"a","title":"Alpha"},{"id":"b","title":"Beta"},{"id":"c","title":"Gamma"}"""
        val socket = LiveGateway(emptyMap())
        val vm = viewModel(
            socket = socket,
            total = 3,
            rowsNow = { serverRows },
            beforeMutate = { gate.await() },
        )
        vm.bind(gateway)
        val loaded = vm.awaitLoaded().sessions

        vm.deleteMany(loaded.filter { it.id != "b" })
        // Optimistically removed immediately.
        assertEquals(listOf("b"), vm.state.value.sessions.map { it.id })

        // Gateway emits sessions.changed while DELETEs are still in flight (server still has "c").
        serverRows = """{"id":"b","title":"Beta"},{"id":"c","title":"Gamma"}"""
        socket.pushEvent("sessions.changed")
        assertEquals(listOf("b"), vm.state.value.sessions.map { it.id }, "mid-batch reload must be deferred")

        // Finish the batch; the deferred reload runs against the settled server state.
        serverRows = """{"id":"b","title":"Beta"}"""
        gate.complete(Unit)
        assertEquals(listOf("b"), vm.state.value.sessions.map { it.id })
    }

    @Test
    fun failedPinDoesNotReplaceTheArchiveWithRecentChats() = runTest(dispatcher) {
        val gate = CompletableDeferred<Unit>()
        var rows = """{"id":"a","title":"Alpha"}"""
        val vm = viewModel(
            patchStatus = HttpStatusCode.ServiceUnavailable,
            rowsNow = { rows },
            beforeMutate = { gate.await() },
        )
        vm.bind(gateway)
        vm.togglePinned(vm.awaitLoaded().sessions.single())
        rows = """{"id":"b","title":"Beta","archived":true}"""
        vm.setFilter(SessionListFilter.Archived)
        assertEquals("b", vm.awaitLoaded().sessions.single().id)
        gate.complete(Unit)
        assertEquals("b", vm.state.first { it.message != null }.sessions.single().id)
    }

    @Test
    fun failedPinDoesNotRestoreAnotherGatewaysChats() = runTest(dispatcher) {
        val gate = CompletableDeferred<Unit>()
        var rows = """{"id":"a","title":"Alpha"}"""
        val vm = viewModel(
            patchStatus = HttpStatusCode.ServiceUnavailable,
            rowsNow = { rows },
            beforeMutate = { gate.await() },
        )
        vm.bind(gateway)
        vm.togglePinned(vm.awaitLoaded().sessions.single())
        rows = """{"id":"b","title":"Beta"}"""
        vm.bind(SavedGateway("https://other.example.ts.net"))
        assertEquals("b", vm.awaitLoaded().sessions.single().id)
        gate.complete(Unit)
        testScheduler.runCurrent()
        assertEquals("b", vm.state.value.sessions.single().id)
        assertNull(vm.state.value.message)
    }

    @Test
    fun lateAccountNameDoesNotReplaceCurrentGatewayUser() = runTest(dispatcher) {
        val gate = CompletableDeferred<Unit>()
        val vm = viewModel(accountName = { host ->
            if (host == "hermes.example.ts.net") gate.await()
            host
        })
        vm.bind(gateway)
        vm.bind(SavedGateway("https://other.example.ts.net"))
        testScheduler.runCurrent()
        assertEquals("other.example.ts.net", vm.user.value?.label)
        gate.complete(Unit)
        testScheduler.runCurrent()
        assertEquals("other.example.ts.net", vm.user.value?.label)
    }

    @Test
    fun bulkExpiryDoesNotSignOutAnotherGateway() = runTest(dispatcher) {
        for (action in listOf("archive", "delete", "pin")) {
            val gate = CompletableDeferred<Unit>()
            val vm = viewModel(
                patchStatus = HttpStatusCode.Unauthorized,
                deleteStatus = HttpStatusCode.Unauthorized,
                beforeMutate = { gate.await() },
            )
            vm.bind(gateway)
            val rows = vm.awaitLoaded().sessions
            when (action) {
                "archive" -> vm.setArchivedMany(rows, archived = true)
                "delete" -> vm.deleteMany(rows)
                "pin" -> vm.setPinnedMany(rows, pinned = true)
            }
            vm.bind(SavedGateway("https://other.example.ts.net"))
            vm.awaitLoaded()
            gate.complete(Unit)
            testScheduler.runCurrent()
            assertFalse(vm.state.value.sessionExpired, action)
        }
    }

    @Test
    fun bulkArchiveSessionExpiredPropagatesEvenAfterFilterChanges() = runTest(dispatcher) {
        val gate = CompletableDeferred<Unit>()
        val vm = viewModel(
            patchStatus = HttpStatusCode.Unauthorized,
            total = 2,
            rows = """{"id":"a","title":"Alpha"},{"id":"b","title":"Beta"}""",
            beforeMutate = { gate.await() },
        )
        vm.bind(gateway)
        val loaded = vm.awaitLoaded().sessions

        vm.setArchivedMany(loaded, archived = true)
        // User switches filter before the unauthorized PATCH response lands.
        vm.setFilter(SessionListFilter.Archived)
        gate.complete(Unit)

        assertTrue(vm.state.first { it.sessionExpired }.sessionExpired)
    }

    @Test
    fun bulkActionDuringSlowRefreshClearsSpinnerAndReloadsAfterBatch() = runTest(dispatcher) {
        var gate: CompletableDeferred<Unit>? = null
        var serverRows = """{"id":"a","title":"Alpha"},{"id":"b","title":"Beta"}"""
        val vm = viewModel(
            total = 2,
            rowsNow = { serverRows },
            beforeList = { gate?.await() },
        )
        vm.bind(gateway)
        val loaded = vm.awaitLoaded().sessions

        // Start a slow pull-to-refresh; then trigger a bulk action before the refresh answers.
        gate = CompletableDeferred()
        vm.refresh()
        assertTrue(vm.state.value.refreshing)

        // Release subsequent reloads (the deferred reload after the batch completes).
        serverRows = """{"id":"b","title":"Beta"},{"id":"c","title":"Gamma"}"""
        gate = null
        vm.setArchivedMany(listOf(loaded.first()), archived = true)

        assertFalse(vm.state.value.refreshing, "refresh spinner must not stick when a bulk action cancels loadJob")
        assertFalse(vm.state.value.loading)
        assertEquals(listOf("b", "c"), vm.state.value.sessions.map { it.id })
    }

    @Test
    fun quietReloadDuringBulkArchiveWaitsForTheBatch() = runTest(dispatcher) {
        val gate = CompletableDeferred<Unit>()
        var serverRows = """{"id":"a","title":"Alpha"},{"id":"b","title":"Beta"}"""
        val vm = viewModel(total = 2, rowsNow = { serverRows }, beforeMutate = { gate.await() })
        vm.bind(gateway)
        val loaded = vm.awaitLoaded().sessions

        vm.setArchivedMany(listOf(loaded.first()), archived = true)
        assertEquals(listOf("b"), vm.state.value.sessions.map { it.id })
        // The list shows again (or the socket comes back) while the PATCH is out: the gateway still lists "a".
        vm.refreshQuietly()
        runCurrent()
        assertEquals(listOf("b"), vm.state.value.sessions.map { it.id }, "a reload mid-batch must not bring the archived row back")

        // Once the batch is in, the held reload runs: the gateway's list (now with a new chat) shows.
        serverRows = """{"id":"b","title":"Beta"},{"id":"c","title":"Gamma"}"""
        gate.complete(Unit)
        runCurrent()
        assertEquals(listOf("b", "c"), vm.state.value.sessions.map { it.id })
    }

    private fun String.unreadSent() = Json.parseToJsonElement(this).jsonObject.getValue("unread").jsonPrimitive.content

    @Test
    fun markingAChatUnreadShowsItAsANewReplyAndTellsTheGateway() = runTest(dispatcher) {
        val gate = CompletableDeferred<Unit>()
        val patches = mutableListOf<String>()
        val vm = viewModel(socket = LiveGateway(emptyMap()), patches = patches, beforeMutate = { gate.await() })
        vm.bind(gateway)
        val beta = vm.awaitLoaded().sessions.first { it.id == "b" }
        vm.setVisible(true)
        backgroundScope.launch { vm.statuses.collect {} }

        vm.setUnread(beta, unread = true)
        // A second tap while the gateway hasn't answered sends nothing more.
        vm.setUnread(beta, unread = true)

        assertEquals(RowStatus(unread = true), vm.statuses.first { "b" in it }.getValue("b"))
        gate.complete(Unit)
        vm.state.first { patches.isNotEmpty() }
        runCurrent()
        assertEquals(listOf("true"), patches.map { it.unreadSent() })
        assertTrue(assertNotNull(vm.seen.value).isUnread(beta))
    }

    @Test
    fun aChatMarkedUnreadHereIsReadOnceAnotherClientReadsIt() = runTest(dispatcher) {
        val seen = SeenStore(InMemoryKeyValueStore()) { 0.0 }
        var readAt = "1200.0"
        val vm = viewModel(
            seen = seen,
            rowsNow = { """{"id":"a","title":"Alpha"},{"id":"b","title":"Beta","last_active":1100.0,"last_read_at":$readAt}""" },
        )
        vm.bind(gateway)
        vm.setUnread(vm.awaitLoaded().sessions.first { it.id == "b" }, unread = true)
        seen.seen(gateway.gatewayUrl).first { "b" in it.markedUnread }

        // Hermes Desktop reads it: the gateway's watermark moves past the one the mark was made against.
        readAt = "1500.0"
        vm.refresh()
        val row = vm.state.first { s -> s.sessions.any { it.id == "b" && it.lastReadAt == 1500.0 } }.sessions.first { it.id == "b" }
        assertFalse(assertNotNull(vm.seen.value).isUnread(row))
    }

    @Test
    fun markingAChatReadClearsTheGatewaysUnreadAtOnceAndTellsIt() = runTest(dispatcher) {
        val patches = mutableListOf<String>()
        // Marked unread from another client: the gateway's watermark is zero.
        val vm = viewModel(
            patches = patches,
            rows = """{"id":"a","title":"Alpha"},{"id":"b","title":"Beta","last_active":1300.0,"unread":true,"last_read_at":0}""",
        )
        vm.bind(gateway)
        val beta = vm.awaitLoaded().sessions.first { it.id == "b" }
        assertTrue(assertNotNull(vm.seen.value).isUnread(beta))

        vm.setUnread(beta, unread = false)

        val row = vm.state.value.sessions.first { it.id == "b" }
        assertFalse(assertNotNull(vm.seen.value).isUnread(row))
        vm.state.first { patches.isNotEmpty() }
        assertEquals(listOf("false"), patches.map { it.unreadSent() })
    }

    @Test
    fun aMarkTheGatewayTurnsDownGoesBackAndSaysWhy() = runTest(dispatcher) {
        val seen = SeenStore(InMemoryKeyValueStore()) { 0.0 }
        val vm = viewModel(seen = seen, patchStatus = HttpStatusCode.ServiceUnavailable)
        vm.bind(gateway)
        val beta = vm.awaitLoaded().sessions.first { it.id == "b" }

        vm.setUnread(beta, unread = true)

        val state = vm.state.first { it.message != null }
        assertTrue("Store is busy" in assertIs<Said.Verbatim>(state.message).text)
        assertFalse(seen.seen(gateway.gatewayUrl).first().isUnread(state.sessions.first { it.id == "b" }))
        assertEquals(beta, state.sessions.first { it.id == "b" })
    }

    @Test
    fun aRefusalThatComesInAfterAProfileSwitchLeavesTheNewListAlone() = runTest(dispatcher) {
        val gate = CompletableDeferred<Unit>()
        val seen = SeenStore(InMemoryKeyValueStore()) { 0.0 }
        val vm = viewModel(seen = seen, patchStatus = HttpStatusCode.ServiceUnavailable, beforeMutate = { gate.await() })
        vm.bind(gateway)
        val beta = vm.awaitLoaded().sessions.first { it.id == "b" }
        vm.setUnread(beta, unread = true)

        vm.bind(gateway, profile = "work")
        vm.awaitLoaded()
        gate.complete(Unit)

        // The mark goes back where it was made; the list now showing hears nothing of it.
        seen.seen(gateway.gatewayUrl).first { "b" !in it.markedUnread }
        runCurrent()
        assertEquals(null, vm.state.value.message)
        assertFalse(seen.seen(gateway.gatewayUrl, "work").first().isUnread(beta))
        assertFalse(assertNotNull(vm.seen.value).isUnread(vm.state.value.sessions.first { it.id == "b" }))
    }

    @Test
    fun aRowsMenuOffersMarkReadOrUnreadByWhatItShows() {
        assertEquals(true, null.readMark(open = false))
        assertEquals(false, RowStatus(unread = true).readMark(open = false))
        assertEquals(true, RowStatus(waiting = dev.hermeskotlin.core.chat.Waiting.Approval).readMark(open = false))
        // Nothing while a turn runs, and the open chat is being read.
        assertEquals(null, RowStatus(unread = true, running = true).readMark(open = false))
        assertEquals(null, null.readMark(open = true))
        assertEquals(false, RowStatus(unread = true).readMark(open = true))
    }

    @Test
    fun theOpenChatUnderAPageIsStillBeingReadSoItCantBeMarkedUnread() {
        // A page (Scheduled, Config…) in the chat's place leaves no row selected, but going back to the chat doesn't
        // read it again: marked unread meanwhile, it would stay unread while it's read.
        assertEquals(setOf("open"), chatsBeingRead(openSessionId = "open", windowed = emptySet()))
        assertEquals(null, RowStatus().readMark(open = "open" in chatsBeingRead("open", emptySet())))
        assertEquals(setOf("open", "side"), chatsBeingRead("open", setOf("side")))
        assertEquals(emptySet(), chatsBeingRead(null, emptySet()))
    }

    @Test
    fun theFiltersAndOrderAreKeptForTheNextLaunch() = runTest(dispatcher) {
        val store = ChatListPrefsStore(InMemoryKeyValueStore())
        val first = viewModel(listPrefs = store)
        first.bind(gateway)
        first.setSort(ChatSort.Title)
        first.setAttentionFilter(AttentionFilter.Pinned)
        first.setSource("telegram")
        first.setModel("model-a")
        first.setHideScheduled(true)
        first.setPinsFirst(false)

        // The app closed and opened again on the same gateway: the same filters and order come back.
        val next = viewModel(listPrefs = store)
        next.bind(gateway)
        runCurrent()

        val state = next.state.value
        assertEquals(ChatSort.Title, state.sort)
        assertEquals("telegram", state.source)
        assertEquals("model-a", state.model)
        assertTrue(state.hideScheduled)
        assertFalse(state.pinsFirst)
        assertEquals(AttentionFilter.Pinned, next.attentionFilter.value)

        // Back to the defaults, and the next launch has none of them.
        next.resetListFilters()
        val third = viewModel(listPrefs = store)
        third.bind(gateway)
        runCurrent()
        assertEquals(ChatSort.Recent, third.state.value.sort)
        assertNull(third.state.value.source)
        assertNull(third.state.value.model)
        assertFalse(third.state.value.hideScheduled)
        assertTrue(third.state.value.pinsFirst)
        assertEquals(AttentionFilter.All, third.attentionFilter.value)
    }

    @Test
    fun theSourceAndModelAreKeptForEachGateway() = runTest(dispatcher) {
        val store = ChatListPrefsStore(InMemoryKeyValueStore())
        val first = viewModel(listPrefs = store)
        first.bind(gateway)
        first.setSource("telegram")
        first.setModel("model-a")

        // Another gateway has its own sources and models: its saved ones are loaded on its own.
        val other = SavedGateway("https://other.example.ts.net")
        val second = viewModel(listPrefs = store)
        second.bind(other)
        runCurrent()
        assertNull(second.state.value.source)
        assertNull(second.state.value.model)

        val back = viewModel(listPrefs = store)
        back.bind(gateway)
        runCurrent()
        assertEquals("telegram", back.state.value.source)
        assertEquals("model-a", back.state.value.model)
    }

    @Test
    fun theSourceAndModelRestoreWithTrailingSlashUrlAndStayPerProfile() = runTest(dispatcher) {
        val store = ChatListPrefsStore(InMemoryKeyValueStore())
        val trailingSlash = SavedGateway("https://home.example.ts.net/")
        val first = viewModel(listPrefs = store)
        first.bind(trailingSlash)
        first.setSource("telegram")
        first.setModel("model-a")
        runCurrent()

        // Same gateway with a trailing slash still restores its saved source and model.
        val reloaded = viewModel(listPrefs = store)
        reloaded.bind(trailingSlash)
        runCurrent()
        assertEquals("telegram", reloaded.state.value.source)
        assertEquals("model-a", reloaded.state.value.model)

        // Switching to another profile on the same gateway starts clean and keeps its own picks.
        reloaded.bind(trailingSlash, profile = "work")
        runCurrent()
        assertNull(reloaded.state.value.source)
        assertNull(reloaded.state.value.model)
        reloaded.setSource("cli")
        runCurrent()

        // Returning to the launch profile brings its picks back without leaking work's.
        reloaded.bind(trailingSlash, profile = null)
        runCurrent()
        assertEquals("telegram", reloaded.state.value.source)
        assertEquals("model-a", reloaded.state.value.model)

        reloaded.bind(trailingSlash, profile = "work")
        runCurrent()
        assertEquals("cli", reloaded.state.value.source)
        assertNull(reloaded.state.value.model)
    }

    @Test
    fun changingOnePartOfPrefsBeforeTheOtherRestoresDoesNotClobberSavedValues() = runTest(dispatcher) {
        val gate = CompletableDeferred<Unit>()
        val backing = InMemoryKeyValueStore()
        val seeded = ChatListPrefsStore(backing)
        seeded.edit {
            it.copy(
                sort = ChatSort.Title.name,
                filter = AttentionFilter.Pinned.name,
                pinsFirst = false,
                byGateway = mapOf(gateway.gatewayUrl.value to ChatListGatewayFilter(source = "telegram", model = "model-a")),
            )
        }
        val gated = object : dev.hermeskotlin.core.storage.KeyValueStore {
            override suspend fun get(key: String): String? {
                gate.await()
                return backing.get(key)
            }
            override suspend fun put(key: String, value: String) = backing.put(key, value)
            override suspend fun remove(key: String) = backing.remove(key)
        }
        val vm = viewModel(listPrefs = ChatListPrefsStore(gated))
        vm.bind(gateway)
        // User changes sort before the initial disk read resolves: must not wipe saved source/model.
        vm.setSort(ChatSort.Messages)
        gate.complete(Unit)
        runCurrent()

        assertEquals(ChatSort.Messages, vm.state.value.sort)
        assertEquals("telegram", vm.state.value.source)
        assertEquals("model-a", vm.state.value.model)

        // Fresh launch with a change to source before global prefs restore: must not wipe saved sort/pinsFirst.
        val gate2 = CompletableDeferred<Unit>()
        val gated2 = object : dev.hermeskotlin.core.storage.KeyValueStore {
            override suspend fun get(key: String): String? {
                gate2.await()
                return backing.get(key)
            }
            override suspend fun put(key: String, value: String) = backing.put(key, value)
            override suspend fun remove(key: String) = backing.remove(key)
        }
        val vm2 = viewModel(listPrefs = ChatListPrefsStore(gated2))
        vm2.bind(gateway)
        vm2.setSource("discord")
        gate2.complete(Unit)
        runCurrent()

        assertEquals(ChatSort.Messages, vm2.state.value.sort)
        assertEquals("discord", vm2.state.value.source)
    }

    @Test
    fun cronSourceAndHideScheduledStayMutuallyExclusive() = runTest(dispatcher) {
        val store = ChatListPrefsStore(InMemoryKeyValueStore())
        val vm = viewModel(listPrefs = store)
        vm.bind(gateway)
        vm.setHideScheduled(true)
        vm.setSource("cron")
        runCurrent()

        assertEquals("cron", vm.state.value.source)
        assertFalse(vm.state.value.hideScheduled)

        vm.setHideScheduled(true)
        runCurrent()
        assertNull(vm.state.value.source)
        assertTrue(vm.state.value.hideScheduled)

        // Picking cron before async restore resolves also clears saved hideScheduled on disk for the next launch.
        val gate = CompletableDeferred<Unit>()
        val backing = InMemoryKeyValueStore()
        ChatListPrefsStore(backing).edit { it.copy(hideScheduled = true) }
        val gated = object : dev.hermeskotlin.core.storage.KeyValueStore {
            override suspend fun get(key: String): String? {
                gate.await()
                return backing.get(key)
            }
            override suspend fun put(key: String, value: String) = backing.put(key, value)
            override suspend fun remove(key: String) = backing.remove(key)
        }
        val early = viewModel(listPrefs = ChatListPrefsStore(gated))
        early.bind(gateway)
        early.setSource("cron")
        gate.complete(Unit)
        runCurrent()
        assertEquals("cron", early.state.value.source)
        assertFalse(early.state.value.hideScheduled)

        val relaunched = viewModel(listPrefs = ChatListPrefsStore(backing))
        relaunched.bind(gateway)
        runCurrent()
        assertEquals("cron", relaunched.state.value.source)
        assertFalse(relaunched.state.value.hideScheduled)
    }

    @Test
    fun sharedReadTimeIgnoresSilentWakesButKeepsEarlierUnreadReplies() = runTest(dispatcher) {
        var activity = 1300
        var checks = 0
        val wake = """{"role":"user","display_kind":"hidden","content":"wake","timestamp":1210},
            {"role":"tool","content":"internal","timestamp":1220},
            {"role":"assistant","content":"[SILENT]","timestamp":1300}"""
        val vm = viewModel(
            socket = LiveGateway(emptyMap()),
            rowsNow = {
                """{"id":"a","last_active":$activity,"unread":true,"last_read_at":1200,"message_count":4}"""
            },
            history = {
                checks++
                val at = if (activity == 1300) 1100 else 1205
                """{"role":"assistant","content":"Hello","timestamp":$at},$wake"""
            },
        )
        vm.bind(gateway)
        vm.awaitLoaded()
        vm.setVisible(true)
        backgroundScope.launch { vm.statuses.collect {} }
        runCurrent()
        assertNull(vm.statuses.value["a"])
        assertEquals(1, checks)
        vm.refresh()
        runCurrent()
        assertEquals(1, checks)
        activity++
        vm.refresh()
        runCurrent()
        assertEquals(true, vm.statuses.value["a"]?.unread)
        assertEquals(2, checks)
    }

    @Test
    fun checksPastSilentPagesAndHonoursMarkUnread() = runTest(dispatcher) {
        val seen = SeenStore(InMemoryKeyValueStore()) { 0.0 }
        val offsets = mutableListOf<Int>()
        val vm = viewModel(
            seen = seen,
            rows = """{"id":"a","last_active":1400,"last_read_at":1200,"message_count":61}""",
            history = { offset ->
                offsets += offset
                if (offset == 0) List(60) { """{"role":"assistant","content":"NO_REPLY","timestamp":1300}""" }.joinToString()
                else """{"role":"assistant","content":"Read","timestamp":1200}"""
            },
        )
        vm.bind(gateway)
        vm.awaitLoaded()
        vm.setVisible(true)
        backgroundScope.launch { vm.statuses.collect {} }
        runCurrent()
        assertEquals(listOf(0, 60), offsets)
        assertNull(vm.statuses.value["a"])
        seen.markUnread(gateway.gatewayUrl, "a", 1200.0)
        runCurrent()
        assertEquals(true, vm.statuses.value["a"]?.unread)
        assertEquals(2, offsets.size)
    }

    @Test
    fun silentHistoryDoesNotCarryAcrossProfilesOrHideVisiblePrompts() = runTest(dispatcher) {
        var message = """{"role":"assistant","content":"NO_REPLY","timestamp":1300}"""
        val vm = viewModel(
            rows = """{"id":"a","last_active":1300,"last_read_at":1200}""",
            history = { message },
        )
        vm.bind(gateway)
        vm.awaitLoaded()
        vm.setVisible(true)
        backgroundScope.launch { vm.statuses.collect {} }
        runCurrent()
        assertNull(vm.statuses.value["a"])
        message = """{"role":"user","content":"Question","timestamp":1300}"""
        vm.bind(gateway, profile = "work")
        vm.awaitLoaded()
        runCurrent()
        assertEquals(true, vm.statuses.value["a"]?.unread)
    }

    @Test
    fun incompleteHistoryKeepsUnreadUntilTheNextSuccessfulRefresh() = runTest(dispatcher) {
        val read = """{"role":"assistant","content":"Read","timestamp":1200}"""
        val silent = """{"role":"assistant","content":"NO_REPLY","timestamp":1300}"""
        var page = "$read,$silent"
        val vm = viewModel(
            rows = """{"id":"a","last_active":1400,"last_read_at":1200,"message_count":3}""",
            history = { page },
        )
        vm.bind(gateway)
        vm.awaitLoaded()
        vm.setVisible(true)
        backgroundScope.launch { vm.statuses.collect {} }
        runCurrent()
        assertEquals(true, vm.statuses.value["a"]?.unread)
        page += """,{"role":"assistant","content":"","timestamp":1400}"""
        vm.refresh()
        runCurrent()
        assertNull(vm.statuses.value["a"])
    }

    @Test
    fun visibleCommentaryIsUnreadEvenWithoutFinalText() = runTest(dispatcher) {
        val vm = viewModel(
            rows = """{"id":"a","last_active":1300,"last_read_at":1200}""",
            history = { """{"role":"assistant","display_commentary":["Checking."],"timestamp":1300}""" },
        )
        vm.bind(gateway)
        vm.awaitLoaded()
        vm.setVisible(true)
        backgroundScope.launch { vm.statuses.collect {} }
        runCurrent()
        assertEquals(true, vm.statuses.value["a"]?.unread)
    }

    @Test
    fun withoutASharedWatermarkHeartbeatsDoNotShowNewReplyUntilAMessageArrives() = runTest(dispatcher) {
        val seen = SeenStore(InMemoryKeyValueStore()) { 1000.0 }
        var lastActive = 1200.0
        var messageCount = 6
        val vm = viewModel(
            seen = seen,
            socket = LiveGateway(emptyMap()),
            rowsNow = {
                """{"id":"a","title":"Alpha","source":"desktop","last_active":$lastActive,"message_count":$messageCount,"last_read_at":null}"""
            },
        )
        vm.bind(gateway)
        vm.awaitLoaded()
        vm.setVisible(true)
        backgroundScope.launch { vm.statuses.collect {} }

        // User reads the chat to its end while open, then leaves.
        seen.setCaughtUp(CaughtUp(gateway.gatewayUrl, null, "a"))
        runCurrent()
        seen.setCaughtUp(null)
        assertEquals(emptyMap(), vm.statuses.value)

        // Subagent heartbeat advances last_active while message_count stays 6: stays idle, no New reply.
        lastActive = 1260.0
        vm.refresh()
        vm.state.first { s -> s.sessions.firstOrNull { it.id == "a" }?.lastActive == 1260.0 }
        runCurrent()
        assertEquals(emptyMap(), vm.statuses.value)

        // A new message arrives (message_count rises to 7): RowStatus shows New reply.
        lastActive = 1320.0
        messageCount = 7
        vm.refresh()
        vm.state.first { s -> s.sessions.firstOrNull { it.id == "a" }?.messageCount == 7 }
        val status = vm.statuses.first { "a" in it }.getValue("a")
        assertEquals(RowStatus(unread = true), status)
        assertTrue(status.newReply)
    }

    @Test
    fun leavingAfterANewReplyBeforeTheListRefreshesDoesNotShowNewReply() = runTest(dispatcher) {
        val seen = SeenStore(InMemoryKeyValueStore()) { 1000.0 }
        var lastActive = 1200.0
        var messageCount = 6
        val vm = viewModel(
            seen = seen,
            socket = LiveGateway(emptyMap()),
            rowsNow = {
                """{"id":"a","title":"Alpha","source":"desktop","last_active":$lastActive,"message_count":$messageCount,"last_read_at":null}"""
            },
        )
        vm.bind(gateway)
        vm.awaitLoaded()
        vm.setVisible(true)
        backgroundScope.launch { vm.statuses.collect {} }

        // User reads a live reply at 1210.0 while the list still holds the pre-turn row (1200.0, 6).
        seen.markLooked(gateway.gatewayUrl, "a", 1210.0)
        seen.setCaughtUp(CaughtUp(gateway.gatewayUrl, null, "a"))
        runCurrent()

        // User leaves the chat before the debounced list refresh completes.
        seen.setCaughtUp(null)
        seen.markLooked(gateway.gatewayUrl, "a", 1210.0, read = false)
        runCurrent()

        // The list refresh arrives with the reply the user already read: must not show New reply.
        lastActive = 1210.0
        messageCount = 8
        vm.refresh()
        vm.state.first { s -> s.sessions.firstOrNull { it.id == "a" }?.messageCount == 8 }
        runCurrent()
        assertEquals(emptyMap(), vm.statuses.value)
    }

    @Test
    fun recentRequestsMinMessagesOneWhileArchivedDoesNotAndHidesCachedEmptyUntitledRows() = runTest(dispatcher) {
        val cache = OfflineCache(InMemoryOfflineDao(), PlainSealer, EmptyCoroutineContext) { 7_000L }
        cache.saveList(
            gateway.gatewayUrl,
            null,
            SessionListFilter.Recent,
            listOf(
                SessionSummary("orphan", messageCount = 0),
                SessionSummary("blank-orphan", title = "   ", preview = "", messageCount = 0),
                SessionSummary("titled-empty", title = "Plan", messageCount = 0),
                SessionSummary("preview-empty", preview = "Draft prompt", messageCount = 0),
                SessionSummary("pinned-empty", pinned = true, messageCount = 0),
                SessionSummary("compressed-empty", messageCount = 0, lineageIds = listOf("root", "compressed-empty")),
                SessionSummary("unknown-count"),
                SessionSummary("real", title = "Real chat", messageCount = 2),
            ),
        )
        val minMessages = mutableListOf<String?>()
        var offline = true
        val vm = viewModel(
            cache = cache,
            listFails = { offline },
            listMinMessages = minMessages,
            rows = """{"id":"orphan","message_count":0},{"id":"real","title":"Real chat","message_count":2}""",
            listPage = { archived, _, _ ->
                if (archived == "only") {
                    """{"sessions":[{"id":"archived-empty","archived":true,"message_count":0}],"total":1}"""
                } else {
                    """{"sessions":[{"id":"orphan","message_count":0},{"id":"real","title":"Real chat","message_count":2}],"total":2}"""
                }
            },
            searchRows = """{"id":"orphan","message_count":0}""",
        )

        // While offline, pre-upgrade cached empty untitled rows are filtered out of Recent.
        vm.bind(gateway)
        assertEquals(
            listOf("titled-empty", "preview-empty", "pinned-empty", "compressed-empty", "unknown-count", "real"),
            vm.state.value.sessions.map { it.id },
        )

        // Online Recent requests min_messages=1 and still hides empty untitled rows if returned.
        offline = false
        vm.refresh()
        assertEquals(listOf("real"), vm.state.value.sessions.map { it.id })

        // Archived omits min_messages and keeps archived empty rows visible.
        vm.setFilter(SessionListFilter.Archived)
        assertEquals(listOf("archived-empty"), vm.state.value.sessions.map { it.id })
        assertEquals(listOf("1", "1", null), minMessages)

        // Search keeps 0-message untitled rows reachable.
        vm.query.edit { append("orphan") }
        Snapshot.sendApplyNotifications()
        advanceTimeBy(350)
        runCurrent()
        assertEquals(listOf("orphan"), vm.state.value.searchResults?.map { it.id })
    }

    @Test
    fun cachedRecentWithOnlyEmptyUntitledRowsStaysLoadingThenShowsErrorOffline() = runTest(dispatcher) {
        val cache = OfflineCache(InMemoryOfflineDao(), PlainSealer, EmptyCoroutineContext) { 7_000L }
        cache.saveList(
            gateway.gatewayUrl,
            null,
            SessionListFilter.Recent,
            listOf(SessionSummary("orphan", messageCount = 0)),
        )
        val gate = CompletableDeferred<Unit>()
        val vm = viewModel(
            cache = cache,
            listStatus = HttpStatusCode.InternalServerError,
            beforeList = { gate.await() },
        )

        vm.bind(gateway)
        runCurrent()
        assertTrue(vm.state.value.loading)
        assertEquals(emptyList(), vm.state.value.sessions)
        assertNull(vm.state.value.savedCopyAt)

        gate.complete(Unit)
        runCurrent()
        assertFalse(vm.state.value.loading)
        assertEquals(emptyList(), vm.state.value.sessions)
        assertNull(vm.state.value.savedCopyAt)
        assertNotNull(vm.state.value.error)
    }
}
