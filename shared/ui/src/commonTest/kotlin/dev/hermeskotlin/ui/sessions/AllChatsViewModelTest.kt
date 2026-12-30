package dev.hermeskotlin.ui.sessions

import androidx.compose.runtime.snapshots.Snapshot
import androidx.lifecycle.ViewModelStore
import dev.hermeskotlin.core.auth.AuthApi
import dev.hermeskotlin.core.auth.PersistentCookiesStorage
import dev.hermeskotlin.core.cache.InMemoryOfflineDao
import dev.hermeskotlin.core.cache.OfflineCache
import dev.hermeskotlin.core.cache.OfflineDao
import dev.hermeskotlin.core.cache.PlainSealer
import dev.hermeskotlin.core.cache.SavedListRow
import dev.hermeskotlin.core.chat.AttentionTracker
import dev.hermeskotlin.core.chat.ChatHost
import dev.hermeskotlin.core.chat.DraftStore
import dev.hermeskotlin.core.chat.LastChatStore
import dev.hermeskotlin.core.connection.ConnectionState
import dev.hermeskotlin.core.connection.GatewayConnection
import dev.hermeskotlin.core.gateway.SavedGateway
import dev.hermeskotlin.core.network.createHttpClient
import dev.hermeskotlin.core.profiles.ProfilesApi
import dev.hermeskotlin.core.projects.ProjectsApi
import dev.hermeskotlin.core.rpc.RpcTransport
import dev.hermeskotlin.core.bots.Bot
import dev.hermeskotlin.core.sessions.ActiveSessions
import dev.hermeskotlin.core.sessions.ChatListPrefsStore
import dev.hermeskotlin.core.sessions.SeenStore
import dev.hermeskotlin.core.sessions.SessionListFilter
import dev.hermeskotlin.core.sessions.SessionSummary
import dev.hermeskotlin.core.sessions.SessionsApi
import dev.hermeskotlin.core.storage.InMemoryKeyValueStore
import dev.hermeskotlin.core.threads.ThreadsApi
import dev.hermeskotlin.core.threads.ThreadsRepository
import dev.hermeskotlin.ui.bots.BotsUiState
import dev.hermeskotlin.ui.chat.BotIdentity
import dev.hermeskotlin.ui.chat.ChatTarget
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockEngineConfig
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Instant
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.filter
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

@OptIn(ExperimentalCoroutinesApi::class)
class AllChatsViewModelTest {

    private val dispatcher = UnconfinedTestDispatcher()
    private val gateway = SavedGateway("https://hermes.example.ts.net")

    @BeforeTest fun setUp() = Dispatchers.setMain(dispatcher)
    @AfterTest fun tearDown() = Dispatchers.resetMain()

    /** A chat; [readAt] is how far it was read, and [silent] that all since is a wake with nothing to say. */
    private data class Row(
        val id: String,
        val activeAt: Double,
        val pinned: Boolean = false,
        val source: String = "desktop",
        val readAt: Double? = null,
        val silent: Boolean = false,
        /** Started by another chat, which the gateway lists only where its config says so. */
        val delegated: Boolean = false,
    )

    /** A read of a list: whose (null: nobody's in particular), only which sources, and from which row on. */
    private data class Read(val profile: String?, val sources: String? = null, val offset: Int = 0)

    /** A gateway with a list of rows per profile, which says when they change. */
    private inner class Gateway {
        val rows = mutableMapOf<String, List<Row>>()
        val failing = mutableSetOf<String>()
        val reads = mutableListOf<Read>()
        val searches = mutableListOf<Pair<String?, String>>()

        /** The profile it was launched as: whose chats a call is about that names none. */
        var runsAs = "default"

        /** It answers when asked which profile that is. */
        var saysRunsAs = true

        /** `sessions.show_subagents` in its config. */
        var showsSubagents = false

        /** The chats whose messages were read, to see whether what is new in them is a reply. */
        val opened = mutableListOf<String>()

        /** The profiles it was asked to tell of changes in, by a call that names them. */
        val watched = mutableListOf<String>()

        /** Lists are sent only once this is there, with the rows there were when they were asked for. */
        var sends: CompletableDeferred<Unit>? = null

        /** Each session patched, with its profile and what was sent. */
        val patches = mutableListOf<Triple<String, String?, String>>()

        private var socket = Socket(watched)

        /** A new connection's socket, over which it says what changes from then on. */
        suspend fun connect(): RpcTransport {
            delay(ANSWERS_AFTER_MS)
            return Socket(watched).also { socket = it }
        }

        fun saysChanged(vararg profiles: String) {
            val payload = if (profiles.isEmpty()) "{}" else """{"profiles":[${profiles.joinToString(",") { "\"$it\"" }}]}"""
            socket.inbound.trySend("""{"jsonrpc":"2.0","method":"event","params":{"type":"sessions.changed","payload":$payload}}""")
        }

        suspend fun hangsUp() = socket.close(1000, "gone")

        val engine = MockEngine(
            MockEngineConfig().apply {
                dispatcher = this@AllChatsViewModelTest.dispatcher
                addHandler { request ->
                    delay(ANSWERS_AFTER_MS)
                    val query = request.url.parameters
                    val json = headersOf(HttpHeaders.ContentType, "application/json")
                    val path = request.url.encodedPath
                    when {
                        path == "/api/auth/ws-ticket" -> respond("""{"ticket":"T","ttl_seconds":30}""", HttpStatusCode.OK, json)
                        path == "/api/profiles/active" ->
                            if (saysRunsAs) respond("""{"active":"$runsAs","current":"$runsAs"}""", HttpStatusCode.OK, json)
                            else respond("""{"detail":"Busy"}""", HttpStatusCode.ServiceUnavailable, json)
                        path == "/api/sessions" -> {
                            val profile = query["profile"]
                            val offset = query["offset"]!!.toInt()
                            reads += Read(profile, query["sources"], offset)
                            if ((profile ?: runsAs) in failing) return@addHandler respond("""{"detail":"Store is busy"}""", HttpStatusCode.InternalServerError, json)
                            val only = query["sources"]?.split(",")
                            val without = query["exclude_sources"]?.split(",").orEmpty()
                            // With its config set to show them, it takes `subagent` out of what a list leaves out, so that
                            // the delegated ones of that source come too. One asking for the source alone never gets them.
                            val withDelegated = showsSubagents && "subagent" in without
                            val all = rows[profile ?: runsAs].orEmpty()
                                .filter { (only == null || it.source in only) && (it.source !in without || withDelegated && it.source == "subagent") }
                                .filter { !it.delegated || withDelegated }
                                .sortedByDescending { it.activeAt }
                            val page = all.drop(offset).take(query["limit"]!!.toInt())
                            // The pinned chats past the page come with it, as the gateway sends them.
                            val sent = page + all.filter { it.pinned && it !in page }
                            sends?.await()
                            respond("""{"sessions":[${sent.joinToString(",", transform = ::json)}],"total":${all.size}}""", HttpStatusCode.OK, json)
                        }
                        path == "/api/sessions/search" -> {
                            searches += query["profile"] to query["q"]!!
                            val found = rows[query["profile"] ?: runsAs].orEmpty().filter { query["q"]!! in it.id }
                            respond("""{"results":[${found.joinToString(",", transform = ::json)}]}""", HttpStatusCode.OK, json)
                        }
                        path.endsWith("/messages") -> {
                            val row = rows[query["profile"] ?: runsAs].orEmpty().first { it.id == path.split('/')[3] }
                            opened += row.id
                            val said = if (row.silent) "[SILENT]" else "Hello"
                            respond(
                                """{"session_id":"${row.id}","messages":[{"role":"assistant","content":"Read","timestamp":${row.readAt}},""" +
                                    """{"role":"assistant","content":"$said","timestamp":${row.activeAt}}]}""",
                                HttpStatusCode.OK, json,
                            )
                        }
                        path.endsWith("/mutation-snapshot") -> respond("""{"detail":"Not Found"}""", HttpStatusCode.NotFound, json)
                        request.method == HttpMethod.Patch -> {
                            val body = request.body.toByteArray().decodeToString()
                            val profile = Json.parseToJsonElement(body).jsonObject["profile"]?.toString()?.trim('"')
                            patches += Triple(path.substringAfterLast('/'), profile, body)
                            respond("{}", HttpStatusCode.OK, json)
                        }
                        request.method == HttpMethod.Delete -> {
                            val whose = query["profile"] ?: runsAs
                            rows[whose] = rows[whose].orEmpty().filter { it.id != path.substringAfterLast('/') }
                            respond("{}", HttpStatusCode.OK, json)
                        }
                        else -> respond("""{"detail":"Not Found"}""", HttpStatusCode.NotFound, json)
                    }
                }
            },
        )

        private fun json(row: Row) =
            """{"id":"${row.id}","title":"${row.id}","last_active":${row.activeAt},"pinned":${row.pinned},"source":"${row.source}","message_count":2${row.readAt?.let { ""","last_read_at":$it""" }.orEmpty()}}"""
    }

    /** Answers every call with nothing. */
    private class Socket(private val watched: MutableList<String>) : RpcTransport {
        val inbound = Channel<String>(Channel.UNLIMITED).apply {
            trySend("""{"jsonrpc":"2.0","method":"event","params":{"type":"gateway.ready","payload":{}}}""")
        }
        override val incoming: Flow<String> = inbound.receiveAsFlow()
        override suspend fun send(text: String) {
            val call = Json.parseToJsonElement(text).jsonObject
            val id = call["id"] ?: return
            if (call["method"]?.jsonPrimitive?.content == "projects.list") watched += call["params"]!!.jsonObject["profile"]!!.jsonPrimitive.content
            inbound.send("""{"jsonrpc":"2.0","id":$id,"result":{}}""")
        }
        override suspend fun close(code: Short, reason: String) {
            inbound.close()
        }
    }

    private val fake = Gateway()
    private val keys = InMemoryKeyValueStore()
    private val saved = InMemoryOfflineDao()

    /** How long it takes to find what is saved of a profile, by its name. */
    private val savedAfterMs = mutableMapOf<String, Long>()
    private val cache = OfflineCache(
        object : OfflineDao by saved {
            override suspend fun list(gateway: String, profile: String, filter: String): List<SavedListRow> {
                savedAfterMs[profile]?.let { delay(it) }
                return saved.list(gateway, profile, filter)
            }
        },
        PlainSealer, EmptyCoroutineContext,
    ) { 7_000L }
    private val seen = SeenStore(InMemoryKeyValueStore()) { NOW }
    private lateinit var connection: GatewayConnection
    private lateinit var attention: AttentionTracker

    /** The sidebar's list of one profile. */
    private lateinit var ofOne: SessionsViewModel

    // The connection's retries and the polls run in the test's background scope, so they stop with the test.
    private fun TestScope.viewModel(): AllChatsViewModel {
        val cookies = PersistentCookiesStorage(InMemoryKeyValueStore())
        val client = createHttpClient(fake.engine, cookies)
        val auth = AuthApi(client, cookies)
        val scope = backgroundScope
        connection = GatewayConnection(auth, { _, _ -> fake.connect() }, scope)
        connection.start(gateway.gatewayUrl)
        val active = ActiveSessions(connection, scope)
        attention = AttentionTracker(connection, ChatHost(connection, SessionsApi(client), scope), active, scope)
        fun list(part: ListPart? = null) = SessionsViewModel(
            SessionsApi(client), auth, connection, LastChatStore(InMemoryKeyValueStore()), ProfilesApi(client), attention, seen,
            DraftStore(InMemoryKeyValueStore()), ProjectsApi(connection, client),
            ThreadsRepository(ThreadsApi(connection), SessionsApi(client), ProfilesApi(client)), cache, part = part,
        )
        ofOne = list()
        val vm = AllChatsViewModel(connection, ChatListPrefsStore(keys), ProfilesApi(client), active) { part -> list(part) }
        vm.clock = object : Clock { override fun now() = Instant.fromEpochSeconds(NOW.toLong()) }
        // It keeps reading for as long as it is open, so it ends with the test too.
        val store = ViewModelStore().apply { put("all", vm); put("one", ofOne) }
        scope.launch { awaitCancellation() }.invokeOnCompletion { store.clear() }
        return vm
    }

    /** The gateway's three bots as the Bots tab has them, the [hidden] ones apart. */
    private fun bots(vararg hidden: String = arrayOf("lab"), of: SavedGateway = gateway, names: List<String> = listOf("default", "research", "lab")): BotsUiState {
        val (out, shown) = names.partition { it in hidden }
        val hide = Json.parseToJsonElement("""{"hermes-bots":{"hidden":true}}""").jsonObject
        return BotsUiState(of.gatewayUrl, bots = shown.map { Bot(it, isDefault = it == "default") }, hidden = out.map { Bot(it, uiMeta = hide) })
    }

    /** The list of all profiles, open: the launch profile and research, with lab hidden. */
    private fun TestScope.opened(vm: AllChatsViewModel = viewModel(), shown: Boolean = true): AllChatsViewModel {
        backgroundScope.launch { vm.state.collect {} }
        backgroundScope.launch { vm.undoing.collect {} }
        vm.bind(gateway)
        vm.setProfiles(bots())
        vm.setOn(true)
        vm.setVisible(shown)
        settle()
        return vm
    }

    /** Lets what was just asked for be answered. */
    private fun TestScope.settle() = advanceTimeBy(ANSWERS_AFTER_MS * 5)

    private val AllChatsViewModel.rows get() = state.value.chats.map { it.owner.profile.name to it.session.id }

    private fun AllChatsViewModel.profile(name: String) = state.value.profiles.single { it.name == name }

    /** [count] chats a minute apart, the newest at [from]. */
    private fun chats(prefix: String, count: Int, from: Double) = (0 until count).map { Row("$prefix$it", from - it * 60) }

    @Test
    fun everyProfileThatIsntHiddenIsReadOnceAndListedTogether() = runTest(dispatcher) {
        fake.rows["default"] = listOf(Row("a", NOW - 10), Row("c", NOW - 30))
        fake.rows["research"] = listOf(Row("b", NOW - 20))
        fake.rows["lab"] = listOf(Row("x", NOW))

        val vm = opened()

        assertEquals(listOf("default" to "a", "research" to "b", "default" to "c"), vm.rows)
        assertEquals(listOf(Read("default"), Read("research")), fake.reads)
        assertFalse(vm.state.value.loading)
    }

    @Test
    fun withOneProfileThereIsNoListOfAll() = runTest(dispatcher) {
        val vm = viewModel()
        backgroundScope.launch { vm.state.collect {} }
        vm.bind(gateway)
        vm.setProfiles(bots(names = listOf("default")))
        vm.setOn(true)
        assertFalse(vm.state.value.on)
        assertTrue(fake.reads.isEmpty())

        // It stays the user's choice, for when there are more again.
        assertTrue(vm.state.value.chosen)
        vm.setProfiles(bots())
        assertTrue(vm.state.value.on)
    }

    @Test
    fun aProfileThatCantBeReadIsNamedAndTheOthersShow() = runTest(dispatcher) {
        fake.rows["default"] = listOf(Row("a", NOW - 10))
        fake.failing += "research"

        val vm = opened()

        assertEquals(listOf("default" to "a"), vm.rows)
        assertEquals(listOf("research"), vm.state.value.unreadable)

        // Once it answers, its chats join and the notice goes.
        fake.failing.clear()
        fake.rows["research"] = listOf(Row("b", NOW - 5))
        vm.refresh()
        settle()
        assertEquals(listOf("research" to "b", "default" to "a"), vm.rows)
        assertTrue(vm.state.value.unreadable.isEmpty())
    }

    @Test
    fun withNoProfileInReachTheSavedChatsShowAsSuch() = runTest(dispatcher) {
        cache.saveList(gateway.gatewayUrl, "default", SessionListFilter.Chats, listOf(SessionSummary("saved", title = "saved", lastActive = NOW - 50, messageCount = 2)))
        fake.rows["default"] = listOf(Row("a", NOW - 10))
        fake.failing += listOf("default", "research")
        val vm = opened()

        assertEquals(listOf("default" to "saved"), vm.rows)
        assertEquals(7_000L, vm.state.value.savedCopyAt)
        assertNull(vm.state.value.error)
        // It's the gateway that can't be reached, so no profile is singled out, and how many chats there are isn't known.
        assertTrue(vm.state.value.unreadable.isEmpty())
        assertEquals(setOf("default", "research"), vm.state.value.partlyRead)

        fake.failing.clear()
        vm.refresh()
        settle()
        assertEquals(listOf("default" to "a"), vm.rows)
        assertNull(vm.state.value.savedCopyAt)
        assertTrue(vm.state.value.partlyRead.isEmpty())
    }

    @Test
    fun withNothingSavedEitherTheListSaysWhatWentWrong() = runTest(dispatcher) {
        fake.failing += listOf("default", "research")
        val vm = opened()
        assertNotNull(vm.state.value.error)
        assertFalse(vm.state.value.loading)
        assertNull(vm.state.value.savedCopyAt)
    }

    @Test
    fun onlyTheProfileThatChangedIsReadAgain() = runTest(dispatcher) {
        fake.rows["research"] = listOf(Row("b", NOW - 20))
        val vm = opened()
        fake.reads.clear()

        fake.rows["research"] = listOf(Row("b", NOW - 20), Row("new", NOW))
        fake.saysChanged("research")
        fake.saysChanged("research")
        advanceTimeBy(1_000)

        assertEquals(listOf(Read("research")), fake.reads)
        assertEquals(listOf("research" to "new", "research" to "b"), vm.rows)
    }

    @Test
    fun aChangeThatDoesntSayWhereReadsEveryProfileButNotAgainAndAgain() = runTest(dispatcher) {
        opened()
        fake.reads.clear()

        repeat(5) {
            fake.saysChanged()
            advanceTimeBy(1_000)
        }
        assertEquals(0, fake.reads.size)
        advanceTimeBy(6_000)
        assertEquals(listOf(Read("default"), Read("research")), fake.reads)

        // A profile this app doesn't know by that name may be one it does.
        fake.saysChanged("somewhere")
        advanceTimeBy(11_000)
        assertEquals(4, fake.reads.size)
    }

    @Test
    fun afterTheLinkWasDownEveryProfileIsReadAgain() = runTest(dispatcher) {
        opened()
        advanceTimeBy(30_000)
        fake.reads.clear()

        fake.hangsUp()
        advanceTimeBy(30_000)

        assertEquals(listOf(Read("default"), Read("research")), fake.reads)
    }

    @Test
    fun leftOnTheListIsReadAtLaunchSoItDoesntChangeAsItOpens() = runTest(dispatcher) {
        fake.rows["default"] = listOf(Row("a", NOW - 10))
        val vm = opened(shown = false)
        assertEquals(listOf("default" to "a"), vm.rows)
        assertEquals(listOf(Read("default"), Read("research")), fake.reads)

        // Once more for what may have changed before it was connected to, and that is that.
        fake.reads.clear()
        advanceTimeBy(60_000)
        assertEquals(listOf(Read("default"), Read("research")), fake.reads)
    }

    @Test
    fun aReplyCountsAsNewWhileItIsBeingChecked() = runTest(dispatcher) {
        fake.rows["default"] = listOf(Row("a", NOW - 10, readAt = NOW - 50), Row("b", NOW - 20))
        fake.rows["research"] = listOf(Row("c", NOW - 30, readAt = NOW - 50), Row("wake", NOW - 40, readAt = NOW - 50, silent = true))
        val vm = opened(shown = false)
        fun newReplies() = vm.state.value.chats.filter { it.status?.newReply == true }.map { it.session.id }

        // Their rows are where they belong before the list opens, rather than moving there after, one by one.
        assertEquals(listOf("a", "c", "wake"), newReplies())
        assertTrue(fake.opened.isEmpty())
        vm.setVisible(true)
        advanceTimeBy(1)
        assertEquals(listOf("a", "c", "wake"), newReplies())

        settle()
        assertEquals(listOf("a", "c"), newReplies())
    }

    @Test
    fun whatIsSavedOfTheProfilesShowsAllAtOnce() = runTest(dispatcher) {
        for ((profile, id) in listOf("default" to "a", "research" to "b")) {
            val saved = SessionSummary(id, title = id, lastActive = NOW - 50, messageCount = 2)
            cache.saveList(gateway.gatewayUrl, profile, SessionListFilter.Chats, listOf(saved))
        }
        savedAfterMs["default"] = 5
        val vm = viewModel()
        val seen = mutableListOf<Any>()
        backgroundScope.launch {
            vm.state.filter { it.on }.collect { state -> seen += if (state.loading) "loading" else state.chats.map { it.session.id } }
        }
        opened(vm)

        // One profile's first, the other's would push in between them a moment later.
        assertEquals(listOf("loading", listOf("a", "b")), seen.distinct().take(2))
    }

    @Test
    fun withTheListAwayWhatChangesIsReadNowAndThenSoItOpensOnTheChatsAsTheyAre() = runTest(dispatcher) {
        fake.rows["default"] = listOf(Row("a", NOW - 10))
        fake.rows["research"] = listOf(Row("pinned", NOW - 20, pinned = true))
        val vm = opened()
        advanceTimeBy(20_000)
        fake.reads.clear()
        vm.setVisible(false)
        settle()
        assertTrue(fake.reads.isEmpty())

        // An agent at work changes its chat all the time.
        fake.rows["research"] = listOf(Row("pinned", NOW - 5, pinned = true))
        repeat(9) {
            fake.saysChanged("research")
            advanceTimeBy(1_000)
        }
        assertTrue(fake.reads.isEmpty())
        advanceTimeBy(2_000)
        assertEquals(listOf(Read("research")), fake.reads)

        // It opens on what came of that, in order already, before it is read once more.
        assertEquals(listOf("research" to "pinned", "default" to "a"), vm.rows)
        vm.setVisible(true)
        assertEquals(listOf("research" to "pinned", "default" to "a"), vm.rows)
        settle()
        assertEquals(listOf(Read("research"), Read("default"), Read("research")), fake.reads)
    }

    @Test
    fun onEveryConnectionTheGatewayIsAskedToTellOfChangesInEachProfile() = runTest(dispatcher) {
        val vm = opened(shown = false)
        assertEquals(listOf("default", "research"), fake.watched)
        vm.setProfiles(bots(hidden = emptyArray()))
        settle()
        assertEquals(listOf("default", "research", "lab"), fake.watched)

        // It may have been started again, and then it no longer knows.
        fake.watched.clear()
        fake.hangsUp()
        advanceTimeBy(30_000)
        assertEquals(listOf("default", "lab", "research"), fake.watched.sorted())

        // Not while nobody uses the app, nor with one profile in the sidebar.
        fake.watched.clear()
        connection.setIdle(true)
        fake.hangsUp()
        advanceTimeBy(30_000)
        assertEquals(emptyList(), fake.watched)
        vm.setOn(false)
        connection.setIdle(false)
        advanceTimeBy(30_000)
        assertEquals(emptyList(), fake.watched)
    }

    @Test
    fun everyProfileIsReadAsTheAppIsTakenUpAgainAndNoneWhileNobodyUsesIt() = runTest(dispatcher) {
        val vm = opened(shown = false)
        connection.setIdle(true)
        advanceTimeBy(20_000)
        fake.reads.clear()
        fake.rows["default"] = listOf(Row("new", NOW))
        fake.saysChanged("default")
        advanceTimeBy(60_000)
        assertTrue(fake.reads.isEmpty())

        connection.setIdle(false)
        settle()
        assertEquals(listOf(Read("default"), Read("research")), fake.reads)
        assertEquals(listOf("default" to "new"), vm.rows)

        // That change is in what was read, so it isn't read for again.
        advanceTimeBy(60_000)
        assertEquals(2, fake.reads.size)
    }

    @Test
    fun whatChangesWhileAProfileIsStillBeingReadIsReadAgain() = runTest(dispatcher) {
        fake.rows["default"] = listOf(Row("before", NOW - 10))
        val vm = opened(shown = false)
        advanceTimeBy(20_000)
        connection.setIdle(true)
        settle()
        val sends = CompletableDeferred<Unit>()
        fake.sends = sends
        connection.setIdle(false)
        settle()

        fake.rows["default"] = listOf(Row("after", NOW - 5))
        fake.saysChanged("default")
        settle()
        vm.setVisible(true)
        settle()
        fake.sends = null
        sends.complete(Unit)
        advanceTimeBy(1_000)
        assertEquals(listOf("default" to "after"), vm.rows)
    }

    @Test
    fun aProfileThatCantBeReadAnyMoreIsNamedAndTriedAgain() = runTest(dispatcher) {
        fake.rows["default"] = listOf(Row("a", NOW - 10))
        fake.rows["research"] = listOf(Row("b", NOW - 20))
        val vm = opened()
        vm.setVisible(false)
        advanceTimeBy(20_000)

        fake.failing += "research"
        fake.rows["research"] = listOf(Row("c", NOW - 5))
        vm.setVisible(true)
        settle()
        assertEquals(listOf("default" to "a", "research" to "b"), vm.rows)
        assertEquals(listOf("research"), vm.state.value.unreadable)

        // Nobody has to ask for it.
        advanceTimeBy(20_000)
        assertEquals(listOf("research"), vm.state.value.unreadable)
        fake.failing.clear()
        advanceTimeBy(6_000)
        assertEquals(listOf("research" to "c", "default" to "a"), vm.rows)
        assertEquals(emptyList(), vm.state.value.unreadable)
        fake.reads.clear()
        advanceTimeBy(60_000)
        assertTrue(fake.reads.isEmpty())
    }

    @Test
    fun whenNoProfileCanBeReadAnyMoreItIsTheGatewayThatIsNamed() = runTest(dispatcher) {
        fake.rows["default"] = listOf(Row("a", NOW - 10))
        val vm = opened()
        fake.failing += listOf("default", "research")
        vm.setVisible(false)
        vm.setVisible(true)
        settle()
        assertEquals(listOf("default" to "a"), vm.rows)
        assertEquals(listOf(gateway.label), vm.state.value.unreadable)
    }

    @Test
    fun aReadThatFailedWithTheListAwayIsNotWorthAWordOnceItOpens() = runTest(dispatcher) {
        val vm = opened(shown = false)
        advanceTimeBy(20_000)
        val named = mutableSetOf<List<String>>()
        backgroundScope.launch { vm.state.collect { named += it.unreadable } }
        fake.failing += "research"
        fake.saysChanged("research")
        advanceTimeBy(20_000)

        fake.failing.clear()
        vm.setVisible(true)
        settle()
        assertEquals(setOf(emptyList()), named)
    }

    @Test
    fun aReadThatFailedWithTheListAwayIsTriedAgainSoItOpensOnTheChatsAsTheyAre() = runTest(dispatcher) {
        fake.rows["research"] = listOf(Row("before", NOW - 20))
        val vm = opened(shown = false)
        advanceTimeBy(20_000)
        fake.failing += "research"
        fake.rows["research"] = listOf(Row("after", NOW - 5))
        fake.saysChanged("research")
        advanceTimeBy(11_000)
        fake.failing.clear()
        fake.reads.clear()
        advanceTimeBy(11_000)
        assertEquals(listOf(Read("research")), fake.reads)
        assertEquals(listOf("research" to "after"), vm.rows)

        // Once it came through that is that.
        advanceTimeBy(60_000)
        assertEquals(1, fake.reads.size)
    }

    @Test
    fun anOldPinnedChatUnpinnedElsewhereIsNotPinnedHereAnyLonger() = runTest(dispatcher) {
        val old = Row("old", NOW - 20 * DAY, pinned = true)
        fake.rows["default"] = chats("h", 70, from = NOW) + old
        val vm = opened()
        assertEquals(listOf("old"), vm.state.value.chats.filter { it.session.pinned }.map { it.session.id })

        fake.rows["default"] = chats("h", 70, from = NOW) + old.copy(pinned = false)
        fake.saysChanged("default")
        advanceTimeBy(1_000)
        assertEquals(emptyList(), vm.state.value.chats.filter { it.session.pinned }.map { it.session.id })
    }

    @Test
    fun archivingChangesTheChatInItsOwnProfileAndCanBeUndone() = runTest(dispatcher) {
        // An imported profile keeps its chats' ids.
        fake.rows["default"] = listOf(Row("same", NOW - 10))
        fake.rows["research"] = listOf(Row("same", NOW - 20))
        val vm = opened()
        val theirs = vm.state.value.chats.single { it.owner.profile.name == "research" }

        assertNotNull(vm.listOf(theirs)).toggleArchived(theirs.session)
        settle()

        assertEquals(listOf("default" to "same"), vm.rows)
        assertEquals(listOf("same" to "research"), fake.patches.map { it.first to it.second })
        val undoing = assertNotNull(vm.undoing.value)
        undoing.undoArchive(assertNotNull(undoing.state.value.undo))
        settle()
        assertEquals(listOf("default" to "same", "research" to "same"), vm.rows)
        assertEquals(listOf("research", "research"), fake.patches.map { it.second })
    }

    @Test
    fun whoeverTheGatewayRunsAsAChangeIsMadeInTheProfileTheRowIsOf() = runTest(dispatcher) {
        // An imported profile keeps its chats' ids.
        fake.rows["default"] = listOf(Row("same", NOW - 10))
        fake.rows["research"] = listOf(Row("same", NOW - 20))
        opened()

        // The next launch. Meanwhile the gateway was started again, as the other profile, and hasn't said so yet.
        fake.runsAs = "research"
        val vm = viewModel()
        vm.bind(gateway)
        val row = vm.state.value.chats.single { it.owner.profile.name == "default" }
        assertNotNull(vm.listOf(row)).delete(row.session)
        settle()

        assertEquals(emptyList(), fake.rows["default"])
        assertEquals(1, fake.rows["research"]?.size)
        assertEquals(setOf<String?>("default", "research"), fake.reads.map { it.profile }.toSet())
    }

    @Test
    fun aGatewayThatDoesntSayWhoItRunsAsIsToldWhoseChatIsMeant() = runTest(dispatcher) {
        fake.rows["default"] = listOf(Row("same", NOW - 10))
        fake.rows["research"] = listOf(Row("same", NOW - 20))
        fake.runsAs = "research"
        fake.saysRunsAs = false
        val vm = opened()

        val row = vm.state.value.chats.single { it.owner.profile.name == "default" }
        assertEquals("default", vm.opening("default").profile)
        assertNotNull(vm.listOf(row)).delete(row.session)
        settle()

        assertEquals(emptyList(), fake.rows["default"])
        assertEquals(1, fake.rows["research"]?.size)
    }

    @Test
    fun aNewChatFromTheListIsOfAProfileInItByNameWhoeverTheGatewayRunsAs() = runTest(dispatcher) {
        opened()

        // The next launch. Meanwhile the gateway was started again, as the other profile, and doesn't say so.
        fake.runsAs = "research"
        fake.saysRunsAs = false
        val vm = viewModel()
        backgroundScope.launch { vm.state.collect {} }
        vm.bind(gateway)
        settle()
        /** What New chat opens with [inUse] in use, by its name and the one its draft is kept under. */
        fun new(inUse: String?, launch: String? = null) = vm.newChat(inUse, launch)?.let { it.profile to it.keptIn }
        fun only(profile: String) {
            vm.pick(null)
            vm.pick(vm.profile(profile))
        }
        assertEquals("default" to null, new(null))
        // Nor is it of the one the gateway runs as, once that has said so: the launch profile's chats are kept under no name.
        assertEquals("default" to null, new(null, launch = "research"))
        assertEquals("research" to "research", new("research"))
        // The one that is hidden isn't in the list, so it is of another.
        assertEquals("default" to null, new("lab"))
        only("default")
        assertEquals("default" to null, new(null))
        assertEquals("default" to null, new("research"))
        only("research")
        assertEquals("research" to "research", new(null))
        assertEquals("research" to "research", new(null, launch = "research"))
    }

    /** Runs until the gateway is in reach, or out of it, and no further. */
    private fun TestScope.untilLinked(up: Boolean = true) {
        while (connection.state.value is ConnectionState.Connected != up) advanceTimeBy(1)
    }

    /** What tapping the chat "same" of [profile] opens. */
    private fun AllChatsViewModel.opening(profile: String): ChatTarget =
        target(gateway, profile(profile), "same", "Same")

    @Test
    fun aChatGoesByItsProfilesNameAndKeepsItsDraftWhoeverTheGatewayRunsAs() = runTest(dispatcher) {
        fun check(vm: AllChatsViewModel) {
            assertEquals("default" to "research", vm.opening("default").profile to vm.opening("research").profile)
            // What is kept of the launch profile's chats goes by no name, as where they are opened from the list of one profile.
            assertEquals(null to "research", vm.opening("default").keptIn to vm.opening("research").keptIn)
        }
        val vm = opened()
        check(vm)

        // The link goes, and the gateway comes back as the other profile.
        fake.runsAs = "research"
        fake.hangsUp()
        untilLinked(false)
        untilLinked()
        settle()
        check(vm)

        // So it is on the next launch, before the gateway says anything and after.
        val next = viewModel()
        next.bind(gateway)
        check(next)
        next.setVisible(true)
        settle()
        check(next)
    }

    @Test
    fun theOpenChatIsChangedInTheListOfItsProfile() = runTest(dispatcher) {
        for ((n, profile) in listOf("default", "research", "lab").withIndex()) fake.rows[profile] = listOf(Row("same", NOW - n))
        val vm = opened()
        vm.setProfiles(bots("nobody"))
        settle()
        val (home, research) = vm.state.value.chats.map { vm.listOf(it)!! }
        fun listOf(chat: ChatTarget, listed: String? = null) = vm.chatLists.value.listOf(chat, ofOne, ListBinding(gateway, listed))
        assertSame(home, listOf(vm.opening("default")))
        assertSame(research, listOf(vm.opening("research")))
        // One that goes by no name is of whoever the gateway runs as by now, which only the list of one profile keeps up with.
        assertSame(ofOne, listOf(ChatTarget(gateway, "same", "Same")))
        // One of a profile that isn't listed here is changed there as well when that list is of its profile, and else nowhere.
        vm.setProfiles(bots("research"))
        assertSame(ofOne, listOf(vm.opening("research"), listed = "research"))
        assertNull(listOf(vm.opening("research")))
        assertNull(listOf(vm.opening("research"), listed = "lab"))
    }

    @Test
    fun aBotsRecentChatIsDeletedInTheBotsProfile() = runTest(dispatcher) {
        for (hidden in listOf(true, false)) {
            fake.rows["default"] = listOf(Row("same", NOW - 10))
            fake.rows["research"] = listOf(Row("same", NOW - 20))
            // It opens from the Bots tab while the sidebar stays on the launch profile, on one profile or on all with the bot hidden.
            val vm = opened()
            if (hidden) vm.setProfiles(bots("research", "lab")) else vm.setOn(false)
            ofOne.bind(gateway, null)
            settle()
            val chat = ChatTarget(gateway, "same", "Same", profile = "research")
            fun list() = vm.chatLists.value.listOf(chat, ofOne, ofOne.binding.value)
            assertNull(list())

            vm.setOpen(chat, listed = null)
            settle()
            assertNotNull(list()).delete(SessionSummary("same", title = "Same"))
            // The app goes on to a new chat before the gateway has answered, which ends the list the bot's chat had.
            vm.setOpen(ChatTarget(gateway, null, null), listed = null)
            assertNull(list())
            settle()
            assertEquals(listOf("same"), fake.rows["default"]?.map { it.id })
            assertEquals(emptyList(), fake.rows["research"])
        }
    }

    @Test
    fun aChatTheSidebarsListIsOfNeedsNoListOfItsOwn() = runTest(dispatcher) {
        val vm = opened()
        vm.setOn(false)
        vm.setOpen(ChatTarget(gateway, "a", "A", profile = "research"), listed = "research")
        vm.setOpen(ChatTarget(gateway, "a", "A"), listed = null)
        // Nor does a bot's permanent chat, which isn't changed from its menu.
        vm.setOpen(ChatTarget(gateway, "a", "A", profile = "research", bot = BotIdentity("research", "Research")), listed = null)
        settle()
        assertTrue(vm.chatLists.value.isEmpty())
    }

    @Test
    fun theOpenChatIsChangedInTheProfileItGoesByListedOrNot() = runTest(dispatcher) {
        fake.rows["default"] = listOf(Row("same", NOW - 10), Row("spare", NOW - 30))
        fake.rows["research"] = listOf(Row("same", NOW - 20))
        val vm = opened()
        // Of whoever the gateway runs as: never the one to change this chat in.
        ofOne.bind(gateway, null)
        val chat = vm.opening("default")
        fun list() = vm.chatLists.value.listOf(chat, ofOne, ofOne.binding.value)
        fun same() = assertNotNull(list()).state.value.sessions.first { it.id == "same" }
        vm.setOpen(chat, listed = null)

        // The gateway comes back as another profile, which has a chat with the same id.
        fake.runsAs = "research"
        fake.hangsUp()
        advanceTimeBy(30_000)
        vm.setProfiles(bots("default", "lab"))
        settle()
        assertEquals(listOf("research" to "same"), vm.rows)
        assertNotNull(list()).togglePinned(same())
        settle()
        assertEquals(listOf<Pair<String, String?>>("same" to "default"), fake.patches.map { it.first to it.second })

        // On one profile again there is no list of all.
        vm.setOn(false)
        settle()
        assertTrue(vm.rows.isEmpty())
        assertNotNull(list()).delete(same())
        settle()
        assertEquals(listOf("spare"), fake.rows["default"]?.map { it.id })
        assertEquals(listOf("same"), fake.rows["research"]?.map { it.id })

        // Even of a profile the gateway no longer names, and only for as long as such a chat is open.
        vm.setProfiles(bots(names = listOf("research")))
        settle()
        assertNotNull(list())
        vm.setOpen(ChatTarget(gateway, "same", "Same"), listed = null)
        assertNull(list())
    }

    @Test
    fun theOpenChatsListAddsNothingToTheOneShown() = runTest(dispatcher) {
        fake.rows["default"] = chats("d", 120, NOW)
        fake.rows["research"] = listOf(Row("d1", NOW - 20))
        val vm = opened()
        vm.setGroupBy(ChatGrouping.Date)
        vm.setProfiles(bots("default", "lab"))
        vm.setOpen(vm.opening("default"), listed = null)
        settle()
        assertEquals(50, vm.chatLists.value.getValue("default").state.value.sessions.size)
        assertEquals(listOf("research" to "d1"), vm.rows)
        assertFalse(vm.state.value.canLoadMore)
        vm.loadMore()
        settle()
        assertTrue(fake.reads.none { it.offset > 0 })

        vm.query.edit { append("d1") }
        Snapshot.sendApplyNotifications()
        advanceTimeBy(1_000)
        assertEquals(listOf("research"), vm.state.value.results?.map { it.owner.profile.name })
    }

    @Test
    fun aMenuOpenedOnAChatReadsItsProfileAgain() = runTest(dispatcher) {
        fake.rows["default"] = listOf(Row("a", NOW - 10))
        fake.rows["research"] = listOf(Row("b", NOW - 20))
        val vm = opened()
        vm.setVisible(false)
        settle()
        fake.reads.clear()
        fake.rows["default"] = listOf(Row("a", NOW - 10, pinned = true))
        vm.readAgain("default")
        settle()
        assertEquals(listOf(Read("default")), fake.reads)
        assertTrue(vm.chatLists.value.getValue("default").state.value.sessions.single().pinned)
    }

    @Test
    fun aGatewayThatHasntSaidWhichProfileItRunsAsIsAskedAgainAsTheListOpens() = runTest(dispatcher) {
        fake.saysRunsAs = false
        val vm = opened()
        assertNull(vm.state.value.launch)
        assertEquals("default", vm.opening("default").keptIn)

        // It may have no name for the one it runs as.
        fake.saysRunsAs = true
        fake.runsAs = "custom"
        vm.setVisible(false)
        vm.setVisible(true)
        settle()
        assertNull(vm.state.value.launch)

        fake.runsAs = "default"
        vm.setVisible(false)
        vm.setVisible(true)
        settle()
        assertEquals("default", vm.state.value.launch)
        assertNull(vm.opening("default").keptIn)
    }

    @Test
    fun whatWasReadInTheListOfOneProfileIsReadHereToo() = runTest(dispatcher) {
        // That list knows the launch profile by no name.
        fake.runsAs = "research"
        fake.rows["research"] = listOf(Row("read", NOW + 10), Row("unread", NOW + 20))
        seen.markSeen(gateway.gatewayUrl, SessionSummary("read", lastActive = NOW + 10), null)
        val vm = opened()
        assertEquals(listOf("unread"), vm.state.value.chats.filter { it.status?.newReply == true }.map { it.session.id })
    }

    @Test
    fun aRunningChatIsMarkedInItsOwnProfileOnly() = runTest(dispatcher) {
        fake.rows["default"] = listOf(Row("same", NOW - 10))
        fake.rows["research"] = listOf(Row("same", NOW - 20))
        val vm = opened()
        attention.watched("runtime", "same", running = true, openRequests = emptyList(), profile = "research")
        advanceTimeBy(1)
        assertEquals(listOf("research"), vm.state.value.chats.filter { it.status?.running == true }.map { it.owner.profile.name })

        // With that profile hidden the other's is still quiet.
        vm.setProfiles(bots("research", "lab"))
        advanceTimeBy(1)
        assertEquals(listOf<Pair<String, Boolean?>>("default" to null), vm.state.value.chats.map { it.owner.profile.name to it.status?.running })
    }

    @Test
    fun anotherGatewayGetsNothingOfWhatWasTypedOrReadHere() = runTest(dispatcher) {
        val other = SavedGateway("https://other.example.ts.net")
        fake.rows["default"] = listOf(Row("plan", NOW))
        // Both were left on the list of all profiles.
        val vm = opened()
        vm.bind(other)
        vm.setProfiles(bots(of = other))
        vm.setOn(true)
        vm.bind(gateway)
        settle()
        vm.query.edit { append("plan") }
        Snapshot.sendApplyNotifications()
        advanceTimeBy(1_000)
        assertEquals(listOf("plan"), vm.state.value.results?.map { it.session.id })
        vm.pick(vm.state.value.shown.first())
        fake.searches.clear()

        // From the account sheet, with the search still open.
        connection.stop()
        connection.start(other.gatewayUrl)
        vm.bind(other)

        assertTrue(vm.state.value.on)
        assertEquals("", vm.query.text.toString())
        assertNull(vm.state.value.results)
        assertTrue(vm.state.value.picked.isEmpty())
        assertTrue(vm.state.value.chats.isEmpty())
        Snapshot.sendApplyNotifications()
        advanceTimeBy(5_000)
        assertEquals(emptyList(), fake.searches)
    }

    @Test
    fun signedOutTheListForgetsAndWhoeverIsNextStartsOver() = runTest(dispatcher) {
        fake.rows["default"] = listOf(Row("theirs", NOW))
        val vm = opened()
        vm.query.edit { append("theirs") }
        Snapshot.sendApplyNotifications()
        advanceTimeBy(1_000)
        assertNotNull(vm.state.value.results)

        connection.stop()
        val out = vm.state.value
        assertEquals(listOf(null, false, emptyList<OwnedChat>(), null), listOf(out.gateway, out.on, out.chats, out.results))
        assertEquals("", vm.query.text.toString())

        // Somebody else signs in to the same gateway.
        fake.rows["default"] = listOf(Row("mine", NOW))
        cache.forgetGateway(gateway.gatewayUrl)
        fake.searches.clear()
        connection.start(gateway.gatewayUrl)
        vm.bind(gateway)
        settle()
        assertEquals(listOf("default" to "mine"), vm.rows)
        advanceTimeBy(5_000)
        assertEquals(emptyList(), fake.searches)
    }

    @Test
    fun aSearchOutlastsALostLinkAndTheScreenBeingMadeAgain() = runTest(dispatcher) {
        fake.rows["default"] = listOf(Row("plan", NOW))
        val vm = opened()
        vm.query.edit { append("plan") }
        Snapshot.sendApplyNotifications()
        advanceTimeBy(1_000)

        vm.bind(gateway)
        fake.hangsUp()
        advanceTimeBy(30_000)
        assertEquals("plan", vm.query.text.toString())
        assertEquals(listOf("plan"), vm.state.value.results?.map { it.session.id })
    }

    @Test
    fun noProfileIsListedBeforeItIsKnownWhichOnesAreHidden() = runTest(dispatcher) {
        fake.rows["lab"] = listOf(Row("secret", NOW))
        val vm = viewModel()
        vm.bind(gateway)
        vm.setOn(true)
        // Nothing read yet, and what another gateway hides says nothing about this one.
        vm.setProfiles(BotsUiState(gateway.gatewayUrl))
        vm.setProfiles(bots("research", of = SavedGateway("https://other.example.ts.net")))
        vm.setVisible(true)
        settle()
        assertTrue(vm.state.value.profiles.isEmpty())
        assertTrue(fake.reads.isEmpty())

        vm.setProfiles(bots())
        settle()
        assertEquals(listOf("default", "research"), vm.state.value.shown.map { it.name })
        assertFalse(fake.reads.any { it.profile == "lab" })
    }

    @Test
    fun whatAgentsHandedToOthersShowsWithTheOtherAgentRunsOnly() = runTest(dispatcher) {
        fake.rows["default"] = listOf(
            Row("chat", NOW - 10), Row("telegram", NOW - 15, source = "telegram"),
            Row("handed", NOW - 20, source = "subagent", delegated = true), Row("editor", NOW - 30, source = "acp"),
        )
        for (shows in listOf(false, true)) {
            fake.showsSubagents = shows
            val vm = opened()
            assertEquals(listOf("chat", "telegram"), vm.rows.map { it.second })
            vm.setRuns(SessionListFilter.AgentRuns, true)
            settle()
            // The gateway keeps the handed ones to itself unless its config says otherwise.
            assertEquals(listOfNotNull("chat", "telegram", "handed".takeIf { shows }, "editor"), vm.rows.map { it.second })
            vm.setRuns(SessionListFilter.AgentRuns, false)
            settle()
        }
    }

    @Test
    fun runsBehindPagesOfOtherChatsAreFound() = runTest(dispatcher) {
        // The gateway sends the runs of agents among the chats of messaging apps.
        fake.rows["default"] = (0 until 120).map { Row("t$it", NOW - it * 60, source = "telegram") } + Row("editor", NOW - DAY, source = "acp")
        val vm = opened()
        vm.setRuns(SessionListFilter.AgentRuns, true)
        settle()
        var pages = 0
        while (vm.state.value.canLoadMore) {
            vm.loadMore()
            settle()
            assertTrue(++pages < 10, "it never ends")
        }
        assertEquals(listOf("editor"), vm.state.value.chats.filter { it.filter == SessionListFilter.AgentRuns }.map { it.session.id })
        assertEquals(121, vm.state.value.chats.size)
    }

    @Test
    fun runsStayOutUntilTheyAreAskedFor() = runTest(dispatcher) {
        fake.rows["default"] = listOf(Row("chat", NOW - 10), Row("job", NOW - 5, source = "cron"), Row("hook", NOW - 6, source = "webhook"), Row("sub", NOW - 7, source = "subagent"))
        val vm = opened()
        assertEquals(listOf("default" to "chat"), vm.rows)

        vm.setRuns(SessionListFilter.ScheduledRuns, true)
        settle()
        assertEquals(listOf("default" to "job", "default" to "chat"), vm.rows)
        // As a list of its own, so that a busy job doesn't push the chats off the first page.
        assertTrue(Read("default", "cron") in fake.reads && Read("research", "cron") in fake.reads)

        vm.resetFilters()
        settle()
        assertEquals(listOf("default" to "chat"), vm.rows)
    }

    @Test
    fun aRunIsNoNewReply() = runTest(dispatcher) {
        // Both came in since the phone started keeping track.
        fake.rows["default"] = listOf(Row("chat", NOW + 10), Row("worker", NOW + 20, source = "kanban"))
        val vm = opened()
        vm.setRuns(SessionListFilter.KanbanRuns, true)
        settle()

        val groups = sectionsOf(vm.state.value.chats, ChatGrouping.Status, (NOW * 1000).toLong()).associate { it.id to it.chats.map { chat -> chat.session.id } }
        assertEquals(mapOf("status:NewReply" to listOf("chat"), "status:NothingNew" to listOf("worker")), groups)
    }

    @Test
    fun rowsHoldStillWhileTheListIsOpen() = runTest(dispatcher) {
        fake.rows["default"] = listOf(Row("a", NOW - 10), Row("b", NOW - 20))
        val vm = opened()
        fake.rows["default"] = listOf(Row("a", NOW - 10), Row("b", NOW - 5))
        fake.saysChanged("default")
        advanceTimeBy(300_000)
        assertEquals(listOf("default" to "a", "default" to "b"), vm.rows)

        // Opened again it is in order.
        vm.setVisible(false)
        vm.setVisible(true)
        settle()
        assertEquals(listOf("default" to "b", "default" to "a"), vm.rows)

        // And where it stays open, now and then.
        fake.rows["default"] = listOf(Row("a", NOW - 1), Row("b", NOW - 5))
        fake.saysChanged("default")
        advanceTimeBy(1_000)
        assertEquals(listOf("default" to "b", "default" to "a"), vm.rows)
        vm.reorder()
        assertEquals(listOf("default" to "a", "default" to "b"), vm.rows)
    }

    @Test
    fun byDateTheListGoesBackAPageAtATimeWithoutGaps() = runTest(dispatcher) {
        val old = NOW - 20 * DAY
        fake.rows["default"] = chats("h", 120, from = old)
        // As many chats in half the time: this profile's first page ends sooner.
        fake.rows["research"] = (0 until 120).map { Row("r$it", old - it * 30) }
        val vm = opened()
        vm.setGroupBy(ChatGrouping.Date)
        settle()

        val expected = (fake.rows["default"].orEmpty().map { it.activeAt to it.id } + fake.rows["research"].orEmpty().map { it.activeAt to it.id })
            .sortedWith(compareByDescending<Pair<Double, String>> { it.first }.thenBy { it.second }).map { it.second }
        var pages = 0
        while (vm.state.value.canLoadMore) {
            val shown = vm.state.value.chats.map { it.session.id }
            // Whatever shows is all there is down to there.
            assertEquals(expected.take(shown.size).toSet(), shown.toSet())
            vm.loadMore()
            settle()
            assertTrue(++pages < 10, "it never ends")
        }
        assertEquals(expected.toSet(), vm.state.value.chats.map { it.session.id }.toSet())
        assertEquals(240, vm.state.value.chats.size)
        assertEquals(4, pages)
    }

    @Test
    fun theOtherGroupingsStopAtAWeekAndSayThereIsMore() = runTest(dispatcher) {
        fake.rows["default"] = chats("h", 60, from = NOW) + chats("old", 60, from = NOW - 30 * DAY)
        val vm = opened()
        // The first page is all of this week, so another is read; that one goes past it.
        assertTrue(vm.state.value.canLoadMore)
        assertEquals(setOf("default"), vm.state.value.partlyRead)
        vm.loadMore()
        settle()
        assertFalse(vm.state.value.canLoadMore)
        assertTrue(vm.state.value.partlyRead.isEmpty())
        assertTrue(vm.state.value.olderByDate)
        assertEquals(60, vm.state.value.chats.size)
    }

    @Test
    fun aReplyDoesntTakeTheOlderPagesAway() = runTest(dispatcher) {
        fake.rows["default"] = chats("h", 160, from = NOW)
        val vm = opened()
        vm.setGroupBy(ChatGrouping.Date)
        repeat(2) {
            vm.loadMore()
            settle()
        }
        assertEquals(150, vm.state.value.chats.size)

        fake.rows["default"] = listOf(Row("new", NOW + 60)) + fake.rows["default"].orEmpty()
        fake.saysChanged("default")
        advanceTimeBy(1_000)

        assertEquals(151, vm.state.value.chats.size)
        vm.loadMore()
        settle()
        assertEquals(161, vm.state.value.chats.map { it.session.id }.toSet().size)
        assertFalse(vm.state.value.canLoadMore)
    }

    @Test
    fun anOldChatDeletedElsewhereIsGoneOnceTheListIsOpenedAgain() = runTest(dispatcher) {
        fake.rows["default"] = chats("h", 125, from = NOW)
        val vm = opened()
        vm.setGroupBy(ChatGrouping.Date)
        vm.loadMore()
        settle()
        assertEquals(100, vm.state.value.chats.size)

        fake.rows["default"] = fake.rows["default"].orEmpty().filterNot { it.id == "h80" }
        vm.setVisible(false)
        vm.setVisible(true)
        settle()
        while (vm.state.value.canLoadMore) {
            vm.loadMore()
            settle()
        }
        assertEquals(124, vm.state.value.chats.size)
        assertFalse("h80" in vm.rows.map { it.second })
    }

    @Test
    fun afterMoreChangesThanAPageTheOlderPagesAreReadAgain() = runTest(dispatcher) {
        fake.rows["default"] = chats("h", 160, from = NOW)
        val vm = opened()
        vm.setGroupBy(ChatGrouping.Date)
        repeat(2) {
            vm.loadMore()
            settle()
        }

        // More new chats than a page holds: those between the new page and the old ones aren't known.
        fake.rows["default"] = chats("n", 70, from = NOW + 70 * 60) + fake.rows["default"].orEmpty()
        fake.saysChanged("default")
        advanceTimeBy(1_000)
        while (vm.state.value.canLoadMore) {
            vm.loadMore()
            settle()
        }
        assertEquals(230, vm.state.value.chats.map { it.session.id }.toSet().size)
    }

    @Test
    fun anOldChatThatGoesOnComesUp() = runTest(dispatcher) {
        // Out of sight for its age, behind newer ones of its profile.
        fake.rows["default"] = chats("h", 10, from = NOW) + Row("old", NOW - 9 * DAY)
        val vm = opened()
        assertFalse("old" in vm.state.value.chats.map { it.session.id })

        fake.rows["default"] = chats("h", 10, from = NOW) + Row("old", NOW + 5)
        fake.saysChanged("default")
        advanceTimeBy(1_000)

        assertEquals("old", vm.state.value.chats.first().session.id)
    }

    @Test
    fun narrowedToAProfileOnlyItsChatsShowAndPage() = runTest(dispatcher) {
        fake.rows["default"] = chats("h", 60, from = NOW)
        fake.rows["research"] = chats("r", 60, from = NOW - 5)
        val vm = opened()
        val research = vm.state.value.shown.single { it.name == "research" }
        vm.pick(research)
        assertEquals(setOf("research"), vm.state.value.narrowed.map { it.owner.profile.name }.toSet())
        fake.reads.clear()
        vm.loadMore()
        settle()
        assertEquals(listOf(Read("research", offset = 50)), fake.reads)

        // Each of them picked is the same as none.
        vm.pick(vm.state.value.shown.single { it.name == "default" })
        assertTrue(vm.state.value.picked.isEmpty())
    }

    @Test
    fun aSearchAsksEveryProfileAndTheirBestResultsComeFirst() = runTest(dispatcher) {
        fake.rows["default"] = listOf(Row("plan one", NOW), Row("plan two", NOW))
        fake.rows["research"] = listOf(Row("plan three", NOW), Row("other", NOW))
        fake.rows["lab"] = listOf(Row("plan hidden", NOW))
        val vm = opened()
        assertNull(vm.state.value.results)

        vm.query.edit { append("plan") }
        Snapshot.sendApplyNotifications()
        advanceTimeBy(1_000)

        assertEquals(listOf("plan one", "plan three", "plan two"), vm.state.value.results?.map { it.session.id })
        assertEquals("plan", vm.state.value.searchedFor)
    }

    @Test
    fun theChoicesAreKeptAndTheSavedChatsShowWithoutTheHiddenOnes() = runTest(dispatcher) {
        fake.rows["default"] = listOf(Row("a", NOW - 10))
        opened().apply {
            setGroupBy(ChatGrouping.Project)
            setSort(ChatSort.Title)
            setRuns(SessionListFilter.KanbanRuns, true)
        }
        settle()
        cache.saveList(gateway.gatewayUrl, "research", SessionListFilter.Chats, listOf(SessionSummary("saved", lastActive = NOW - 50)))
        cache.saveList(gateway.gatewayUrl, "lab", SessionListFilter.Chats, listOf(SessionSummary("secret", lastActive = NOW)))

        // The next launch, out of reach of the gateway.
        fake.failing += setOf("default", "research", "lab")
        val vm = viewModel()
        backgroundScope.launch { vm.state.collect {} }
        vm.bind(gateway)
        settle()

        val state = vm.state.value
        assertTrue(state.on)
        assertEquals(Triple(ChatGrouping.Project, ChatSort.Title, setOf(SessionListFilter.KanbanRuns)), Triple(state.groupBy, state.sort, state.runs))
        assertEquals(setOf("a", "saved"), state.chats.map { it.session.id }.toSet())
        // Another gateway has choices of its own.
        vm.bind(SavedGateway("https://other.example.ts.net"))
        assertFalse(vm.state.value.on)
    }

    @Test
    fun theListComesBackAsItWasLeftByWayOfOneProfileAndOnTheNextLaunch() = runTest(dispatcher) {
        fake.rows["default"] = listOf(Row("a", NOW - 10))
        fake.rows["research"] = listOf(Row("b", NOW - 20))
        val vm = opened()
        fun AllChatsViewModel.shows() = state.value.run { Triple(on, groupBy, narrowed.map { it.session.id }) }
        val left = Triple(true, ChatGrouping.Project, listOf("b"))
        vm.setGroupBy(ChatGrouping.Project)
        vm.pick(vm.profile("research"))
        assertEquals(left, vm.shows())

        vm.setOn(false)
        settle()
        assertFalse(vm.state.value.on)
        vm.setOn(true)
        settle()
        assertEquals(left, vm.shows())

        // Another gateway has picks of its own.
        val other = SavedGateway("https://other.example.ts.net")
        vm.bind(other)
        vm.setProfiles(bots(of = other))
        vm.setOn(true)
        settle()
        assertTrue(vm.state.value.picked.isEmpty())
        vm.bind(gateway)
        settle()
        assertEquals(left, vm.shows())

        // Closed while it showed one profile.
        vm.setOn(false)
        settle()
        val next = viewModel()
        backgroundScope.launch { next.state.collect {} }
        next.bind(gateway)
        settle()
        next.setOn(true)
        settle()
        assertEquals(left, next.shows())

        // Taken back they stay so too.
        next.pick(null)
        next.setOn(false)
        next.setOn(true)
        settle()
        assertEquals(listOf("a", "b"), next.state.value.narrowed.map { it.session.id })
    }

    @Test
    fun aPickedProfileThatIsHiddenNoLongerNarrowsTheList() = runTest(dispatcher) {
        fake.rows["default"] = listOf(Row("a", NOW - 10))
        fake.rows["research"] = listOf(Row("b", NOW - 20))
        val vm = opened()
        vm.pick(vm.profile("research"))
        settle()
        assertEquals(listOf("b"), vm.state.value.narrowed.map { it.session.id })

        // It leaves the menu too, so nothing would be left to take the pick back with.
        vm.setProfiles(bots("research", "lab"))
        settle()
        assertTrue(vm.state.value.picked.isEmpty())
        assertEquals(listOf("a"), vm.state.value.narrowed.map { it.session.id })
    }

    @Test
    fun hidingAProfileTakesItsChatsOutAtOnce() = runTest(dispatcher) {
        fake.rows["default"] = listOf(Row("a", NOW - 10))
        fake.rows["research"] = listOf(Row("b", NOW - 20))
        val vm = opened()
        vm.setProfiles(bots("research", "lab"))
        settle()
        assertEquals(listOf("default" to "a"), vm.rows)
        assertEquals(listOf("default"), vm.state.value.shown.map { it.name })
    }

    private companion object {
        const val ANSWERS_AFTER_MS = 20L
        const val DAY = 86_400.0
        const val NOW = 86_400_000.0
    }
}
