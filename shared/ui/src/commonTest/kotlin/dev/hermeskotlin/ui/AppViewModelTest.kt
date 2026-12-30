package dev.hermeskotlin.ui

import dev.hermeskotlin.core.auth.AuthApi
import dev.hermeskotlin.core.auth.PersistentCookiesStorage
import dev.hermeskotlin.core.backup.BackupCipher
import dev.hermeskotlin.core.backup.BackupCodec
import dev.hermeskotlin.core.backup.BackupDevice
import dev.hermeskotlin.core.backup.BackupHeader
import dev.hermeskotlin.core.backup.BackupInstall
import dev.hermeskotlin.core.backup.GatewayBackups
import dev.hermeskotlin.core.bots.Bot
import dev.hermeskotlin.core.bots.BotChatBackend
import dev.hermeskotlin.core.bots.BotChats
import dev.hermeskotlin.core.bots.BotSession
import dev.hermeskotlin.core.chat.ComposeDraft
import dev.hermeskotlin.ui.chat.ChatTarget
import dev.hermeskotlin.ui.inbox.ReportChat
import dev.hermeskotlin.core.cache.InMemoryOfflineDao
import dev.hermeskotlin.core.cache.OfflineCache
import dev.hermeskotlin.core.cache.PlainSealer
import kotlin.coroutines.EmptyCoroutineContext
import dev.hermeskotlin.core.chat.AppLink
import dev.hermeskotlin.core.chat.DraftStart
import dev.hermeskotlin.core.chat.ChatHost
import dev.hermeskotlin.core.chat.ChatLinks
import dev.hermeskotlin.core.chat.ChatOrigin
import dev.hermeskotlin.core.sessions.AllProfilesGateway
import dev.hermeskotlin.core.sessions.AllProfilesPrefs
import dev.hermeskotlin.core.sessions.ChatListPrefsStore
import dev.hermeskotlin.core.sessions.KnownProfile
import dev.hermeskotlin.core.sessions.SeenStore
import dev.hermeskotlin.core.chat.LastChat
import dev.hermeskotlin.core.chat.LastChatStore
import dev.hermeskotlin.core.chat.StoredChat
import dev.hermeskotlin.core.connection.GatewayConnection
import dev.hermeskotlin.core.gateway.AccessToken
import dev.hermeskotlin.core.gateway.AccessTokens
import dev.hermeskotlin.core.gateway.ClientCertAliases
import dev.hermeskotlin.core.gateway.PangolinAccessToken
import dev.hermeskotlin.core.gateway.clientCertAliasFor
import dev.hermeskotlin.core.gateway.GatewayFailover
import dev.hermeskotlin.core.gateway.GatewayRepository
import dev.hermeskotlin.core.gateway.SavedGateway
import dev.hermeskotlin.core.network.createHttpClient
import dev.hermeskotlin.core.profiles.ProfileStore
import dev.hermeskotlin.core.bots.BotsApi
import dev.hermeskotlin.core.push.PushApi
import dev.hermeskotlin.core.push.PushGateway
import dev.hermeskotlin.core.push.PushKeys
import dev.hermeskotlin.core.push.PushSetup
import dev.hermeskotlin.core.sessions.SessionListFilter
import dev.hermeskotlin.core.sessions.SessionSummary
import dev.hermeskotlin.core.sessions.SessionsApi
import dev.hermeskotlin.core.settings.SettingsStore
import dev.hermeskotlin.core.settings.startProject
import dev.hermeskotlin.core.settings.CallTarget
import kotlinx.coroutines.CompletableDeferred
import dev.hermeskotlin.core.storage.InMemoryKeyValueStore
import dev.hermeskotlin.core.storage.KeyValueStore
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockEngineConfig
import io.ktor.client.engine.mock.respond
import io.ktor.client.network.sockets.ConnectTimeoutException
import io.ktor.http.Cookie
import io.ktor.http.HttpStatusCode
import io.ktor.http.Url
import io.ktor.http.headersOf
import io.ktor.http.HttpHeaders
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class AppViewModelTest {

    private val dispatcher = UnconfinedTestDispatcher()

    private val home = SavedGateway("http://100.64.0.1:9119")
    private val work = SavedGateway("https://hermes.work.example")

    private val links = ChatLinks()
    private lateinit var chatHost: ChatHost
    private lateinit var lastConnection: GatewayConnection
    private var botTransport: BotTransport? = null
    private var profileGate: CompletableDeferred<Unit>? = null
    private var lastChatGate: CompletableDeferred<Unit>? = null
    private var pushSeenGate: CompletableDeferred<Unit>? = null
    private var listPrefsGate: CompletableDeferred<Unit>? = null
    private var gatewaysGate: CompletableDeferred<Unit>? = null
    private var forgetGatewayGate: CompletableDeferred<Unit>? = null
    private val disk = InMemoryKeyValueStore()
    private val store = object : KeyValueStore by disk {
        override suspend fun get(key: String): String? {
            if (key.startsWith("chat.last.v1.")) lastChatGate?.await()
            if (key.startsWith("chat.seen.v1.")) pushSeenGate?.await()
            if (key == "chats.list.prefs.v1") listPrefsGate?.await()
            return disk.get(key)
        }
        override suspend fun put(key: String, value: String) {
            if (key.startsWith("profile.v1.")) profileGate?.await()
            if (key == "gateways.v1") gatewaysGate?.await()
            disk.put(key, value)
        }
    }
    private val cookies = PersistentCookiesStorage(store)
    private val gateways = GatewayRepository(store)
    private val lastChats = LastChatStore(store)
    private val access = AccessTokens(store)
    private val dao = InMemoryOfflineDao()
    private val cache = OfflineCache(
        object : dev.hermeskotlin.core.cache.OfflineDao by dao {
            override suspend fun forgetGateway(gateway: String) {
                forgetGatewayGate?.await()
                dao.forgetGateway(gateway)
            }
        },
        PlainSealer,
        EmptyCoroutineContext,
    ) { 0L }

    // The connection waits on its ticket for good (a retry loop would keep the test clock busy, so a missed
    // route would hang instead of time out), except on an address in [unreachable], where nothing answers; every
    // other call fails, and sign-out still wipes cookies.
    // On the test dispatcher, so no request is still finishing on another thread when a test ends.
    private val client = createHttpClient(
        MockEngine(
            MockEngineConfig().apply {
                dispatcher = this@AppViewModelTest.dispatcher
                addHandler { request ->
                    if (request.url.encodedPath == "/api/files") fileListings += request.url.host
                    if (request.url.encodedPath.endsWith("ws-ticket")) {
                        if (request.url.host in unreachable) throw ConnectTimeoutException("Connect timeout has expired [url=${request.url}]")
                        if (botTransport == null) awaitCancellation()
                        return@addHandler respond("""{"ticket":"T","ttl_seconds":30}""", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
                    }
                    if (request.url.encodedPath == "/api/sessions/s1/messages") {
                        sessionGate?.await()
                        respond(sessionHistory, sessionStatus, headersOf(HttpHeaders.ContentType, "application/json"))
                    } else respond("", HttpStatusCode.ServiceUnavailable)
                }
            },
        ),
        cookies,
    )
    private val auth = AuthApi(client, cookies)

    /** The hosts whose managed files were asked for, which is how a gateway's backups are looked up. */
    private val fileListings = mutableListOf<String>()

    /** The gateways' backups over the same client; no file is ever read here, so its cipher has nothing to do. */
    private val backups = GatewayBackups(
        client,
        SessionsApi(client).uploads,
        store,
        BackupCodec(
            object : BackupCipher {
                override fun seal(plain: ByteArray, passphrase: String, header: BackupHeader) = error("nothing is sealed here")
                override fun open(ciphertext: ByteArray, passphrase: String, header: BackupHeader) = error("nothing is opened here")
            },
        ),
        BackupInstall(store),
        BackupDevice("android", "1.42.0", { "Test Phone" }) { "2026-12-04-1015" },
        work = dispatcher,
    )
    private lateinit var callSettings: SettingsStore
    private var sessionStatus = HttpStatusCode.OK
    private var sessionGate: CompletableDeferred<Unit>? = null
    private var sessionHistory = """{"session_id":"s1","messages":[]}"""
    private val unreachable = mutableSetOf<String>()

    @BeforeTest fun setUp() = Dispatchers.setMain(dispatcher)

    @AfterTest fun tearDown() = Dispatchers.resetMain()

    // The connection's retry loop runs in the test's background scope, so it stops with the test.
    private fun TestScope.viewModel(callStore: SettingsStore? = null, certs: ClientCertAliases = ClientCertAliases()): AppViewModel {
        // On the test's clock, as the connection's backoff is.
        val failover = GatewayFailover { testScheduler.currentTime }
        val connection = GatewayConnection(auth, openSocket = { _, _ -> botTransport ?: error("no socket in tests") }, scope = backgroundScope)
        lastConnection = connection
        val host = ChatHost(connection, SessionsApi(client), backgroundScope)
        chatHost = host
        callSettings = callStore ?: SettingsStore(store, backgroundScope)
        val push = PushSetup(PushApi(connection), NoPushKeys, connection, gateways, SettingsStore(store, backgroundScope), backgroundScope) { "Test" }
        return AppViewModel(gateways, auth, connection, lastChats, host, ProfileStore(store), links, BotChats(if (botTransport == null) NoBotChats else dev.hermeskotlin.core.bots.BotsApi(connection)), push, access, callSettings, SessionsApi(client), BotsApi(connection), cache, seen, backups = backups, failover = failover, certs = certs, listPrefs = listPrefs)
    }

    private val seen = SeenStore(store) { 1_000.0 }
    private val listPrefs = ChatListPrefsStore(store)

    @Test
    fun cancelledProfilePersistenceKeepsTheAuthoritativeNotificationOwner() = runTest {
        cookies.addCookie(Url(home.url), Cookie("session", "test"))
        gateways.save(home)
        val vm = viewModel()
        vm.route.first { it is Route.Chat }
        val original = chatHost.open(home.gatewayUrl, null, "First")
        val version = original.ownerVersion
        val gate = CompletableDeferred<Unit>()
        profileGate = gate
        vm.switchProfile("work")
        assertEquals(version, chatHost.ownerVersion.value)
        gate.cancel()
        assertEquals(version, chatHost.ownerVersion.value)
        assertSame(original, chatHost.session.value)
    }

    @Test
    fun completedProfileRoundTripInvalidatesTheOriginalSourceBeforeHostReplacement() = runTest {
        cookies.addCookie(Url(home.url), Cookie("session", "test"))
        gateways.save(home)
        val vm = viewModel()
        vm.route.first { it is Route.Chat }
        val original = chatHost.open(home.gatewayUrl, null, "First")
        val version = original.ownerVersion
        vm.switchProfile("work")
        assertEquals("work", vm.chatsProfile.value)
        vm.switchProfile(null)
        assertNull(vm.chatsProfile.value)
        assertTrue(chatHost.ownerVersion.value > version)
        assertSame(original, chatHost.session.value)
        assertEquals(version, original.ownerVersion)
    }

    @Test
    fun aChatOfAnotherProfileOpensAtOnceAndItsProfileIsTheOneInUse() = runTest {
        cookies.addCookie(Url(home.url), Cookie("session", "test"))
        gateways.save(home)
        val vm = viewModel()
        vm.route.first { it is Route.Chat }
        fun target() = assertIs<Route.Chat>(vm.route.value).target
        val before = chatHost.ownerVersion.value

        // Saving which profile is in use takes its time; the chat doesn't wait for it.
        val gate = CompletableDeferred<Unit>()
        profileGate = gate
        vm.openOf(ChatTarget(home, "s9", "Theirs", profile = "work", readUpTo = 5.0))
        assertEquals(Triple("s9", "work", 5.0), Triple(target().storedSessionId, target().profile, target().readUpTo))
        assertEquals("work", vm.chatsProfile.value)
        assertTrue(chatHost.ownerVersion.value > before)
        gate.complete(Unit)
        assertEquals("work", ProfileStore(store).get(home.gatewayUrl))

        vm.newChat()
        assertEquals("work", target().profile)

        // The launch profile is the one in use by no name, also for a chat that goes by it.
        vm.openOf(ChatTarget(home, "s1", "Ours", profile = "default", launchByName = true))
        assertEquals("default", target().profile)
        assertNull(vm.chatsProfile.value)
        // Another chat of the same profile leaves its context as it is.
        val same = chatHost.ownerVersion.value
        vm.openOf(ChatTarget(home, "s2", "Ours too", profile = "default", launchByName = true))
        assertEquals("s2", target().storedSessionId)
        assertEquals(same, chatHost.ownerVersion.value)
    }

    @Test
    fun aChatThatGoesByTheLaunchProfilesNamePassesItOn() = runTest {
        gateways.save(home)
        signedIn(home)
        val vm = viewModel()
        vm.awaitChat(home)
        fun open() = vm.target().let { Triple(it.storedSessionId, it.profile, it.keptIn) }
        val ours = ChatTarget(home, "s1", "Ours", profile = "default", launchByName = true)

        vm.openOf(ours)
        assertEquals(Triple("s1", "default", null), open())
        // To the chat that takes its place when it is deleted, and to a new one, also one that waits for the settings.
        vm.openInPlace("s2", "Next")
        assertEquals(Triple("s2", "default", null), open())
        vm.newChat()
        callSettings.settings.filterNotNull().first()
        assertEquals(Triple(null, "default", null), open())
        vm.openOf(ours)
        vm.newChat()
        assertEquals(Triple(null, "default", null), open())

        // One from the list of one profile is whoever's the gateway runs as, as that list is.
        vm.openSession("s3", "Listed")
        assertEquals(Triple("s3", null, null), open())
        vm.newChat()
        assertEquals(Triple(null, null, null), open())

        // A chat of another profile has its name already.
        vm.openOf(ours)
        vm.openOf(ChatTarget(home, null, null, profile = "work"))
        assertEquals(Triple(null, "work", "work"), open())
        vm.openInPlace("s9", "Theirs")
        assertEquals(Triple("s9", "work", "work"), open())

        // A bot's other chat leaves the profile in use alone, and what comes in its place is the bot's too.
        vm.openBotSession(Bot(name = "sample_bot"), "b1", "Notes")
        vm.openInPlace("b2", "Notes, continued", readUpTo = 5.0)
        assertEquals(Triple("b2", "sample_bot", "sample_bot"), open())
        assertEquals(5.0, vm.target().readUpTo)
        // A new one as well, when it is deleted and none is listed to take its place.
        vm.newInPlace()
        assertEquals(Triple(null, "sample_bot", "sample_bot"), open())
        assertEquals("work", vm.chatsProfile.value)
        vm.openOf(ours)
        vm.newInPlace()
        assertEquals(Triple(null, "default", null), open())
    }

    @Test
    fun eachNewChatOpenedInAProfileIsToldByWhatItOpensAs() = runTest {
        gateways.save(home)
        signedIn(home)
        val vm = viewModel()
        vm.awaitChat(home)
        val theirs = ChatTarget(home, null, null, profile = "work")
        val first = assertNotNull(vm.openOf(theirs))
        assertEquals(first, vm.target())
        assertEquals(vm.openOf(theirs), vm.target())
        assertNotEquals(first, vm.target())
        // One on a gateway that isn't the open one opens nothing.
        val open = vm.target()
        assertNull(vm.openOf(ChatTarget(work, null, null, profile = "work")))
        assertEquals(open, vm.target())
        // Nor does one that the open new chat was to go on as, when another is open by then.
        val next = assertNotNull(vm.openOf(theirs, inPlaceOf = open))
        assertNull(vm.openOf(theirs, inPlaceOf = open))
        assertEquals(next, vm.target())
    }

    /** The sidebar was left on all profiles of [home], the launch one of which is "default"; or with [on] false, on one. */
    private suspend fun listsAllProfiles(on: Boolean = true) = listPrefs.edit { saved ->
        val left = AllProfilesGateway(on, listOf(KnownProfile("default"), KnownProfile("work")), launch = "default")
        saved.copy(allProfiles = saved.allProfiles.copy(byGateway = mapOf(home.gatewayUrl.value to left)))
    }

    @Test
    fun whereTheSidebarListsAllProfilesANewChatGoesByItsProfilesName() = runTest {
        gateways.save(home)
        signedIn(home)
        listsAllProfiles()
        val vm = viewModel()
        vm.awaitChat(home)
        fun open() = vm.target().let { Triple(it.storedSessionId, it.profile, it.keptIn) }
        val ours = Triple(null, "default", null)
        // The one the app starts with, and whichever way another is made: from the chat's own button, a share, an Inbox report.
        assertEquals(ours, open())
        callSettings.settings.filterNotNull().first()
        vm.openSession("s1", "Listed")
        vm.newChat()
        assertEquals(ours, open())
        vm.newChat(ComposeDraft(text = "shared"))
        assertEquals(ours to "shared", open() to vm.target().draft?.text)
        vm.openSession("s1", "Listed")
        vm.newInPlace()
        assertEquals(ours, open())
        assertTrue(vm.openReportChat(ReportChat(home.gatewayUrl.value, "default", "Report", draft = ComposeDraft(text = "report")), launch = "default"))
        assertEquals(ours to "report", open() to vm.target().draft?.text)
        assertTrue(vm.openReportChat(ReportChat(home.gatewayUrl.value, "work", "Report", draft = ComposeDraft(text = "report")), launch = "default"))
        assertEquals(Triple(null, "work", "work"), open())

        // One of another profile has its name already, and with one profile in the sidebar the launch one goes by none.
        vm.openOf(ChatTarget(home, null, null, profile = "work"))
        vm.newChat()
        assertEquals(Triple(null, "work", "work"), open())
        listsAllProfiles(on = false)
        vm.switchProfile(null, fresh = true)
        vm.newChat()
        assertEquals(Triple(null, null, null), open())
    }

    @Test
    fun anEmptyNewChatTakesTheNameOnceTheSidebarListsAllProfiles() = runTest {
        gateways.save(home)
        signedIn(home)
        val vm = viewModel()
        vm.awaitChat(home)
        callSettings.settings.filterNotNull().first()
        vm.newChat()
        val before = vm.target()
        assertNull(before.profile)

        // Not one that something was picked for, which would be lost.
        val picked = chatHost.open(home.gatewayUrl, null, null)
        picked.setModel("sample-model", "sample-provider")
        vm.nameNewChat("default")
        assertEquals(before, vm.target())

        chatHost.open(home.gatewayUrl, null, null)
        vm.nameNewChat("default")
        assertEquals(before.copy(profile = "default", launchByName = true), vm.target())

        // A stored chat stays the one it is, and so does a new one of another profile.
        vm.openSession("s1", "Listed")
        vm.nameNewChat("default")
        assertNull(vm.target().profile)
        vm.openOf(ChatTarget(home, null, null, profile = "work"))
        vm.nameNewChat("default")
        assertEquals("work", vm.target().profile)
    }

    @Test
    fun aChatThatWentByTheLaunchProfilesNameIsReopenedByItOnTheNextLaunch() = runTest {
        gateways.save(home)
        signedIn(home)
        lastChats.set(home.gatewayUrl, LastChat("s1", "Ours", launch = "default"))
        val vm = viewModel()
        vm.awaitChat(home)
        assertEquals(ChatTarget(home, "s1", "Ours", profile = "default", launchByName = true), vm.target())
        assertNull(vm.chatsProfile.value)
    }

    @Test
    fun signingInAgainToTheSameGatewayCannotRestoreTheOldNotificationOwner() = runTest {
        cookies.addCookie(Url(home.url), Cookie("session", "test"))
        gateways.save(home)
        val vm = viewModel()
        vm.route.first { it is Route.Chat }
        val original = chatHost.open(home.gatewayUrl, null, "First")
        val version = original.ownerVersion
        vm.signOut()
        assertIs<Route.SignIn>(vm.route.value)
        cookies.addCookie(Url(home.url), Cookie("session", "different"))
        vm.onSignedIn(home)
        assertIs<Route.Chat>(vm.route.value)
        val reopened = chatHost.open(home.gatewayUrl, null, "Again")
        assertTrue(reopened.ownerVersion > version)
        assertEquals(version, original.ownerVersion)
    }

    @Test
    fun cancelledHomeLoadAfterPersistedSelectionDoesNotRestoreTheOldOwner() = runTest {
        cookies.addCookie(Url(home.url), Cookie("session", "test"))
        gateways.save(home)
        val vm = viewModel()
        vm.route.first { it is Route.Chat }
        val original = chatHost.open(home.gatewayUrl, null, "First")
        val gate = CompletableDeferred<Unit>()
        lastChatGate = gate
        vm.switchProfile("work")
        assertEquals("work", ProfileStore(store).get(home.gatewayUrl))
        assertTrue(chatHost.ownerVersion.value > original.ownerVersion)
        gate.cancel()
        assertSame(original, chatHost.session.value)
        assertTrue(chatHost.ownerVersion.value > original.ownerVersion)
        val fresh = chatHost.open(home.gatewayUrl, null, "Work", "work")
        assertEquals(chatHost.ownerVersion.value, fresh.ownerVersion)
        assertTrue(fresh.ownerVersion > original.ownerVersion)
    }

    @Test
    fun notificationReturnsFromGatewayAddToItsLiveTargetWithoutReplacingTheSourceOrDraft() = runTest {
        cookies.addCookie(Url(home.url), Cookie("session", "test"))
        gateways.save(home)
        val vm = viewModel()
        vm.route.first { it is Route.Chat }
        vm.newChat(ComposeDraft(text = "Keep this unsent"))
        runCurrent()
        val target = assertIs<Route.Chat>(vm.route.value).target
        val source = chatHost.open(home.gatewayUrl, null, "Live source")
        vm.addGateway()
        assertIs<Route.Connect>(vm.route.value)
        assertTrue(vm.returnToChat(source, target))
        assertSame(target, assertIs<Route.Chat>(vm.route.value).target)
        assertSame(source, chatHost.session.value)
        assertEquals("Keep this unsent", target.draft?.text)
    }

    @Test
    fun notificationCannotReturnToAReplacedSourceOrAnotherGatewayTarget() = runTest {
        cookies.addCookie(Url(home.url), Cookie("session", "test"))
        gateways.save(home)
        val vm = viewModel()
        vm.route.first { it is Route.Chat }
        val target = assertIs<Route.Chat>(vm.route.value).target
        val source = chatHost.open(home.gatewayUrl, null, "Old source")
        vm.addGateway()
        assertFalse(vm.returnToChat(source, target.copy(gateway = work)))
        chatHost.close()
        val current = chatHost.open(home.gatewayUrl, null, "Current source")
        assertFalse(vm.returnToChat(source, target))
        assertIs<Route.Connect>(vm.route.value)
        assertSame(current, chatHost.session.value)
    }

    @Test
    fun notificationDoesNotInterruptAnAddingGatewaysSignInFlow() = runTest {
        cookies.addCookie(Url(home.url), Cookie("session", "test"))
        gateways.save(home)
        val vm = viewModel()
        vm.route.first { it is Route.Chat }
        val target = assertIs<Route.Chat>(vm.route.value).target
        val source = chatHost.open(home.gatewayUrl, null, "Live source")
        vm.addGateway()
        vm.onGatewayChosen(work)
        val signIn = assertIs<Route.SignIn>(vm.route.value)
        assertTrue(signIn.adding)
        assertFalse(vm.returnToChat(source, target))
        assertSame(signIn, vm.route.value)
        assertSame(source, chatHost.session.value)
    }

    // Push is never registered; bot-call tests supply their own connected RPC transport.
    internal object NoPushKeys : PushKeys {
        override val deviceId = "test"
        override fun registration(name: String) = error("not registering in tests")
        override fun pinned(gatewayUrl: String): PushGateway? = null
        override fun accepts(keys: PushGateway) = false
        override fun pin(gatewayUrl: String, keys: PushGateway) = Unit
        override fun retire(gatewayUrl: String) = Unit
        override fun retired(gatewayUrl: String) = emptySet<String>()
        override fun forgetRetired(gatewayUrl: String, deviceId: String) = Unit
        override fun pinnedGatewayUrl(): String? = null
    }

    private object NoBotChats : BotChatBackend {
        override suspend fun botChat(profile: String) = error("no bots in tests")
        override suspend fun startBotChat(profile: String) = error("no bots in tests")
    }

    private suspend fun signedIn(gateway: SavedGateway) =
        cookies.addCookie(Url(gateway.url + "/"), Cookie("hermes_session_at", "token", path = "/"))

    private suspend fun AppViewModel.awaitChat(gateway: SavedGateway) =
        route.first { it is Route.Chat && it.gateway.url == gateway.url } as Route.Chat

    private suspend fun AppViewModel.awaitSignIn(gateway: SavedGateway) =
        route.first { it is Route.SignIn && it.gateway.url == gateway.url } as Route.SignIn

    @Test
    fun theCallShortcutUsesItsGatewayTargetIncludingAnAlreadyOpenSession() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        gateways.save(home)
        signedIn(home)
        store.put("settings.v1", """{"callTargets":{"${home.url}":{"sessionId":"s1","label":"Planning"},"${work.url}":{"profile":"other"}}}""")
        val vm = viewModel()
        runCurrent()
        vm.awaitChat(home)
        links.follow(AppLink.VoiceChat)
        runCurrent()
        val first = assertIs<Route.Chat>(vm.route.value).target
        assertEquals("s1", first.storedSessionId)
        assertNull(first.profile)
        assertEquals(DraftStart.VoiceChat, assertNotNull(first.draft).start)
        links.follow(AppLink.VoiceChat)
        runCurrent()
        val second = assertIs<Route.Chat>(vm.route.value).target
        assertEquals("s1", second.storedSessionId)
        assertTrue(second.nonce > first.nonce)
    }

    @Test
    fun freshDefaultCallsKeepTheSelectedProfileAndPickedSessionsKeepTheirOwnScope() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        gateways.save(home)
        signedIn(home)
        ProfileStore(store).set(home.gatewayUrl, "work")
        val vm = viewModel()
        runCurrent()
        for (target in listOf(null, CallTarget(), CallTarget(sessionId = "s1"))) {
            callSettings.update { it.copy(callTargets = target?.let { mapOf(home.url to it) }.orEmpty()) }
            links.follow(AppLink.VoiceChat)
            runCurrent()
            val chat = assertIs<Route.Chat>(vm.route.value).target
            assertEquals(if (target?.sessionId == null) "work" else null, chat.profile)
            assertEquals(target?.sessionId, chat.storedSessionId)
            assertEquals(DraftStart.VoiceChat, assertNotNull(chat.draft).start)
        }
    }

    @Test
    fun defaultAndExistingSessionsReuseCallRoutingWithoutChangingDictation() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        gateways.save(home)
        signedIn(home)
        val vm = viewModel()
        runCurrent()
        for (target in listOf(CallTarget(), CallTarget(sessionId = "s1"))) {
            callSettings.update { it.copy(callTargets = mapOf(home.url to target)) }
            links.follow(AppLink.VoiceChat)
            runCurrent()
            val chat = assertIs<Route.Chat>(vm.route.value).target
            assertEquals(target.profile, chat.profile)
            assertEquals(target.sessionId, chat.storedSessionId)
            assertEquals(DraftStart.VoiceChat, assertNotNull(chat.draft).start)
        }
        links.follow(AppLink.NewChatVoice)
        runCurrent()
        val dictation = assertNotNull(assertIs<Route.Chat>(vm.route.value).target.draft)
        assertEquals(DraftStart.Dictation, dictation.start)
    }

    /** Answers for the bots, or as a gateway that runs as the profile [runsAs] for a chat that is opened on it. */
    private class BotTransport(val gate: CompletableDeferred<Unit>? = null, val runsAs: String? = null) : dev.hermeskotlin.core.rpc.RpcTransport {
        private val frames = kotlinx.coroutines.channels.Channel<String>(kotlinx.coroutines.channels.Channel.UNLIMITED)
        override val incoming = kotlinx.coroutines.flow.flow { for (frame in frames) emit(frame) }
        var lookups = 0
        suspend fun ready() = frames.send("""{"jsonrpc":"2.0","method":"event","params":{"type":"gateway.ready","payload":{"heartbeat":true}}}""")
        override suspend fun send(text: String) {
            val request = dev.hermeskotlin.core.network.HermesJson.parseToJsonElement(text) as kotlinx.serialization.json.JsonObject
            if (runsAs != null) {
                val opened = if (request["method"].toString() == "\"session.resume\"") """"session_id":"rt","running":false,"info":{"profile_name":"$runsAs"}""" else ""
                frames.send("""{"jsonrpc":"2.0","id":${request["id"]},"result":{$opened}}""")
                return
            }
            check(request["method"].toString() == "\"profiles.list\"")
            lookups++
            gate?.await()
            frames.send("""{"jsonrpc":"2.0","id":${request["id"]},"result":{"profiles":[{"name":"sample_bot","display_name":"Sample bot","ui_meta":{"hermes-bots":{"title":"Personal assistant"}},"canonical_session":{"id":"old","resolved_id":"s1"}}]}}""")
        }
        override suspend fun close(code: Short, reason: String) = Unit
    }

    @Test
    fun restoringTheLastProjectDoesNotCancelABotShortcut() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        gateways.save(home)
        signedIn(home)
        store.put("settings.v1", """{"lastProjects":{"${home.gatewayUrl.value}":"/srv/site"}}""")
        val loaded = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        val transport = BotTransport(gate)
        botTransport = transport
        transport.ready()
        val vm = viewModel(slowSettings(loaded))
        links.follow(AppLink.Bot("sample_bot"))
        runCurrent()
        assertEquals(1, transport.lookups)
        loaded.complete(Unit)
        runCurrent()
        assertEquals("/srv/site", vm.target().cwd)
        gate.complete(Unit)
        runCurrent()
        assertEquals("s1", vm.target().storedSessionId)
    }

    @Test
    fun followingARestoredBotDoesNotDropAPendingShare() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        gateways.save(home)
        signedIn(home)
        lastChats.set(home.gatewayUrl, LastChat("old", bot = "sample_bot"))
        val gate = CompletableDeferred<Unit>()
        val transport = BotTransport(gate)
        botTransport = transport
        transport.ready()
        val vm = viewModel()
        runCurrent()
        assertEquals("old", vm.target().storedSessionId)
        val draft = ComposeDraft(text = "Please check this")
        links.shareToBot("sample_bot", draft)
        runCurrent()
        gate.complete(Unit)
        runCurrent()
        assertEquals("s1", vm.target().storedSessionId)
        assertSame(draft, vm.target().draft)
    }

    @Test
    fun aSlowBotShortcutCannotReplaceANewerChat() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        gateways.save(home)
        signedIn(home)
        val gate = CompletableDeferred<Unit>()
        val transport = BotTransport(gate)
        botTransport = transport
        transport.ready()
        val vm = viewModel()
        runCurrent()
        links.follow(AppLink.Bot("sample_bot"))
        runCurrent()
        assertEquals(1, transport.lookups)
        vm.newChat()
        runCurrent()
        val chosen = vm.route.value
        gate.complete(Unit)
        runCurrent()
        assertSame(chosen, vm.route.value)

        links.follow(AppLink.Bot("sample_bot"))
        runCurrent()
        assertEquals("s1", assertIs<Route.Chat>(vm.route.value).target.storedSessionId)
    }

    @Test
    fun aBotCallUsesItsPermanentConversationAndBotTitle() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        gateways.save(home)
        signedIn(home)
        ProfileStore(store).set(home.gatewayUrl, "other_chats")
        botTransport = BotTransport()
        botTransport!!.ready()
        val vm = viewModel()
        runCurrent()
        callSettings.update { it.copy(callTargets = mapOf(home.url to CallTarget(profile = "sample_bot", label = "Sample bot"))) }
        repeat(2) {
            links.follow(AppLink.VoiceChat)
            runCurrent()
            val target = assertIs<Route.Chat>(vm.route.value).target
            assertEquals("s1", target.storedSessionId)
            assertEquals("sample_bot", target.profile)
            assertEquals("Personal assistant", target.bot?.label)
            assertEquals("other_chats", target.rememberedIn)
            assertEquals(DraftStart.VoiceChat, assertNotNull(target.draft).start)
        }
    }

    @Test
    fun aSavedBotSessionChoiceRequiresReselectionInsteadOfCallingAnotherChat() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        gateways.save(home)
        signedIn(home)
        val vm = viewModel()
        runCurrent()
        callSettings.update { it.copy(callTargets = mapOf(home.url to CallTarget(profile = "sample_bot", sessionId = "s1"))) }
        val before = vm.route.value
        links.follow(AppLink.VoiceChat)
        runCurrent()
        assertEquals(before, vm.route.value)
        assertNotNull(vm.callError.value)
    }

    @Test
    fun unavailableTargetsAndNavigationDuringLookupNeverStartAFallbackCall() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        gateways.save(home)
        signedIn(home)
        botTransport = BotTransport()
        botTransport!!.ready()
        val vm = viewModel()
        runCurrent()
        val before = vm.route.value
        for (target in listOf(CallTarget(sessionId = "s1"), CallTarget(profile = "removed"), CallTarget(profile = " "), CallTarget(profile = "sample_bot", sessionId = "s1"))) {
            sessionStatus = HttpStatusCode.NotFound
            callSettings.update { it.copy(callTargets = mapOf(home.url to target)) }
            links.follow(AppLink.VoiceChat)
            runCurrent()
            assertEquals(before, vm.route.value)
            assertNotNull(vm.callError.value)
        }
        sessionStatus = HttpStatusCode.OK
        sessionGate = CompletableDeferred()
        callSettings.update { it.copy(callTargets = mapOf(home.url to CallTarget(sessionId = "s1"))) }
        links.follow(AppLink.VoiceChat)
        runCurrent()
        assertTrue(vm.openingCall.value)
        profileGate = CompletableDeferred()
        vm.switchProfile("sample_bot")
        runCurrent()
        val navigated = vm.route.value
        sessionGate!!.complete(Unit)
        runCurrent()
        assertEquals(navigated, vm.route.value)
        assertNull(assertIs<Route.Chat>(vm.route.value).target.draft)
        assertNull(vm.callError.value)
        assertFalse(vm.openingCall.value)
        profileGate!!.complete(Unit)
        runCurrent()
        sessionGate = CompletableDeferred()
        links.follow(AppLink.VoiceChat)
        runCurrent()
        links.follow(AppLink.VoiceChat)
        runCurrent()
        assertTrue(vm.openingCall.value)
        val pending = vm.route.value
        vm.cancelPendingCall()
        sessionGate!!.complete(Unit)
        runCurrent()
        assertFalse(vm.openingCall.value)
        assertEquals(pending, vm.route.value)
    }

    @Test
    fun aColdShortcutWaitsForItsSavedTarget() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        gateways.save(home)
        signedIn(home)
        store.put("settings.v1", """{"callTargets":{"${home.url}":{"sessionId":"s1"}}}""")
        val loaded = CompletableDeferred<Unit>()
        val delayed = object : KeyValueStore by store {
            override suspend fun get(key: String): String? {
                if (key == "settings.v1") loaded.await()
                return store.get(key)
            }
        }
        val vm = viewModel(SettingsStore(delayed, backgroundScope))
        links.follow(AppLink.VoiceChat)
        runCurrent()
        assertNull(assertIs<Route.Chat>(vm.route.value).target.draft)
        loaded.complete(Unit)
        runCurrent()
        assertEquals("s1", assertIs<Route.Chat>(vm.route.value).target.storedSessionId)
    }

    @Test
    fun freshCallResolutionWinsOverCachedBotChatBeforeNormalFollowingResumes() = runTest {
        val vm = viewModel()
        val target = ChatTarget(home, "fresh", "Sample", draft = ComposeDraft(start = DraftStart.VoiceChat))
        assertFalse(vm.shouldFollowBotChat(target, null))
        assertFalse(vm.shouldFollowBotChat(target, BotSession(id = "cached")))
        assertFalse(vm.shouldFollowBotChat(target, BotSession(id = "fresh")))
        assertTrue(vm.shouldFollowBotChat(target, BotSession(id = "moved_again")))
        assertTrue(vm.shouldFollowBotChat(target.copy(readUpTo = 1_000.0), BotSession(id = "moved_again")))
        assertTrue(vm.shouldFollowBotChat(target.copy(draft = null), BotSession(id = "cached")))
    }

    @Test
    fun aNewCallDoesNotInheritAnEarlierCallsRosterGuard() = runTest {
        val vm = viewModel()
        val previous = ChatTarget(home, "previous_call", "Sample", draft = ComposeDraft(start = DraftStart.VoiceChat))
        assertFalse(vm.shouldFollowBotChat(previous, BotSession(id = "previous_call")))
        val target = previous.copy(storedSessionId = "fresh")
        assertFalse(vm.shouldFollowBotChat(target, BotSession(id = "cached")))
        assertFalse(vm.shouldFollowBotChat(target, BotSession(id = "fresh")))
        assertFalse(viewModel().shouldFollowBotChat(target, BotSession(id = "cached")))
    }

    @Test
    fun aCallShowsItsConversationOnceEvenWhenResolvedBeforeHomeIsMounted() = runTest {
        val vm = viewModel()
        val target = ChatTarget(home, "s1", "Sample", draft = ComposeDraft(start = DraftStart.VoiceChat))
        assertFalse(vm.consumeCallNavigation(target.copy(draft = null)))
        assertTrue(vm.consumeCallNavigation(target))
        assertFalse(vm.consumeCallNavigation(target))
        assertFalse(vm.consumeCallNavigation(target.copy(readUpTo = 1_000.0)))
        assertTrue(vm.consumeCallNavigation(target.copy(nonce = target.nonce + 1)))
        assertTrue(viewModel().consumeCallNavigation(target))
    }

    @Test
    fun opensTheGatewayInUseWhereItWasLeft() = runTest {
        gateways.save(home)
        gateways.save(work)
        signedIn(work)
        lastChats.set(work.gatewayUrl, LastChat("s1", "Report"))

        val chat = viewModel().awaitChat(work)

        assertEquals("s1", chat.target.storedSessionId)
    }

    @Test
    fun switchingKeepsBothSignedInAndReopensEachOnesChat() = runTest {
        gateways.save(home)
        gateways.save(work)
        signedIn(home)
        signedIn(work)
        lastChats.set(home.gatewayUrl, LastChat("h1"))
        val vm = viewModel()
        vm.awaitChat(work)

        vm.switchGateway(home)

        assertEquals("h1", vm.awaitChat(home).target.storedSessionId)
        assertEquals(home, gateways.current())
        assertEquals(setOf(home.url, work.url), vm.gatewayChoices.first { it.signedIn.size == 2 }.signedIn)
    }

    @Test
    fun twoAddressesCanBeSavedAsOneMachineAndTakenApart() = runTest {
        gateways.save(home)
        gateways.save(work)
        signedIn(work)
        val vm = viewModel()
        vm.awaitChat(work)

        vm.setSameMachine(home, work)
        val grouped = vm.gatewayChoices.first { it.list.sameMachine(home.url).isNotEmpty() }.list
        assertEquals(listOf(work.url), grouped.sameMachine(home.url).map { it.url })

        vm.setSameMachine(work, null)
        assertTrue(vm.gatewayChoices.first { it.list.gateways.all { g -> g.group == null } }.list.sameMachine(home.url).isEmpty())
    }

    @Test
    fun switchingToASignedOutGatewayAsksToSignIn() = runTest {
        gateways.save(home)
        gateways.save(work)
        signedIn(work)
        val vm = viewModel()
        vm.awaitChat(work)

        vm.switchGateway(home)

        val signIn = vm.awaitSignIn(home)
        assertFalse(signIn.adding)
        // Back on a saved gateway's sign-in leaves the app rather than forgetting it.
        assertFalse(vm.back())
    }

    @Test
    fun aNewGatewayIsSavedOnlyOnceSignedIn() = runTest {
        gateways.save(home)
        signedIn(home)
        val vm = viewModel()
        vm.awaitChat(home)

        vm.addGateway()
        assertEquals(Route.Connect(canCancel = true), vm.route.first { it is Route.Connect })
        vm.onGatewayChosen(work)
        assertTrue(vm.awaitSignIn(work).adding)
        assertEquals(listOf(home), gateways.all().gateways)

        signedIn(work)
        vm.onSignedIn(work)

        vm.awaitChat(work)
        assertEquals(listOf(home, work), gateways.all().gateways)
        assertEquals(work, gateways.current())
        assertEquals(home, gateways.all().primary)
    }

    @Test
    fun backingOutOfAddingReturnsToTheGatewayInUse() = runTest {
        gateways.save(home)
        signedIn(home)
        val vm = viewModel()
        vm.awaitChat(home)
        vm.addGateway()
        vm.route.first { it is Route.Connect }
        vm.onGatewayChosen(work)
        vm.awaitSignIn(work)

        assertTrue(vm.back())
        assertEquals(Route.Connect(canCancel = true), vm.route.first { it is Route.Connect })
        assertTrue(vm.back())

        vm.awaitChat(home)
        assertEquals(listOf(home), gateways.all().gateways)
    }

    @Test
    fun enteringASavedSignedOutAddressStillBacksOutToAdding() = runTest {
        gateways.save(home)
        gateways.save(work)
        signedIn(work)
        val vm = viewModel()
        vm.awaitChat(work)

        vm.addGateway()
        vm.route.first { it is Route.Connect }
        vm.onGatewayChosen(home)
        assertTrue(vm.awaitSignIn(home).adding)

        // Back goes to the add screen, not out of the app.
        assertTrue(vm.back())
        assertEquals(Route.Connect(canCancel = true), vm.route.first { it is Route.Connect })
        assertTrue(vm.back())
        vm.awaitChat(work)
    }

    @Test
    fun enteringASavedSignedInAddressJustSwitchesToIt() = runTest {
        gateways.save(home)
        gateways.save(work)
        signedIn(home)
        signedIn(work)
        val vm = viewModel()
        vm.awaitChat(work)

        vm.addGateway()
        vm.route.first { it is Route.Connect }
        vm.onGatewayChosen(home)

        vm.awaitChat(home)
    }

    @Test
    fun aPickedClientCertificateIsSavedWithItsGateway() = runTest {
        gateways.save(home)
        signedIn(home)
        val vm = viewModel()
        vm.awaitChat(home)

        vm.setClientCert(home, "homelab-cert")
        gateways.list.first { it.gateways.singleOrNull()?.clientCertAlias == "homelab-cert" }

        vm.setClientCert(home, null)
        gateways.list.first { it.gateways.singleOrNull()?.clientCertAlias == null }
    }

    @Test
    fun aSavedGatewaysCertificateIsNotShadowedByAPendingPick() = runTest {
        // A pending pick wins over every saved gateway on its host, so setting a saved one must drop it,
        // never write one: otherwise this alias would reach the host's other gateways until a restart.
        val certs = ClientCertAliases()
        certs.set(home.gatewayUrl.host, "stale-pick")
        val changed = CompletableDeferred<String>()
        certs.onChanged { changed.complete(it) }
        gateways.save(home)
        signedIn(home)
        val vm = viewModel(certs = certs)
        vm.awaitChat(home)

        vm.setClientCert(home, "homelab-cert")

        assertEquals(home.gatewayUrl.host, changed.await(), "the engine hears of the change")
        assertNull(certs.get(home.gatewayUrl.host))
        assertEquals("homelab-cert", clientCertAliasFor(home.gatewayUrl.host, certs, gateways.all().gateways))
    }

    @Test
    fun removingAGatewayWithACertificateTellsTheEngine() = runTest {
        val certs = ClientCertAliases()
        val changed = CompletableDeferred<String>()
        certs.onChanged { changed.complete(it) }
        val withCert = home.copy(clientCertAlias = "homelab-cert")
        gateways.save(withCert)
        signedIn(withCert)
        val vm = viewModel(certs = certs)
        vm.awaitChat(withCert)

        vm.removeGateway(withCert)

        assertEquals(home.gatewayUrl.host, changed.await(), "no connection made with the removed certificate is reused")
    }

    @Test
    fun cancellingAnAddForgetsItsPendingPick() = runTest {
        // An abandoned pick would shadow the saved gateways on its host until restart.
        val certs = ClientCertAliases()
        gateways.save(home)
        signedIn(home)
        val vm = viewModel(certs = certs)
        vm.awaitChat(home)
        vm.addGateway()
        certs.set(home.gatewayUrl.host, "abandoned-pick")
        val changed = CompletableDeferred<String>()
        certs.onChanged { changed.complete(it) }

        vm.cancelAddGateway()

        changed.await()
        assertNull(certs.get(home.gatewayUrl.host))
    }

    @Test
    fun removingTheGatewayInUseSignsOutAndMovesToThePrimary() = runTest {
        gateways.save(home)
        gateways.save(work)
        signedIn(home)
        signedIn(work)
        val vm = viewModel()
        vm.awaitChat(work)

        vm.removeGateway(work)

        vm.awaitChat(home)
        assertEquals(listOf(home), gateways.all().gateways)
        assertFalse(auth.hasStoredSession(work.gatewayUrl))
        assertTrue(auth.hasStoredSession(home.gatewayUrl))
    }

    @Test
    fun removingAGatewayForgetsItsAccessTokenUnlessItsHostIsStillSaved() = runTest {
        val workAgain = SavedGateway("https://hermes.work.example/other")
        val token = AccessToken("id.access", "secret")
        gateways.save(work)
        gateways.save(workAgain)
        gateways.save(home)
        access.set(work.gatewayUrl.host, token)
        signedIn(home)
        val vm = viewModel()
        vm.awaitChat(home)

        vm.removeGateway(work)
        gateways.list.first { it.gateways.size == 2 }
        assertEquals(token, access.get(work.gatewayUrl.host), "another saved gateway still uses the host")

        vm.removeGateway(workAgain)
        gateways.list.first { it.gateways.size == 1 }
        assertNull(access.get(work.gatewayUrl.host))
    }

    @Test
    fun launchForgetsAccessTokensOfAddressesNeverSignedInTo() = runTest {
        val token = AccessToken("id.access", "secret")
        val pangolin = PangolinAccessToken("p-id", "p-secret")
        gateways.save(work)
        signedIn(work)
        access.set(work.gatewayUrl.host, token)
        access.set("typo.example.com", token)
        access.setPangolin(work.gatewayUrl.host, pangolin)
        access.setPangolin("typo.example.com", pangolin)

        viewModel().awaitChat(work)

        assertEquals(token, access.get(work.gatewayUrl.host))
        assertNull(access.get("typo.example.com"))
        assertEquals(pangolin, access.getPangolin(work.gatewayUrl.host))
        assertNull(access.getPangolin("typo.example.com"))
    }

    @Test
    fun removingTheLastGatewayGoesBackToConnect() = runTest {
        gateways.save(home)
        signedIn(home)
        val vm = viewModel()
        vm.awaitChat(home)

        vm.removeGateway(home)

        assertEquals(Route.Connect(canCancel = false), vm.route.first { it is Route.Connect })
        assertNull(gateways.current())
    }

    @Test
    fun signingOutKeepsTheGatewaySaved() = runTest {
        gateways.save(home)
        signedIn(home)
        val vm = viewModel()
        vm.awaitChat(home)

        vm.signOut()

        assertIs<Route.SignIn>(vm.awaitSignIn(home))
        assertEquals(listOf(home), gateways.all().gateways)
        assertTrue(vm.gatewayChoices.first { it.signedIn.isEmpty() }.signedIn.isEmpty())
    }

    @Test
    fun removingAGatewayForgetsTheChatsSavedFromIt() = runTest {
        gateways.save(home)
        signedIn(home)
        cache.saveList(home.gatewayUrl, null, SessionListFilter.Recent, listOf(SessionSummary("a")))
        val vm = viewModel()
        vm.awaitChat(home)

        vm.removeGateway(home)
        vm.route.first { it is Route.Connect }

        assertNull(cache.savedList(home.gatewayUrl, null, SessionListFilter.Recent))
    }

    @Test
    fun signingOutForgetsTheChatsSavedFromThatGateway() = runTest {
        gateways.save(home)
        signedIn(home)
        val other = SavedGateway("https://other.example.ts.net")
        cache.saveList(home.gatewayUrl, null, SessionListFilter.Recent, listOf(SessionSummary("a")))
        cache.saveList(other.gatewayUrl, null, SessionListFilter.Recent, listOf(SessionSummary("b")))
        val vm = viewModel()
        vm.awaitChat(home)

        vm.signOut()
        vm.awaitSignIn(home)

        assertNull(cache.savedList(home.gatewayUrl, null, SessionListFilter.Recent))
        assertNotNull(cache.savedList(other.gatewayUrl, null, SessionListFilter.Recent))
    }

    @Test
    fun signingOutForgetsWhichProfilesThatGatewayHad() = runTest {
        gateways.save(home)
        signedIn(home)
        val other = SavedGateway("https://other.example.ts.net")
        val here = AllProfilesGateway(on = true, profiles = listOf(KnownProfile("default"), KnownProfile("secret")), launch = "default")
        listPrefs.edit { it.copy(allProfiles = AllProfilesPrefs(byGateway = mapOf(home.gatewayUrl.value to here, other.gatewayUrl.value to here))) }
        val vm = viewModel()
        vm.awaitChat(home)
        val session = lastConnection.session.value

        vm.signOut()
        vm.awaitSignIn(home)

        assertEquals(mapOf(home.gatewayUrl.value to AllProfilesGateway(on = true), other.gatewayUrl.value to here), listPrefs.read().allProfiles.byGateway)
        assertEquals(session + 1, lastConnection.session.value)
    }

    @Test
    fun howTheChatsAreListedIsKnownBeforeTheFirstScreenShows() = runTest {
        gateways.save(home)
        signedIn(home)
        val gate = CompletableDeferred<Unit>()
        listPrefsGate = gate
        val vm = viewModel()
        assertEquals(Route.Loading, vm.route.value)

        gate.complete(Unit)
        vm.awaitChat(home)
    }

    @Test
    fun whoeverSignsInAfterASignInRanOutGetsNothingOfTheListOfAllProfiles() = runTest {
        gateways.save(home)
        signedIn(home)
        val other = SavedGateway("https://other.example.ts.net")
        val here = AllProfilesGateway(on = true, profiles = listOf(KnownProfile("default"), KnownProfile("secret")), launch = "default")
        listPrefs.edit { it.copy(allProfiles = AllProfilesPrefs(byGateway = mapOf(home.gatewayUrl.value to here, other.gatewayUrl.value to here))) }
        val filters = listOf(SessionListFilter.Chats, SessionListFilter.ScheduledRuns)
        for (gateway in listOf(home, other)) for (filter in filters) cache.saveList(gateway.gatewayUrl, "secret", filter, listOf(SessionSummary("theirs")))
        val vm = viewModel()
        vm.awaitChat(home)

        vm.onSessionExpired()
        vm.awaitSignIn(home)
        vm.onSignedIn(home)
        vm.awaitChat(home)

        assertEquals(mapOf(home.gatewayUrl.value to AllProfilesGateway(on = true), other.gatewayUrl.value to here), listPrefs.read().allProfiles.byGateway)
        for (filter in filters) {
            assertNull(cache.savedList(home.gatewayUrl, "secret", filter))
            assertNotNull(cache.savedList(other.gatewayUrl, "secret", filter))
        }
    }

    @Test
    fun signingInOverAnOpenGatewayStartsANewSession() = runTest {
        gateways.save(home)
        signedIn(home)
        val vm = viewModel()
        vm.awaitChat(home)
        val session = lastConnection.session.value
        // Added again by its address, by somebody else perhaps.
        vm.addGateway()
        vm.route.first { it is Route.Connect }
        vm.onSignedIn(home)
        vm.awaitChat(home)
        assertEquals(session + 1, lastConnection.session.value)
    }

    @Test
    fun aCurrentPushLinkOpensOnlyItsNamedBotSession() = runTest {
        gateways.save(home)
        signedIn(home)
        val app = viewModel()
        app.awaitChat(home)
        links.openOwnedBot("worker", "Worker", "push-session", current = { true })
        val target = assertIs<Route.Chat>(app.route.value).target
        assertEquals(home, target.gateway)
        assertEquals("worker", target.profile)
        assertEquals("push-session", target.storedSessionId)
        assertNull(links.pending.value)
    }

    @Test
    fun aQueuedPushLinkIsDroppedIfItsOwnerChangedBeforeReturningFromSignIn() = runTest {
        gateways.save(home)
        signedIn(home)
        val app = viewModel()
        app.awaitChat(home)
        var owned = true
        app.addGateway()
        app.onGatewayChosen(work)
        assertIs<Route.SignIn>(app.route.value)
        links.openOwnedBot("worker", "Worker", "push-session", current = { owned })
        owned = false
        app.cancelAddGateway()
        val restored = app.awaitChat(home)
        assertFalse(restored.target.storedSessionId == "push-session")
        assertNull(links.pending.value)
    }

    @Test
    fun aPushLinkRechecksOwnershipAfterReadingItsLastSeenState() = runTest {
        gateways.save(home)
        signedIn(home)
        val app = viewModel()
        val before = app.awaitChat(home)
        var owned = true
        val gate = CompletableDeferred<Unit>()
        pushSeenGate = gate
        links.openOwnedBot("worker", "Worker", "push-session", current = { owned })
        assertSame(before, app.route.value)
        owned = false
        gate.complete(Unit)
        assertSame(before, app.route.value)
        assertNull(links.pending.value)
    }

    @Test
    fun aChatOpenedFromANotificationStartsWhereItWasLastRead() = runTest {
        gateways.save(home)
        signedIn(home)
        val app = viewModel()
        app.awaitChat(home)
        seen.markSeen(home.gatewayUrl, SessionSummary("s9", lastActive = 1_200.0))

        links.open("s9", "Report")
        val chat = app.route.first { it is Route.Chat && it.target.storedSessionId == "s9" } as Route.Chat

        // The same last look the chat list would give, so the "New messages" line goes in the same place.
        assertEquals(1_200.0, chat.target.readUpTo)
    }

    @Test
    fun aChatNeverOpenedOnThisPhoneCountsFromWhenTrackingBegan() = runTest {
        gateways.save(home)
        signedIn(home)
        val app = viewModel()
        app.awaitChat(home)

        links.open("s7", "Report")
        val chat = app.route.first { it is Route.Chat && it.target.storedSessionId == "s7" } as Route.Chat

        assertEquals(1_000.0, chat.target.readUpTo)
    }

    /** Opens the chat [id] as its notification does, [origin] being whose it says that is. */
    private suspend fun AppViewModel.tapped(id: String, origin: ChatOrigin?): ChatTarget {
        links.open(id, "Report", origin)
        links.pending.first { it == null }
        return route.first { it is Route.Chat && it.target.storedSessionId == id && it.target.readUpTo != null }.let { (it as Route.Chat).target }
    }

    private fun SavedGateway.chatOf(profile: String?, id: String, launch: Boolean = false) = ChatOrigin(StoredChat(gatewayUrl, profile, id), launch)

    @Test
    fun aNotificationsChatOpensInItsProfileAndTheListOfOneProfileStays() = runTest {
        gateways.save(home)
        signedIn(home)
        lastChats.set(home.gatewayUrl, LastChat("s9", "Report"))
        ProfileStore(store).set(home.gatewayUrl, "research")
        lastChats.set(home.gatewayUrl, LastChat("s9", "Report"), "research")
        val app = viewModel()
        app.awaitChat(home)
        seen.markSeen(home.gatewayUrl, SessionSummary("s9", lastActive = 1_200.0), "work")

        // A chat of the same id is open: a profile imported from another's export has its ids.
        assertEquals(ChatTarget(home, "s9", "Report", profile = "work", readUpTo = 1_200.0), app.tapped("s9", home.chatOf("work", "s9")))
        // Nor is that one the launch profile's of this id, told of before its name was known.
        assertNull(app.tapped("s9", home.chatOf(null, "s9", launch = true)).profile)
        // The launch profile's goes by its name, whoever the gateway runs as by now, and what is kept of it by none.
        assertEquals("default" to null, app.tapped("s8", home.chatOf("default", "s8", launch = true)).let { it.profile to it.keptIn })
        // Where its name isn't known, it's whoever the gateway runs as.
        assertNull(app.tapped("s7", home.chatOf(null, "s7", launch = true)).profile)

        // The sidebar still lists the profile it did, which is where a new chat goes and one that nothing is known of.
        assertEquals("research", app.chatsProfile.value)
        assertEquals("research", ProfileStore(store).get(home.gatewayUrl))
        assertEquals("research", app.tapped("s6", null).profile)
        app.newChat()
        assertEquals("research", app.target().profile)
    }

    /** The launch profile's chat s9 on screen, opened by no name on a gateway that runs as the profile [name]. */
    private suspend fun TestScope.leftOpenOnAGatewayRunningAs(name: String): AppViewModel {
        gateways.save(home)
        signedIn(home)
        lastChats.set(home.gatewayUrl, LastChat("s9", "Report"))
        botTransport = BotTransport(runsAs = name).also { it.ready() }
        val app = viewModel()
        assertNull(app.awaitChat(home).target.profile)
        chatHost.open(home.gatewayUrl, "s9", "Report").state.first { it.runtimeSessionId != null }
        return app
    }

    @Test
    fun theChatLeftOpenByNoNameIsTheOneItsNotificationNames() = runTest {
        val app = leftOpenOnAGatewayRunningAs("default")
        assertNull(app.tapped("s9", home.chatOf("default", "s9", launch = true)).profile)
    }

    @Test
    fun theChatLeftOpenByNoNameIsNobodysWhileTheGatewayIsOutOfReach() = runTest {
        val app = leftOpenOnAGatewayRunningAs("default")
        // It may be on its way back as another profile, and the open chat would go on as that one's.
        lastConnection.stop()
        assertEquals("default" to null, app.tapped("s9", home.chatOf("default", "s9", launch = true)).let { it.profile to it.keptIn })
    }

    @Test
    fun theChatLeftOpenIsNotTheNotificationsOnceTheGatewayRunsAsAnotherProfile() = runTest {
        val app = leftOpenOnAGatewayRunningAs("research")
        assertEquals("default" to null, app.tapped("s9", home.chatOf("default", "s9", launch = true)).let { it.profile to it.keptIn })
    }

    @Test
    fun aNotificationsChatOpensAsInTheListOfAllProfiles() = runTest {
        gateways.save(home)
        signedIn(home)
        // The gateway runs as another profile than it did when this device first kept anything of it.
        listPrefs.edit {
            it.copy(allProfiles = AllProfilesPrefs(byGateway = mapOf(home.url to AllProfilesGateway(on = true, profiles = listOf(KnownProfile("default"), KnownProfile("work")), launch = "default"))))
        }
        val app = viewModel()
        app.awaitChat(home)
        assertEquals("work" to "work", app.tapped("s1", home.chatOf("work", "s1", launch = true)).let { it.profile to it.keptIn })
        // The next new chat is there too, as after opening it in the list.
        assertEquals("work", app.chatsProfile.value)
        assertEquals("default" to null, app.tapped("s1", home.chatOf("default", "s1")).let { it.profile to it.keptIn })
        assertNull(app.chatsProfile.value)

        // The one left open stays as it was opened.
        val open = app.target()
        assertEquals(open, app.tapped("s1", home.chatOf("default", "s1", launch = true)))
    }

    @Test
    fun aNotificationOfAnotherGatewayOpensNothingHere() = runTest {
        gateways.save(home)
        gateways.save(work)
        gateways.select(home.url)
        signedIn(home)
        lastChats.set(home.gatewayUrl, LastChat("s9", "Report"))
        val app = viewModel()
        app.awaitChat(home)
        // Its chat's id may be another chat's here.
        links.open("s6", "Report", work.chatOf("ops", "s6"))
        links.pending.first { it == null }
        assertEquals("s9", app.target().storedSessionId)
        // Another address of the same machine has the same chats.
        gateways.setGroup(home.url, work.url)
        assertEquals("ops" to home.url, app.tapped("s6", work.chatOf("ops", "s6")).let { it.profile to it.gateway.url })
    }

    @Test
    fun aNotificationsChatDoesntOpenOverTheSignInThatRanOutMeanwhile() = runTest {
        gateways.save(home)
        signedIn(home)
        lastChats.set(home.gatewayUrl, LastChat("s9", "Report"))
        // The open one again, and another, of a profile whose read marks aren't at hand yet either.
        for (chat in listOf(home.chatOf(null, "s9", launch = true), home.chatOf("work", "s8"))) {
            val app = viewModel()
            app.awaitChat(home)
            val gate = CompletableDeferred<Unit>()
            pushSeenGate = gate
            links.open(chat.chat.id, "Report", chat)
            links.pending.first { it == null }
            app.onSessionExpired()
            gate.complete(Unit)
            assertIs<Route.SignIn>(app.route.value)
            signedIn(home)
        }
    }

    @Test
    fun aNotificationForTheChatLeftOpenPlacesTheLineInIt() = runTest {
        gateways.save(home)
        signedIn(home)
        lastChats.set(home.gatewayUrl, LastChat("s9", "Report"))
        val app = viewModel()
        assertEquals("s9", app.awaitChat(home).target.storedSessionId)
        // The user left the app on this chat; a reply came in and its notification was tapped.
        seen.markLooked(home.gatewayUrl, "s9", at = 1_300.0)

        links.open("s9", "Report")
        val chat = app.route.first { it is Route.Chat && it.target.readUpTo != null } as Route.Chat

        assertEquals("s9", chat.target.storedSessionId)
        assertEquals(1_300.0, chat.target.readUpTo)
    }

    @Test
    fun aReportChatOfAnotherGatewayOpensNothing() = runTest {
        gateways.save(home)
        signedIn(home)
        val app = viewModel()
        val before = app.awaitChat(home)

        // The app moved to home while work's report was being read: neither its stored chat nor a new one opens.
        assertFalse(app.openReportChat(ReportChat(work.gatewayUrl.value, "default", "Briefing", storedSessionId = "r1"), launch = "default"))
        assertFalse(app.openReportChat(ReportChat(work.gatewayUrl.value, "default", "Briefing", draft = ComposeDraft(text = "About this")), launch = "default"))

        assertSame(before, app.route.value)
    }

    @Test
    fun aReportChatOpenedWhileACallIsLookedUpEndsTheLookup() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        gateways.save(home)
        signedIn(home)
        val vm = viewModel()
        runCurrent()
        sessionGate = CompletableDeferred()
        callSettings.update { it.copy(callTargets = mapOf(home.url to CallTarget(sessionId = "s1"))) }
        links.follow(AppLink.VoiceChat)
        runCurrent()
        assertTrue(vm.openingCall.value)

        assertTrue(vm.openReportChat(ReportChat(home.gatewayUrl.value, "default", "Briefing", storedSessionId = "r1"), launch = "default"))
        assertFalse(vm.openingCall.value)
        sessionGate!!.complete(Unit)
        runCurrent()
        // The report's chat stays: the call looked up before it doesn't take its place.
        assertEquals("r1", assertIs<Route.Chat>(vm.route.value).target.storedSessionId)
        assertFalse(vm.openingCall.value)
    }

    @Test
    fun aReportChatAlreadyOpenInItsProfileStaysAsItIs() = runTest {
        gateways.save(home)
        signedIn(home)
        lastChats.set(home.gatewayUrl, LastChat("r1", "Briefing"))
        val app = viewModel()
        val open = app.awaitChat(home)
        assertEquals("r1", open.target.storedSessionId)
        assertNull(open.target.profile)

        assertTrue(app.openReportChat(ReportChat(home.gatewayUrl.value, "default", "Briefing", storedSessionId = "r1"), launch = "default"))
        assertSame(open, app.route.value)

        // The same session id in another profile is another chat, so it opens.
        assertTrue(app.openReportChat(ReportChat(home.gatewayUrl.value, "work", "Briefing", storedSessionId = "r1"), launch = "default"))
        val other = assertIs<Route.Chat>(app.route.value).target
        assertEquals("r1", other.storedSessionId)
        assertEquals("work", other.profile)
    }

    @Test
    fun aReportChatOpensInTheProfileWhoseJobRan() = runTest {
        gateways.save(home)
        signedIn(home)
        val app = viewModel()
        app.awaitChat(home)
        fun opened(chat: ReportChat, launch: String?): ChatTarget {
            assertTrue(app.openReportChat(chat, launch))
            return assertIs<Route.Chat>(app.route.value).target
        }

        // The run's stored chat: on the launch profile's own job it's one of its chats (no profile named).
        val launchJob = opened(ReportChat(home.gatewayUrl.value, "default", "Briefing", storedSessionId = "r1"), launch = "default")
        assertEquals("r1", launchJob.storedSessionId)
        assertEquals("Briefing", launchJob.title)
        assertNull(launchJob.profile)
        assertEquals("work", opened(ReportChat(home.gatewayUrl.value, "work", "Sales", storedSessionId = "r2"), launch = "default").profile)
        // The launch profile unknown: the owner is named rather than guessed.
        assertEquals("default", opened(ReportChat(home.gatewayUrl.value, "default", "Briefing", storedSessionId = "r3"), launch = null).profile)

        // No stored chat: a new one in that profile, starting with the report.
        val draft = ComposeDraft(text = "About this report", start = DraftStart.Typing)
        val fresh = opened(ReportChat(home.gatewayUrl.value, "work", "Sales", draft = draft), launch = "default")
        assertNull(fresh.storedSessionId)
        assertEquals("work", fresh.profile)
        assertEquals(draft, fresh.draft)
        // Another ask about a report is another new chat, not the one just opened.
        val again = opened(ReportChat(home.gatewayUrl.value, "default", "Briefing", draft = draft), launch = "default")
        assertNull(again.storedSessionId)
        assertNull(again.profile)
        assertTrue(again.nonce > fresh.nonce)
    }

    @Test
    fun aReportChatOfTheLaunchProfileIsNamedWhileAnotherProfilesChatsAreShown() = runTest {
        gateways.save(home)
        signedIn(home)
        ProfileStore(store).set(home.gatewayUrl, "work")
        val app = viewModel()
        assertEquals("work", app.awaitChat(home).target.profile)

        assertTrue(app.openReportChat(ReportChat(home.gatewayUrl.value, "default", "Briefing", storedSessionId = "r1"), launch = "default"))
        assertEquals("default", assertIs<Route.Chat>(app.route.value).target.profile)
        assertTrue(app.openReportChat(ReportChat(home.gatewayUrl.value, "work", "Sales", storedSessionId = "r2"), launch = "default"))
        assertEquals("work", assertIs<Route.Chat>(app.route.value).target.profile)
    }

    private fun AppViewModel.target() = assertIs<Route.Chat>(route.value).target

    @Test
    fun aNewChatStartsInTheProjectTheLastOneWasStartedIn() = runTest {
        gateways.save(home)
        signedIn(home)
        val app = viewModel()
        assertNull(app.awaitChat(home).target.cwd)

        // Started from a project in the list: that's the one the next new chat starts in.
        app.newChat(cwd = "/srv/site")
        assertEquals("/srv/site", app.target().cwd)
        app.newChat()
        assertEquals("/srv/site", app.target().cwd)

        // Home picked on the greeting: the next one has no project either.
        app.pickProject(null)
        assertNull(app.target().cwd)
        app.newChat()
        assertNull(app.target().cwd)

        // Turned off, a new chat starts with no project whatever was used last.
        app.pickProject("/srv/site")
        callSettings.update { it.copy(useLastProject = false) }
        app.newChat()
        assertNull(app.target().cwd)
    }

    @Test
    fun theLastProjectIsKeptPerProfile() = runTest {
        gateways.save(home)
        signedIn(home)
        val app = viewModel()
        app.awaitChat(home)
        callSettings.settings.filterNotNull().first()
        app.newChat(cwd = "/srv/site")

        app.switchProfile("work", fresh = true)
        val work = app.route.first { it is Route.Chat && it.target.profile == "work" } as Route.Chat
        assertNull(work.target.cwd)
        app.pickProject("/srv/work")

        app.switchProfile(null, fresh = true)
        assertEquals("/srv/site", (app.route.first { it is Route.Chat && it.target.profile == null } as Route.Chat).target.cwd)
        app.switchProfile("work", fresh = true)
        assertEquals("/srv/work", (app.route.first { it is Route.Chat && it.target.profile == "work" } as Route.Chat).target.cwd)
    }

    @Test
    fun pickingAProjectMovesOnlyAnUntouchedNewChat() = runTest {
        gateways.save(home)
        signedIn(home)
        val app = viewModel()
        app.awaitChat(home)
        app.newChat(ComposeDraft(text = "Shared text"))
        val fresh = app.target()

        app.pickProject("/srv/site")
        val moved = app.target()
        assertEquals("/srv/site", moved.cwd)
        // The same new chat, its shared text already in the composer, so not given a second time.
        assertEquals(fresh.nonce, moved.nonce)
        assertNull(moved.draft)

        app.openSession("s1", "Planning")
        val stored = app.route.value
        app.pickProject("/srv/other")
        assertSame(stored, app.route.value)
    }

    @Test
    fun aShareWithNoChatNamedWaitsForTheOneTheUserPicks() = runTest {
        gateways.save(home)
        signedIn(home)
        val app = viewModel()
        app.awaitChat(home)
        val draft = ComposeDraft(text = "Look at this")

        links.share(draft)
        runCurrent()

        // Nothing opened with it: the open chat stays as it was, and the share waits for a chat to be picked.
        assertEquals(draft, app.sharePicker.value)
        assertNull(app.target().draft)

        app.shareInto("s1", "Planning")
        runCurrent()
        val target = app.target()
        assertEquals("s1", target.storedSessionId)
        assertEquals("Look at this", target.draft?.text)
        assertNull(app.sharePicker.value)
    }

    @Test
    fun aSharePickedForANewChatOpensOneWithIt() = runTest {
        gateways.save(home)
        signedIn(home)
        val app = viewModel()
        app.awaitChat(home)
        val draft = ComposeDraft(text = "Look at this")
        links.share(draft)
        runCurrent()

        app.shareToNewChat()
        runCurrent()

        val target = app.target()
        assertNull(target.storedSessionId)
        assertEquals("Look at this", target.draft?.text)
        assertNull(app.sharePicker.value)
    }

    @Test
    fun aSecondTapOnTheSharesChatOpensNothingMore() = runTest {
        gateways.save(home)
        signedIn(home)
        val app = viewModel()
        app.awaitChat(home)
        links.share(ComposeDraft(text = "Look at this"))
        runCurrent()

        // Tapped twice before the sheet went: the share went with the first tap, so there's no second new chat.
        app.shareToNewChat()
        runCurrent()
        val first = app.target()
        app.shareToNewChat()
        app.shareInto("s1", "Planning")
        runCurrent()

        assertSame(first, app.target())
    }

    @Test
    fun aWaitingShareGoesWithSigningOut() = runTest {
        gateways.save(home)
        signedIn(home)
        val app = viewModel()
        app.awaitChat(home)
        links.share(ComposeDraft(text = "Look at this"))
        runCurrent()

        app.signOut()
        runCurrent()

        assertNull(app.sharePicker.value)
    }

    @Test
    fun aShareDismissedOpensNothing() = runTest {
        gateways.save(home)
        signedIn(home)
        val app = viewModel()
        val before = app.awaitChat(home).target
        links.share(ComposeDraft(text = "Look at this"))
        runCurrent()

        app.dismissShare()
        runCurrent()

        assertNull(app.sharePicker.value)
        assertSame(before, app.target())
    }

    @Test
    fun aNewChatFromHomeInTheListForgetsTheLastProject() = runTest {
        gateways.save(home)
        signedIn(home)
        val app = viewModel()
        app.awaitChat(home)
        app.newChat(cwd = "/srv/site")

        // The list's new chat while Home is selected: Home is a pick too, not "whatever was used last".
        app.newChat(cwd = null, picked = true)
        assertNull(app.target().cwd)
        app.newChat()
        assertNull(app.target().cwd)
    }

    @Test
    fun theFirstChatAtLaunchWaitsForTheLastProject() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        gateways.save(home)
        signedIn(home)
        store.put("settings.v1", """{"lastProjects":{"${home.gatewayUrl.value}":"/srv/site"}}""")
        val loaded = CompletableDeferred<Unit>()
        val delayed = object : KeyValueStore by store {
            override suspend fun get(key: String): String? {
                if (key == "settings.v1") loaded.await()
                return store.get(key)
            }
        }
        val app = viewModel(SettingsStore(delayed, backgroundScope))
        runCurrent()
        // The new chat doesn't wait for the settings…
        val opened = app.awaitChat(home).target
        assertNull(opened.cwd)
        loaded.complete(Unit)
        runCurrent()

        // …and moves to the last project once they're read, still the same new chat.
        val moved = app.target()
        assertEquals("/srv/site", moved.cwd)
        assertEquals(opened.nonce, moved.nonce)
    }

    /** Settings whose stored copy is only read once [loaded] completes. */
    private fun TestScope.slowSettings(loaded: CompletableDeferred<Unit>): SettingsStore {
        val delayed = object : KeyValueStore by store {
            override suspend fun get(key: String): String? {
                if (key == "settings.v1") loaded.await()
                return store.get(key)
            }
        }
        return SettingsStore(delayed, backgroundScope)
    }

    @Test
    fun aChatSharedAtLaunchStartsInTheLastProject() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        gateways.save(home)
        signedIn(home)
        store.put("settings.v1", """{"lastProjects":{"${home.gatewayUrl.value}":"/srv/site"}}""")
        val loaded = CompletableDeferred<Unit>()
        val app = viewModel(slowSettings(loaded))
        runCurrent()
        app.awaitChat(home)

        // Shared before the settings are read: it waits for them rather than opening outside the project…
        app.newChat(ComposeDraft(text = "Look at this", start = DraftStart.Send))
        runCurrent()
        assertNull(app.target().draft)
        loaded.complete(Unit)
        runCurrent()

        // …and opens there with its draft, never moved after it may have sent itself.
        val shared = app.target()
        assertEquals("/srv/site", shared.cwd)
        assertEquals("Look at this", shared.draft?.text)
    }

    @Test
    fun aProjectPickedBeforeTheSettingsAreReadStaysAndKeepsThem() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        gateways.save(home)
        signedIn(home)
        store.put("settings.v1", """{"lastProjects":{"${home.gatewayUrl.value}":"/srv/site"},"pureBlack":true}""")
        val loaded = CompletableDeferred<Unit>()
        val settings = slowSettings(loaded)
        val app = viewModel(settings)
        runCurrent()
        app.awaitChat(home)

        app.pickProject("/srv/other")
        runCurrent()
        loaded.complete(Unit)
        runCurrent()

        // The pick isn't undone by the remembered project arriving late…
        assertEquals("/srv/other", app.target().cwd)
        // …and remembering it kept the rest of the stored settings.
        val read = settings.settings.value!!
        assertTrue(read.pureBlack)
        assertEquals("/srv/other", read.startProject(home.gatewayUrl, null))
    }

    @Test
    fun aFreshSwitchOpensANewChatInsteadOfTheLastOne() = runTest {
        gateways.save(home)
        signedIn(home)
        lastChats.set(home.gatewayUrl, LastChat("w1", "Weekly"), "work")
        val app = viewModel()
        app.awaitChat(home)

        // From the account sheet: back to the profile's last chat.
        app.switchProfile("work")
        assertEquals("w1", (app.route.first { it is Route.Chat && it.target.profile == "work" } as Route.Chat).target.storedSessionId)

        app.switchProfile(null)
        app.route.first { it is Route.Chat && it.target.profile == null }
        // From the greeting's place menu: a new chat there, as the New chat button would open.
        app.switchProfile("work", fresh = true)
        val work = (app.route.first { it is Route.Chat && it.target.profile == "work" } as Route.Chat).target
        assertNull(work.storedSessionId)
    }

    @Test
    fun aGatewaysBackupIsLookedForAfterASignIn() = runTest {
        val app = viewModel()
        assertEquals(Route.Connect(), app.route.first { it !is Route.Loading })
        assertTrue(fileListings.isEmpty())

        signedIn(home)
        app.onSignedIn(home)
        app.awaitChat(home)
        assertEquals(listOf(home.gatewayUrl.host), fileListings.distinct())
    }

    @Test
    fun aGatewaysBackupIsNotLookedForOnLaunchOrOnASwitchToAGatewayStillSignedInTo() = runTest {
        gateways.save(work)
        gateways.save(home)
        signedIn(home)
        signedIn(work)

        // Launch: the gateway in use opens with the sign-in it has.
        val app = viewModel()
        app.awaitChat(home)
        app.switchGateway(work)
        app.awaitChat(work)
        app.switchGateway(home)
        app.awaitChat(home)
        assertTrue(fileListings.isEmpty(), "asked $fileListings")

        // The same app does look once there's a sign-in, so the silence above isn't the fixture's.
        app.onSignedIn(work)
        app.awaitChat(work)
        assertEquals(listOf(work.gatewayUrl.host), fileListings.distinct())
    }

    @Test
    fun aBackupRestoredOnTheConnectPageMovesOnToItsGatewaysSignIn() = runTest {
        val app = viewModel()
        assertEquals(Route.Connect(), app.route.first { it !is Route.Loading })

        // A backup with no gateways in it leaves the connect page where it is.
        app.onBackupRestored()
        assertEquals(Route.Connect(), app.route.value)

        // As a restore saves them: signed out.
        val restored = gateways.save(SavedGateway("https://gateway.test"))
        app.onBackupRestored()
        val signIn = app.route.first { it is Route.SignIn } as Route.SignIn
        assertEquals(restored.url, signIn.gateway.url)
        assertFalse(signIn.adding)
    }

    @Test
    fun aBackupRestoredWhileAddingAGatewayKeepsTheUserWhereTheyAre() = runTest {
        gateways.save(home)
        signedIn(home)
        val app = viewModel()
        app.awaitChat(home)
        app.addGateway()
        assertEquals(Route.Connect(canCancel = true), app.route.first { it is Route.Connect })

        app.onBackupRestored()
        assertEquals(Route.Connect(canCancel = true), app.route.value)
    }

    // Two addresses saved for one machine: a tailnet name, in use, and its local network address.
    private val tailnet = SavedGateway("https://home.example.ts.net", name = "Tailnet")
    private val wifi = SavedGateway("http://192.168.1.20:9119", name = "Home Wi-Fi")

    private suspend fun oneMachine() {
        gateways.save(wifi)
        gateways.save(tailnet)
        gateways.setGroup(wifi.url, tailnet.url)
        signedIn(tailnet)
        signedIn(wifi)
    }

    @Test
    fun anAddressThatStopsAnsweringMovesToTheSameMachinesOtherWhereTheUserWas() = runTest {
        oneMachine()
        ProfileStore(store).set(tailnet.gatewayUrl, "work")
        lastChats.set(tailnet.gatewayUrl, LastChat("s1", "Planning"), "work")
        // The other address was last left on another chat, in another profile.
        lastChats.set(wifi.gatewayUrl, LastChat("w9", "Elsewhere"))
        unreachable += "home.example.ts.net"
        val vm = viewModel()
        assertEquals("s1", vm.awaitChat(tailnet).target.storedSessionId)

        val moved = vm.awaitChat(wifi).target

        // The same chat in the same profile, on the address that answers.
        assertEquals("s1", moved.storedSessionId)
        assertEquals("work", moved.profile)
        assertEquals("work", vm.chatsProfile.value)
        assertEquals(wifi.url, gateways.current()?.url)
        // Not before the window: one attempt failing doesn't move the user.
        assertTrue(testScheduler.currentTime >= GatewayFailover.WINDOW_MS)
        val notice = assertNotNull(vm.failedOver.value)
        assertEquals("Tailnet" to "Home Wi-Fi", notice.from to notice.to)
        vm.dismissFailover()
        assertNull(vm.failedOver.value)
    }

    @Test
    fun whenNeitherAddressAnswersItMovesOnceAndSaysSoOnce() = runTest {
        oneMachine()
        unreachable += setOf("home.example.ts.net", "192.168.1.20")
        val vm = viewModel()
        vm.awaitChat(tailnet)
        val notices = mutableListOf<FailoverNotice>()
        backgroundScope.launch { vm.failedOver.collect { it?.let(notices::add) } }

        vm.awaitChat(wifi)
        testScheduler.advanceTimeBy(20 * GatewayFailover.WINDOW_MS)
        testScheduler.runCurrent()

        // It stays on the address it moved to and keeps retrying there, rather than going back and forth.
        assertEquals(wifi.url, assertIs<Route.Chat>(vm.route.value).gateway.url)
        assertEquals(listOf("Tailnet" to "Home Wi-Fi"), notices.map { it.from to it.to })
    }

    @Test
    fun anAddressInNoGroupKeepsRetrying() = runTest {
        oneMachine()
        gateways.setGroup(tailnet.url, null)
        unreachable += "home.example.ts.net"
        val vm = viewModel()
        vm.awaitChat(tailnet)

        testScheduler.advanceTimeBy(5 * GatewayFailover.WINDOW_MS)
        testScheduler.runCurrent()

        assertEquals(tailnet.url, assertIs<Route.Chat>(vm.route.value).gateway.url)
        assertNull(vm.failedOver.value)
    }

    @Test
    fun aLateAnswerFromTheAddressMovedAwayFromIsDropped() = runTest {
        oneMachine()
        store.put("settings.v1", """{"callTargets":{"${tailnet.url}":{"sessionId":"s1","label":"Planning"}}}""")
        unreachable += "home.example.ts.net"
        sessionGate = CompletableDeferred()
        val vm = viewModel()
        vm.awaitChat(tailnet)
        // A call shortcut is still looking its chat up on the old address when the app moves.
        links.follow(AppLink.VoiceChat)
        assertTrue(vm.openingCall.first { it })

        val moved = vm.awaitChat(wifi)
        sessionGate!!.complete(Unit)
        runCurrent()

        // Its answer, come too late, opens nothing and says nothing.
        assertEquals(moved, vm.route.value)
        assertNull(moved.target.draft)
        assertNull(vm.callError.value)
        assertFalse(vm.openingCall.value)
    }

    @Test
    fun aNewChatMovesAsTheChatItBecameWithItsFirstPrompt() = runTest {
        oneMachine()
        // The other address was last left on another chat.
        lastChats.set(wifi.gatewayUrl, LastChat("w9", "Elsewhere"))
        sessionHistory = """{"session_id":"s1","messages":[{"id":1,"role":"user","content":"Hello","timestamp":1100},{"id":2,"role":"assistant","content":"Reply","timestamp":1300}]}"""
        unreachable += "home.example.ts.net"
        val vm = viewModel()
        // Opened as a new chat; its first prompt gave it an id the route doesn't name.
        assertNull(vm.awaitChat(tailnet).target.storedSessionId)
        val session = chatHost.open(tailnet.gatewayUrl, "s1", null)
        session.state.first { it.hasConversation }

        val moved = vm.awaitChat(wifi).target

        assertEquals("s1", moved.storedSessionId)
    }

    @Test
    fun aChatInAnotherProfileMovesAsItIsAndTheChatListStaysOnItsProfile() = runTest {
        oneMachine()
        ProfileStore(store).set(tailnet.gatewayUrl, "work")
        // The other address was last left on its Work chat.
        lastChats.set(wifi.gatewayUrl, LastChat("w9", "Elsewhere"), "work")
        unreachable += "home.example.ts.net"
        val vm = viewModel()
        vm.awaitChat(tailnet)
        // A bot's other chat, opened from the list while it shows Work.
        vm.openBotSession(Bot(name = "sample_bot"), "b1", "Notes")
        val all = AllProfilesGateway(on = true, profiles = listOf(KnownProfile("default"), KnownProfile("work")))
        listPrefs.edit { it.copy(allProfiles = AllProfilesPrefs(byGateway = mapOf(tailnet.gatewayUrl.value to all))) }

        val moved = vm.awaitChat(wifi).target

        assertEquals("b1" to "sample_bot", moved.storedSessionId to moved.profile)
        assertEquals("work", vm.chatsProfile.value)
        // On all profiles there if it was here.
        assertEquals(all, listPrefs.read().allProfiles.byGateway[wifi.gatewayUrl.value])
    }

    @Test
    fun aGatewayPickedWhileAMoveWaitsStaysPicked() = runTest {
        gateways.save(work)
        signedIn(work)
        oneMachine()
        ProfileStore(store).set(tailnet.gatewayUrl, "work")
        unreachable += "home.example.ts.net"
        val vm = viewModel()
        vm.awaitChat(tailnet)
        // The move to the other address holds on its first write.
        val gate = CompletableDeferred<Unit>()
        profileGate = gate
        testScheduler.advanceTimeBy(3 * GatewayFailover.WINDOW_MS)
        testScheduler.runCurrent()
        assertEquals(tailnet.url, assertIs<Route.Chat>(vm.route.value).gateway.url)

        vm.switchGateway(work)
        vm.awaitChat(work)
        gate.complete(Unit)
        runCurrent()

        assertEquals(work.url, assertIs<Route.Chat>(vm.route.value).gateway.url)
        assertEquals(work.url, gateways.current()?.url)
        assertNull(vm.failedOver.value)
    }

    @Test
    fun cancellingAMoveMidOpenKeepsTheCurrentConnectionAlive() = runTest {
        oneMachine()
        unreachable += "home.example.ts.net"
        val vm = viewModel()
        vm.awaitChat(tailnet)
        // Hold failover inside open() right at gateways.select(wifi.url).
        val gate = CompletableDeferred<Unit>()
        gatewaysGate = gate
        testScheduler.advanceTimeBy(3 * GatewayFailover.WINDOW_MS)
        testScheduler.runCurrent()

        // Switching profile cancels the in-flight move while still on tailnet.
        vm.switchProfile("work")
        gatewaysGate = null
        gate.complete(Unit)
        runCurrent()

        val route = assertIs<Route.Chat>(vm.route.value)
        assertEquals(tailnet.url, route.gateway.url)
        assertEquals("work", route.target.profile)
        // The connection must not be stranded in Idle.
        assertFalse(lastConnection.state.value is dev.hermeskotlin.core.connection.ConnectionState.Idle)
    }

    @Test
    fun removingThePartnerWhileAMoveWaitsDoesNotOpenItsSignIn() = runTest {
        oneMachine()
        ProfileStore(store).set(tailnet.gatewayUrl, "work")
        unreachable += "home.example.ts.net"
        val vm = viewModel()
        vm.awaitChat(tailnet)
        val gate = CompletableDeferred<Unit>()
        profileGate = gate
        testScheduler.advanceTimeBy(3 * GatewayFailover.WINDOW_MS)
        testScheduler.runCurrent()

        // The user deletes the partner gateway while failover is waiting on its profile write.
        vm.removeGateway(wifi)
        profileGate = null
        gate.complete(Unit)
        runCurrent()

        assertEquals(tailnet.url, assertIs<Route.Chat>(vm.route.value).gateway.url)
        assertNull(vm.failedOver.value)
    }

    @Test
    fun signingOutWhileUnreachableDoesNotStartAFailover() = runTest {
        oneMachine()
        unreachable += "home.example.ts.net"
        val vm = viewModel()
        vm.awaitChat(tailnet)
        // Start signing out, paused before connection.stop() so reconnect ticks still arrive.
        val gate = CompletableDeferred<Unit>()
        forgetGatewayGate = gate
        vm.signOut()
        testScheduler.advanceTimeBy(3 * GatewayFailover.WINDOW_MS)
        testScheduler.runCurrent()
        forgetGatewayGate = null
        gate.complete(Unit)
        runCurrent()

        assertEquals(tailnet.url, assertIs<Route.SignIn>(vm.route.value).gateway.url)
        assertNull(vm.failedOver.value)
    }

    @Test
    fun aStoredChatDoesNotAdoptAnEarlierLiveSessionsIdOnMove() = runTest {
        oneMachine()
        sessionHistory = """{"session_id":"s1","messages":[{"id":1,"role":"user","content":"Hello","timestamp":1100}]}"""
        unreachable += "home.example.ts.net"
        val vm = viewModel()
        vm.awaitChat(tailnet)
        // Live session still holds s1 when the route switches to stored chat s2.
        val session = chatHost.open(tailnet.gatewayUrl, "s1", null)
        session.state.first { it.hasConversation }
        vm.openSession("s2", "Second")

        val moved = vm.awaitChat(wifi).target

        assertEquals("s2", moved.storedSessionId)
        assertEquals("Second", moved.title)
    }

    @Test
    fun switchingChatsWhileAMoveWaitsCarriesTheNewChatAcross() = runTest {
        oneMachine()
        ProfileStore(store).set(tailnet.gatewayUrl, "work")
        lastChats.set(tailnet.gatewayUrl, LastChat("s1", "First"), "work")
        unreachable += "home.example.ts.net"
        val vm = viewModel()
        assertEquals("s1", vm.awaitChat(tailnet).target.storedSessionId)
        val gate = CompletableDeferred<Unit>()
        profileGate = gate
        testScheduler.advanceTimeBy(3 * GatewayFailover.WINDOW_MS)
        testScheduler.runCurrent()
        assertEquals(tailnet.url, assertIs<Route.Chat>(vm.route.value).gateway.url)

        // User opens s2 while failover is suspended on its profile write.
        vm.openSession("s2", "Second")
        profileGate = null
        gate.complete(Unit)

        val moved = vm.awaitChat(wifi).target
        assertEquals("s2", moved.storedSessionId)
        assertEquals("Second", moved.title)
    }

    @Test
    fun openingPreferenceDoesNotSplitBotChatIdentityOrSkipDesktopRestore() = runTest {
        gateways.save(home)
        signedIn(home)
        lastChats.set(home.gatewayUrl, LastChat("s1", "Scribe", bot = "scribe", botLabel = "Scribe"))
        val vm = viewModel()
        val restored = vm.awaitChat(home).target
        assertEquals(isDesktop, restored.preferLocalRead)

        val call = restored.copy(
            draft = ComposeDraft(start = DraftStart.VoiceChat),
            preferLocalRead = true,
        )
        assertTrue(vm.consumeCallNavigation(call))
        assertFalse(vm.consumeCallNavigation(call.copy(preferLocalRead = false)))
        val canonical = BotSession(id = "s1", resolvedId = "s1")
        assertFalse(vm.shouldFollowBotChat(call, canonical))
        assertFalse(vm.shouldFollowBotChat(call.copy(preferLocalRead = false), canonical))

        vm.openBotChat(Bot(name = "scribe", displayName = "Scribe"), "s1", readUpTo = 1200.0, preferLocalRead = true)
        val opened = assertIs<Route.Chat>(vm.route.value).target
        assertTrue(opened.preferLocalRead)
        assertEquals(1200.0, opened.readUpTo)
    }
}
