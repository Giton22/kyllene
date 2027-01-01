package dev.hermeskotlin.ui

import dev.hermeskotlin.core.auth.AuthApi
import dev.hermeskotlin.core.auth.PersistentCookiesStorage
import dev.hermeskotlin.core.bots.BotChatBackend
import dev.hermeskotlin.core.bots.BotChats
import dev.hermeskotlin.core.bots.BotsApi
import dev.hermeskotlin.core.chat.Attachment
import dev.hermeskotlin.core.chat.ChatHost
import dev.hermeskotlin.core.chat.ChatLinks
import dev.hermeskotlin.core.chat.DraftStore
import dev.hermeskotlin.core.chat.LastChatStore
import dev.hermeskotlin.core.connection.ConnectionState
import dev.hermeskotlin.core.connection.GatewayConnection
import dev.hermeskotlin.core.gateway.AccessTokens
import dev.hermeskotlin.core.gateway.ClientCertAliases
import dev.hermeskotlin.core.gateway.GatewayFailover
import dev.hermeskotlin.core.gateway.GatewayRepository
import dev.hermeskotlin.core.gateway.SavedGateway
import dev.hermeskotlin.core.journey.JourneyApi
import dev.hermeskotlin.core.media.MediaApi
import dev.hermeskotlin.core.models.ModelsApi
import dev.hermeskotlin.core.network.createHttpClient
import dev.hermeskotlin.core.pet.PetApi
import dev.hermeskotlin.core.profiles.ProfileStore
import dev.hermeskotlin.core.profiles.ProfilesApi
import dev.hermeskotlin.core.push.PushApi
import dev.hermeskotlin.core.push.PushGateway
import dev.hermeskotlin.core.push.PushKeys
import dev.hermeskotlin.core.push.PushSetup
import dev.hermeskotlin.core.rpc.RpcTransport
import dev.hermeskotlin.core.sessions.SeenStore
import dev.hermeskotlin.core.sessions.SessionsApi
import dev.hermeskotlin.core.settings.SettingsStore
import dev.hermeskotlin.core.slash.SlashApi
import dev.hermeskotlin.core.storage.InMemoryKeyValueStore
import dev.hermeskotlin.core.voice.AudioApi
import dev.hermeskotlin.core.voice.NoDeviceDictation
import dev.hermeskotlin.core.voice.Recording
import dev.hermeskotlin.core.voice.SpeechPlayer
import dev.hermeskotlin.core.voice.SpokenAudio
import dev.hermeskotlin.core.voice.VoiceActivity
import dev.hermeskotlin.core.voice.VoiceKeepAlive
import dev.hermeskotlin.core.voice.VoiceRecorder
import dev.hermeskotlin.ui.chat.ChatRequest
import dev.hermeskotlin.ui.chat.ChatTarget
import dev.hermeskotlin.ui.chat.ChatViewModel
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockEngineConfig
import io.ktor.client.engine.mock.respond
import io.ktor.http.Cookie
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.Url
import io.ktor.http.headersOf
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class NotificationRoutingTest {

    private val dispatcher = UnconfinedTestDispatcher()
    private val home = SavedGateway("https://home.example.test")
    private val work = SavedGateway("https://work.example.test")
    private val homeLan = SavedGateway("http://192.0.2.10:9119", group = "home-box")
    private val homeTail = SavedGateway("https://home.tail.example.test", group = "home-box")
    private val jsonHeaders = headersOf(HttpHeaders.ContentType, "application/json")

    @BeforeTest fun setUp() = Dispatchers.setMain(dispatcher)
    @AfterTest fun tearDown() = Dispatchers.resetMain()

    private object NoBotChats : BotChatBackend {
        override suspend fun botChat(profile: String) = error("unused")
        override suspend fun startBotChat(profile: String): String = error("unused")
    }

    private object NoPushKeys : PushKeys {
        override val deviceId = "test"
        override fun registration(name: String) = error("unused")
        override fun pinned(gatewayUrl: String): PushGateway? = null
        override fun accepts(keys: PushGateway) = false
        override fun pin(gatewayUrl: String, keys: PushGateway) = Unit
        override fun retire(gatewayUrl: String) = Unit
        override fun retired(gatewayUrl: String) = emptySet<String>()
        override fun forgetRetired(gatewayUrl: String, deviceId: String) = Unit
        override fun pinnedGatewayUrl(): String? = null
    }

    private class FakeTransport(
        private val scope: CoroutineScope,
        private val handler: (String, JsonObject?) -> String,
    ) : RpcTransport {
        private val inbound = Channel<String>(Channel.UNLIMITED).apply {
            trySend("""{"jsonrpc":"2.0","method":"event","params":{"type":"gateway.ready","payload":{"session_authority":true}}}""")
        }
        override val incoming: Flow<String> = inbound.receiveAsFlow()

        override suspend fun send(text: String) {
            val frame = Json.parseToJsonElement(text).jsonObject
            val id = frame["id"] ?: return
            val method = frame["method"]?.jsonPrimitive?.content ?: return
            val params = frame["params"] as? JsonObject
            val reply = handler(method, params)
            scope.launch {
                val json = if (reply.startsWith(""""error"""")) {
                    """{"jsonrpc":"2.0","id":$id,$reply}"""
                } else {
                    """{"jsonrpc":"2.0","id":$id,"result":$reply}"""
                }
                inbound.send(json)
            }
        }

        override suspend fun close(code: Short, reason: String) {
            inbound.close()
        }
    }

    private class Env(
        val store: InMemoryKeyValueStore,
        val cookies: PersistentCookiesStorage,
        val gateways: GatewayRepository,
        val profiles: ProfileStore,
        val links: ChatLinks,
        val app: AppViewModel,
        val host: ChatHost,
    )

    private suspend fun TestScope.createAppEnv(
        saved: List<SavedGateway> = listOf(home),
        signedIn: Set<SavedGateway> = setOf(home),
        selected: SavedGateway = saved.first(),
        sessionOwners: Map<Pair<String, String>, String?> = mapOf(
            (home.url to "work-s1") to "work",
            (home.url to "launch-s1") to null,
        ),
    ): Env {
        val store = InMemoryKeyValueStore()
        val cookies = PersistentCookiesStorage(store)
        val gateways = GatewayRepository(store)
        val profileStore = ProfileStore(store)
        val links = ChatLinks()
        val client = createHttpClient(
            MockEngine(
                MockEngineConfig().apply {
                    this.dispatcher = this@NotificationRoutingTest.dispatcher
                    addHandler { request ->
                        val path = request.url.encodedPath
                        val profile = request.url.parameters["profile"]
                        val baseUrl = "${request.url.protocol.name}://${request.url.host}" +
                            if (request.url.port != request.url.protocol.defaultPort) ":${request.url.port}" else ""
                        when {
                            path.endsWith("ws-ticket") -> awaitCancellation()
                            path == "/api/profiles/active" -> respond("""{"current":"default"}""", HttpStatusCode.OK, jsonHeaders)
                            path == "/api/profiles" -> respond(
                                """{"profiles":[{"name":"default","is_default":true},{"name":"work","is_default":false}]}""",
                                HttpStatusCode.OK,
                                jsonHeaders,
                            )
                            path.startsWith("/api/sessions/") -> {
                                val id = path.removePrefix("/api/sessions/").substringBefore("/")
                                val key = baseUrl to id
                                if (key in sessionOwners && sessionOwners[key] == profile) {
                                    if (path.endsWith("/messages")) {
                                        respond("""{"session_id":"$id","messages":[]}""", HttpStatusCode.OK, jsonHeaders)
                                    } else {
                                        respond("""{"id":"$id","title":"Session $id"}""", HttpStatusCode.OK, jsonHeaders)
                                    }
                                } else {
                                    respond("""{"detail":"Session not found"}""", HttpStatusCode.NotFound, jsonHeaders)
                                }
                            }
                            else -> respond("""{"detail":"Not Found"}""", HttpStatusCode.NotFound, jsonHeaders)
                        }
                    }
                },
            ),
            cookies,
        )
        val auth = AuthApi(client, cookies)
        for (gw in saved) gateways.save(gw)
        gateways.select(selected.url)
        for (gw in signedIn) cookies.addCookie(Url(gw.url + "/"), Cookie("hermes_session_at", "tok", path = "/"))
        val connection = GatewayConnection(auth, { _, _ -> error("no socket") }, backgroundScope)
        val sessions = SessionsApi(client)
        val profilesApi = ProfilesApi(client)
        val host = ChatHost(connection, sessions, backgroundScope)
        val settings = SettingsStore(store, backgroundScope)
        val push = PushSetup(PushApi(connection), NoPushKeys, connection, gateways, settings, backgroundScope) { "Test" }
        val app = AppViewModel(
            gateways = gateways,
            auth = auth,
            connection = connection,
            lastChats = LastChatStore(store),
            host = host,
            profiles = profileStore,
            links = links,
            botChats = BotChats(NoBotChats),
            push = push,
            access = AccessTokens(store),
            settings = settings,
            sessions = sessions,
            botsApi = BotsApi(connection),
            seen = SeenStore(store) { 1_000.0 },
            failover = GatewayFailover { testScheduler.currentTime },
            certs = ClientCertAliases(),
            profilesApi = profilesApi,
        )
        app.route.first { it is Route.Chat }
        return Env(store, cookies, gateways, profileStore, links, app, host)
    }

    @Test
    fun notificationLinkWithoutExplicitProfileResolvesSessionInNamedProfile() = runTest(dispatcher) {
        val env = createAppEnv()

        env.links.open("work-s1", "Work task")
        val chat = env.app.route.first { it is Route.Chat && it.target.storedSessionId == "work-s1" } as Route.Chat

        assertEquals("work", chat.target.profile)
        assertNull(env.app.chatsProfile.value)
    }

    @Test
    fun explicitNamedProfileLinkOpensInThatProfileWithoutChangingChatsProfile() = runTest(dispatcher) {
        val env = createAppEnv()

        env.links.open("work-s1", "Work task", gatewayUrl = home.url, profile = "work", profileKnown = true)
        val chat = env.app.route.first { it is Route.Chat && it.target.storedSessionId == "work-s1" } as Route.Chat

        assertEquals("work", chat.target.profile)
        assertEquals(home.url, chat.gateway.url)
        assertNull(env.app.chatsProfile.value)
    }

    @Test
    fun explicitLaunchProfileLinkOpensInLaunchProfileWhileActiveChatsProfileIsNamed() = runTest(dispatcher) {
        val env = createAppEnv()
        env.app.switchProfile("work")
        assertEquals("work", env.app.chatsProfile.value)

        env.links.open("launch-s1", "Launch task", gatewayUrl = home.url, profile = null, profileKnown = true)
        val chat = env.app.route.first { it is Route.Chat && it.target.storedSessionId == "launch-s1" } as Route.Chat

        assertNull(chat.target.profile)
        assertEquals("work", env.app.chatsProfile.value)
    }

    @Test
    fun notificationForAnotherSignedInGatewaySwitchesGatewayAndOpensTargetChat() = runTest(dispatcher) {
        val env = createAppEnv(
            saved = listOf(home, work),
            signedIn = setOf(home, work),
            selected = work,
        )
        env.profiles.set(home.gatewayUrl, "work")
        assertEquals(work.url, assertIs<Route.Chat>(env.app.route.value).gateway.url)

        env.links.open("work-s1", "Home work chat", gatewayUrl = home.url, profile = "work", profileKnown = true)
        val chat = env.app.route.first { it is Route.Chat && it.gateway.url == home.url && it.target.storedSessionId == "work-s1" } as Route.Chat

        assertEquals(home.url, chat.gateway.url)
        assertEquals("work", chat.target.profile)
        assertEquals("work", env.app.chatsProfile.value)
    }

    @Test
    fun notificationForSameMachineFailoverAddressStaysOnActiveAddress() = runTest(dispatcher) {
        val env = createAppEnv(
            saved = listOf(homeLan, homeTail),
            signedIn = setOf(homeLan, homeTail),
            selected = homeTail,
            sessionOwners = mapOf((homeTail.url to "work-s1") to "work"),
        )
        env.gateways.setGroup(homeLan.url, homeTail.url)

        env.links.open("work-s1", "Work chat", gatewayUrl = homeLan.url, profile = "work", profileKnown = true)
        val chat = env.app.route.first { it is Route.Chat && it.target.storedSessionId == "work-s1" } as Route.Chat

        assertEquals(homeTail.url, chat.gateway.url)
        assertEquals("work", chat.target.profile)
    }

    @Test
    fun notificationForSignedOutGatewayRoutesToSignInInsteadOfOpeningOnWrongGateway() = runTest(dispatcher) {
        val env = createAppEnv(
            saved = listOf(home, work),
            signedIn = setOf(work),
            selected = work,
        )

        env.links.open("work-s1", "Home chat", gatewayUrl = home.url, profile = "work", profileKnown = true)
        val signIn = env.app.route.first { it is Route.SignIn } as Route.SignIn

        assertEquals(home.url, signIn.gateway.url)
    }

    @Test
    fun notificationForRemovedGatewayDoesNotOpenOnCurrentGateway() = runTest(dispatcher) {
        val env = createAppEnv(saved = listOf(work), signedIn = setOf(work), selected = work)
        val before = env.app.route.value

        env.links.open("work-s1", "Deleted gw chat", gatewayUrl = home.url, profile = "work", profileKnown = true)
        runCurrent()

        assertEquals(before, env.app.route.value)
    }

    @Test
    fun botNotificationForAnotherSignedInGatewaySwitchesGatewayAndOpensBotChat() = runTest(dispatcher) {
        val env = createAppEnv(
            saved = listOf(home, work),
            signedIn = setOf(home, work),
            selected = work,
        )

        env.links.openBot("helper", "Helper", "bot-s1", gatewayUrl = home.url)
        val chat = env.app.route.first { it is Route.Chat && it.gateway.url == home.url && it.target.storedSessionId == "bot-s1" } as Route.Chat

        assertEquals(home.url, chat.gateway.url)
        assertEquals("helper", chat.target.profile)
        assertEquals("helper", chat.target.bot?.name)
    }

    @Test
    fun retryRecoversWhenChatWasOpenedInWrongProfileAndRelocatesToOwningProfile() = runTest(dispatcher) {
        val store = InMemoryKeyValueStore()
        val cookies = PersistentCookiesStorage(store)
        cookies.addCookie(Url(home.url + "/"), Cookie("hermes_session_at", "tok", path = "/"))
        val client = createHttpClient(
            MockEngine(
                MockEngineConfig().apply {
                    this.dispatcher = this@NotificationRoutingTest.dispatcher
                    addHandler { request ->
                        val path = request.url.encodedPath
                        val profile = request.url.parameters["profile"]
                        when {
                            path == "/api/auth/ws-ticket" ->
                                respond("""{"ticket":"T","ttl_seconds":30}""", HttpStatusCode.OK, jsonHeaders)
                            path == "/api/profiles/active" ->
                                respond("""{"current":"default"}""", HttpStatusCode.OK, jsonHeaders)
                            path == "/api/profiles" ->
                                respond("""{"profiles":[{"name":"default","is_default":true},{"name":"work","is_default":false}]}""", HttpStatusCode.OK, jsonHeaders)
                            path == "/api/sessions/work-s1" && profile == "work" ->
                                respond("""{"id":"work-s1","title":"Work task"}""", HttpStatusCode.OK, jsonHeaders)
                            path == "/api/sessions/work-s1/messages" && profile == "work" ->
                                respond(
                                    """{"session_id":"work-s1","messages":[{"id":1,"role":"assistant","content":"Approval needed","timestamp":1000}]}""",
                                    HttpStatusCode.OK,
                                    jsonHeaders,
                                )
                            path.startsWith("/api/sessions/work-s1") ->
                                respond("""{"detail":"Session not found"}""", HttpStatusCode.NotFound, jsonHeaders)
                            else -> respond("""{"detail":"Not Found"}""", HttpStatusCode.NotFound, jsonHeaders)
                        }
                    }
                },
            ),
            cookies,
        )
        val auth = AuthApi(client, cookies)
        val transport = FakeTransport(backgroundScope) { method, params ->
            when (method) {
                "session.resume" -> {
                    val profile = params?.get("profile")?.jsonPrimitive?.content
                    if (profile == "work") """{"session_id":"rt-work","running":false,"open_requests":[]}"""
                    else """"error":{"code":4007,"message":"session not found","data":{"reason":"not_found"}}"""
                }
                else -> "{}"
            }
        }
        val connection = GatewayConnection(auth, { _, _ -> transport }, backgroundScope)
        connection.start(home.gatewayUrl)
        connection.state.first { it is ConnectionState.Connected }
        val sessions = SessionsApi(client)
        val profilesApi = ProfilesApi(client)
        val host = ChatHost(connection, sessions, backgroundScope)
        val vm = ChatViewModel(
            connection = connection,
            host = host,
            lastChats = LastChatStore(store),
            drafts = DraftStore(store),
            models = ModelsApi(connection),
            media = MediaApi(client),
            slashApi = SlashApi(connection),
            sessions = sessions,
            profiles = profilesApi,
            settings = SettingsStore(store, backgroundScope),
            petApi = PetApi(connection),
            journeyApi = JourneyApi(client),
            audioApi = AudioApi(client),
            recorder = object : VoiceRecorder {
                override suspend fun record(activity: VoiceActivity, onLevel: (Float) -> Unit, onSpeech: () -> Unit): Recording =
                    error("unused")
                override fun finish() = Unit
            },
            player = object : SpeechPlayer {
                override suspend fun play(audio: SpokenAudio) = Unit
            },
            appScope = backgroundScope,
            bots = BotsApi(connection),
            liveCalls = { null },
            voiceKeepAlive = object : VoiceKeepAlive {
                override fun hold(onEnd: () -> Unit, onLost: () -> Unit) = false
                override fun release() = Unit
            },
            deviceDictation = NoDeviceDictation,
            speechStreams = { _, _ -> null },
        )

        // Open on the wrong profile (launch profile null while session lives in "work").
        vm.open(ChatTarget(home, "work-s1", "Work task", profile = null))
        val failed = vm.state.first { it.historyLoaded && it.attachment is Attachment.Failed }
        assertTrue(failed.historyNotFound)
        assertTrue((failed.attachment as Attachment.Failed).notFound)

        // Tapping Retry probes profiles and requests relocation to "work".
        val requests = mutableListOf<ChatRequest>()
        val collectJob = backgroundScope.launch { vm.requests.collect { requests += it } }
        vm.retry()
        runCurrent()
        collectJob.cancel()

        assertEquals(listOf<ChatRequest>(ChatRequest.RelocateChat("work-s1", "Work task", "work")), requests)

        // Applying the relocation opens the chat cleanly in "work" with history and attachment succeeding.
        vm.open(ChatTarget(home, "work-s1", "Work task", profile = "work"))
        val recovered = vm.state.first { it.historyLoaded && it.attachment is Attachment.Attached }
        assertNull(recovered.historyError)
        assertEquals(1, recovered.messages.size)
    }
}
