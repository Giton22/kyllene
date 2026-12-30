package dev.hermeskotlin.ui.chat

import androidx.lifecycle.ViewModelStore
import dev.hermeskotlin.core.bots.BotsApi
import dev.hermeskotlin.core.auth.AuthApi
import dev.hermeskotlin.core.auth.PersistentCookiesStorage
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import dev.hermeskotlin.core.chat.ChatHost
import dev.hermeskotlin.core.chat.ChatMessage
import dev.hermeskotlin.core.chat.SendCheck
import dev.hermeskotlin.core.chat.SendOutcome
import dev.hermeskotlin.core.chat.ComposeDraft
import dev.hermeskotlin.core.chat.DraftStart
import dev.hermeskotlin.core.chat.DraftStore
import dev.hermeskotlin.core.chat.OutgoingAttachment
import dev.hermeskotlin.core.chat.LastChat
import dev.hermeskotlin.core.chat.LastChatStore
import dev.hermeskotlin.core.connection.ConnectionState
import dev.hermeskotlin.core.connection.GatewayConnection
import dev.hermeskotlin.core.rpc.RpcTransport
import dev.hermeskotlin.core.gateway.SavedGateway
import dev.hermeskotlin.core.journey.JourneyApi
import dev.hermeskotlin.core.media.MediaApi
import dev.hermeskotlin.core.models.ModelOption
import dev.hermeskotlin.core.models.ModelsApi
import dev.hermeskotlin.core.network.createHttpClient
import dev.hermeskotlin.core.pet.PetApi
import dev.hermeskotlin.core.profiles.ProfilesApi
import dev.hermeskotlin.core.sessions.CaughtUp
import dev.hermeskotlin.core.sessions.SeenStore
import dev.hermeskotlin.core.sessions.SessionsApi
import dev.hermeskotlin.core.settings.RunningSend
import dev.hermeskotlin.core.settings.SettingsStore
import dev.hermeskotlin.core.slash.SlashApi
import dev.hermeskotlin.core.storage.InMemoryKeyValueStore
import dev.hermeskotlin.core.storage.KeyValueStore
import dev.hermeskotlin.core.voice.AudioApi
import dev.hermeskotlin.core.voice.DeviceDictation
import dev.hermeskotlin.core.voice.NoDeviceDictation
import dev.hermeskotlin.core.voice.Recording
import dev.hermeskotlin.core.voice.SpeechPlayer
import dev.hermeskotlin.core.voice.SpokenAudio
import dev.hermeskotlin.core.voice.VoiceActivity
import dev.hermeskotlin.core.voice.VoiceKeepAlive
import dev.hermeskotlin.core.voice.VoiceRecorder
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockEngineConfig
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.http.HttpMethod
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlinx.coroutines.flow.first
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame

@OptIn(ExperimentalCoroutinesApi::class)
class ChatViewModelTest {

    @Test
    fun dismissIgnoresRetiredOwnersAndCardsFromADifferentChat() = runTest(dispatcher) {
        val (vm, host) = viewModel()
        val target = ChatTarget(gateway, "first", "First")
        vm.open(target)
        val first = assertNotNull(host.session.value)
        first.showCommandOutput("/btw sample question", "Sample answer.")
        val oldCard = first.state.value.messages.filterIsInstance<ChatMessage.Command>().single()

        host.invalidateOwner()
        vm.dismissSideCard(oldCard)
        assertTrue(oldCard in first.state.value.messages)

        val other = target.copy(storedSessionId = "second", title = "Second")
        host.open(gateway.gatewayUrl, "second", "Second")
        vm.dismissSideCard(oldCard)
        assertTrue(oldCard in first.state.value.messages)

        vm.open(other)
        val second = assertNotNull(host.session.value)
        second.showCommandOutput("/btw sample question", "Sample answer.")
        val newCard = second.state.value.messages.filterIsInstance<ChatMessage.Command>().single()
        assertEquals(oldCard.key, newCard.key)
        vm.dismissSideCard(oldCard)
        assertTrue(newCard in second.state.value.messages)
        vm.dismissSideCard(newCard)
        assertTrue(second.state.value.messages.none { it is ChatMessage.Command })
    }

    @Test
    fun aCardAnswerSteersWithOtherComposerModesSelected() = runTest(dispatcher) {
        listOf(RunningSend.Queue, RunningSend.StopAndSend).forEach { mode ->
            sent.clear()
            val (vm, host) = viewModel(runningSend = mode) {
                when (it) {
                    "session.resume" -> """{"session_id":"rt1","running":true}"""
                    "session.steer", "prompt.submit" -> """{"status":"queued"}"""
                    else -> null
                }
            }
            connection.start(gateway.gatewayUrl)
            connection.state.first { it is ConnectionState.Connected }
            val target = ChatTarget(gateway, "s1", "Chat")
            vm.open(target)
            vm.state.first { it.running && it.runtimeSessionId == "rt1" }
            assertEquals(mode, vm.runningSend.value)

            val chat = assertNotNull(host.session.value)
            val from = chat.state.value
            val result = CompletableDeferred<SendOutcome>()
            vm.sendCardAnswer(chat, from, "Tapped salad", result::complete)
            assertEquals(SendOutcome.Sent, result.await())
            // The earlier rendered card has no new user row, so another tap with that snapshot is refused.
            val refused = mutableListOf<SendOutcome>()
            vm.sendCardAnswer(chat, from, "Tapped again", refused::add)
            vm.open(target.copy(storedSessionId = "s2"))
            vm.sendCardAnswer(chat, from, "Tapped after moving", refused::add)
            runCurrent()
            assertEquals(List(2) { SendOutcome.NotSent }, refused)
            val calls = sent.map { Json.parseToJsonElement(it).jsonObject }
                .map { it["method"]?.jsonPrimitive?.content }
            assertEquals(listOf("session.steer"), calls.filter { it in setOf("session.steer", "prompt.submit", "session.interrupt") })
        }
    }

    @Test
    fun lateAcceptanceKeepsTheKeyboardForANewAttachment() = runTest(dispatcher) {
        val vm = acceptAfterDraftChange { it.addAttachments(listOf(attachment("next"))) }
        assertEquals("next", vm.attachments.value.single().id)
    }

    @Test
    fun lateAcceptanceKeepsTheKeyboardForANewComment() = runTest(dispatcher) {
        val vm = acceptAfterDraftChange {
            it.addComment(CommentSource("reply", LAST_REPLY), SelectionAnchor(listOf("Approved"), 0, 0, 0, 8))
        }
        assertEquals("Approved", vm.comments.value.single().quote)
    }

    @Test
    fun lateAcceptanceHidesTheKeyboardForAnEmptyDraft() = runTest(dispatcher) {
        acceptAfterDraftChange(expectedHides = 1) {}
    }

    private suspend fun TestScope.acceptAfterDraftChange(
        expectedHides: Int = 0,
        change: (ChatViewModel) -> Unit,
    ): ChatViewModel {
        val (vm, _) = viewModel { method ->
            when (method) {
                "session.resume" -> """{"session_id":"rt","running":false}"""
                "prompt.submit" -> ReadyGateway.HOLD
                else -> null
            }
        }
        connection.start(gateway.gatewayUrl)
        vm.connectionState.first { it is ConnectionState.Connected }
        vm.open(ChatTarget(gateway, "s1", "Chat"))
        runCurrent()
        var hides = 0
        vm.composer.setTextAndPlaceCursorAtEnd("first")
        vm.send(null) { hides++ }
        runCurrent()
        assertEquals(0, hides)
        val call = sent.map { Json.parseToJsonElement(it).jsonObject }.single { it["method"]?.jsonPrimitive?.content == "prompt.submit" }
        change(vm)
        assertTrue(vm.composer.text.isEmpty())
        socket!!.push("""{"jsonrpc":"2.0","id":${call["id"]},"result":{"status":"started"}}""")
        runCurrent()
        assertEquals(expectedHides, hides)
        return vm
    }

    @Test
    fun queuedSendHidesTheKeyboardOnlyAfterAcceptance() = runTest(dispatcher) {
        for (enabled in listOf(true, false)) {
            sent.clear()
            val (vm, _) = viewModel(authority = true, hideKeyboardAfterSend = enabled) {
                when (it) {
                    "session.resume" -> """{"session_id":"s1","running":true,"revision":1,"execution_generation":2}"""
                    "prompt.submit" -> ReadyGateway.HOLD
                    else -> null
                }
            }
            connection.start(gateway.gatewayUrl)
            vm.connectionState.first { it is ConnectionState.Connected }
            vm.open(ChatTarget(gateway, "s1", "Chat"))
            vm.state.first { it.runtimeSessionId == "s1" && it.running }
            var hides = 0
            vm.composer.setTextAndPlaceCursorAtEnd("second")
            vm.send(RunningSend.Queue) { hides++ }
            runCurrent()
            assertEquals(0, hides)
            val call = sent.map { Json.parseToJsonElement(it).jsonObject }.single { it["method"]?.jsonPrimitive?.content == "prompt.submit" }
            socket!!.push("""{"jsonrpc":"2.0","id":${call["id"]},"result":{"status":"queued","admission_id":"adm-2","execution_generation":2}}""")
            runCurrent()
            assertEquals(if (enabled) 1 else 0, hides)
        }
    }

    @Test
    fun steerHidesTheKeyboardOnlyAfterAcceptance() = runTest(dispatcher) {
        checkRunningSend(RunningSend.Steer, listOf("session.steer"))
    }

    @Test
    fun stopAndSendHidesTheKeyboardOnlyAfterAcceptance() = runTest(dispatcher) {
        checkRunningSend(RunningSend.StopAndSend, listOf("session.interrupt", "prompt.submit"))
    }

    private suspend fun TestScope.checkRunningSend(mode: RunningSend, route: List<String>) {
        for (enabled in listOf(true, false)) for (accepted in listOf(true, false)) {
            sent.clear()
            val (vm, _) = viewModel(hideKeyboardAfterSend = enabled) {
                when (it) {
                    "session.resume" -> """{"session_id":"rt1","running":true}"""
                    "session.interrupt" -> """{"status":"interrupted"}"""
                    "session.steer", "prompt.submit" -> ReadyGateway.HOLD
                    else -> null
                }
            }
            connection.start(gateway.gatewayUrl)
            vm.connectionState.first { it is ConnectionState.Connected }
            vm.open(ChatTarget(gateway, "s1", "Chat"))
            vm.state.first { it.running && it.runtimeSessionId == "rt1" }
            var hides = 0
            vm.composer.setTextAndPlaceCursorAtEnd("second")
            vm.send(mode) { hides++ }
            runCurrent()
            if (mode == RunningSend.StopAndSend) {
                assertEquals(0, hides)
                socket!!.push("""{"jsonrpc":"2.0","method":"event","params":{"type":"message.complete","session_id":"rt1","payload":{"status":"interrupted"}}}""")
                runCurrent()
            }
            assertEquals(route, sentMethods().filter { it in setOf("session.steer", "session.interrupt", "prompt.submit") })
            assertTrue(vm.composer.text.isEmpty())
            assertEquals(0, hides)
            val call = sent.map { Json.parseToJsonElement(it).jsonObject }.single { it["method"]?.jsonPrimitive?.content == route.last() }
            val status = if (mode == RunningSend.Steer) "queued" else "started"
            val reply = if (accepted) """"result":{"status":"$status"}""" else """"error":{"code":4001,"message":"refused"}"""
            socket!!.push("""{"jsonrpc":"2.0","id":${call["id"]},$reply}""")
            runCurrent()
            assertEquals(if (enabled && accepted) 1 else 0, hides)
            assertEquals(if (accepted) "" else "second", vm.composer.text.toString())
        }
    }

    @Test
    fun aCardAnswerStillSettlesTheCardWhenTheChatChangesMeanwhile() = runTest(dispatcher) {
        val (vm, host) = viewModel {
            when (it) {
                "session.resume" -> """{"session_id":"rt1","running":true}"""
                "session.steer" -> ReadyGateway.HOLD
                else -> null
            }
        }
        connection.start(gateway.gatewayUrl)
        connection.state.first { it is ConnectionState.Connected }
        val target = ChatTarget(gateway, "s1", "Chat")
        vm.open(target)
        vm.state.first { it.running && it.runtimeSessionId == "rt1" }
        val chat = assertNotNull(host.session.value)

        val result = CompletableDeferred<SendOutcome>()
        vm.sendCardAnswer(chat, chat.state.value, "Tapped salad", result::complete)
        val steer = sent.map { Json.parseToJsonElement(it).jsonObject }.single { it["method"]?.jsonPrimitive?.content == "session.steer" }
        vm.open(target.copy(storedSessionId = "s2"))
        assertNotSame(chat, host.session.value)
        socket!!.push("""{"jsonrpc":"2.0","id":${steer["id"]},"result":{"status":"queued"}}""")
        runCurrent()
        // The card that sent it is told, so it doesn't stay "sending" on a send that settled.
        assertTrue(result.isCompleted)
        assertEquals(SendOutcome.Sent, result.await())
    }

    @Test
    fun reopeningPetsKeepsTheLatestGallery() = runTest(dispatcher) {
        var calls = 0
        val (vm, _) = viewModel { method ->
            if (method != "pet.gallery") null
            else if (++calls == 1) ReadyGateway.HOLD
            else """{"pets":[{"slug":"current"}]}"""
        }
        connection.start(gateway.gatewayUrl)
        connection.state.first { it is ConnectionState.Connected }
        vm.pets.loadGallery()
        runCurrent()
        val first = sent.map { Json.parseToJsonElement(it).jsonObject }.single { it["method"]?.jsonPrimitive?.content == "pet.gallery" }
        vm.pets.loadGallery()
        runCurrent()
        socket!!.push("""{"jsonrpc":"2.0","id":${first["id"]},"result":{"pets":[{"slug":"old"}]}}""")
        runCurrent()
        assertEquals("current", vm.pets.gallery.value.gallery?.pets?.single()?.slug)
    }

    @Test
    fun reopeningJourneyKeepsTheLatestGraph() = runTest(dispatcher) {
        val first = CompletableDeferred<Unit>()
        var calls = 0
        val (vm, _) = viewModel(readState = { request ->
            if (request.url.encodedPath == "/api/learning/graph") {
                val label = if (++calls == 1) {
                    first.await()
                    "old"
                } else "current"
                respond("""{"nodes":[{"id":"a","label":"$label"}]}""", HttpStatusCode.OK, json)
            } else null
        })
        vm.journey.load(gateway.gatewayUrl, null)
        runCurrent()
        vm.journey.load(gateway.gatewayUrl, null)
        runCurrent()
        first.complete(Unit)
        runCurrent()
        assertEquals("current", vm.journey.state.value.graph?.nodes?.single()?.label)
    }

    @Test
    fun reopeningUsageKeepsTheLatestTotals() = runTest(dispatcher) {
        val first = CompletableDeferred<Unit>()
        var calls = 0
        val (vm, _) = viewModel(readState = { request ->
            if (request.url.encodedPath == "/api/sessions/s1") {
                val count = ++calls
                if (count == 1) first.await()
                respond("""{"input_tokens":$count}""", HttpStatusCode.OK, json)
            } else null
        })
        vm.usage.load(gateway.gatewayUrl, "s1", null, null)
        runCurrent()
        assertEquals(1, calls)
        vm.usage.load(gateway.gatewayUrl, "s1", null, null)
        runCurrent()
        assertEquals(2L, vm.usage.state.value.totals?.inputTokens)
        first.complete(Unit)
        runCurrent()
        assertEquals(2L, vm.usage.state.value.totals?.inputTokens)
    }

    @Test
    fun aLateModelWarningCannotSwitchAnotherChat() = runTest(dispatcher) {
        for (bot in listOf(null, scribe)) {
            val method = if (bot == null) "config.set" else "profiles.configure"
            val (vm, _) = viewModel {
                when (it) {
                    "session.resume" -> """{"session_id":"rt1"}"""
                    method -> ReadyGateway.HOLD
                    else -> null
                }
            }
            connection.start(gateway.gatewayUrl)
            connection.state.first { it is ConnectionState.Connected }
            vm.open(ChatTarget(gateway, "s1", "Chat", profile = bot?.name, bot = bot))
            vm.state.first { it.runtimeSessionId == "rt1" }
            vm.selectModel(ModelOption("costly", "openai"))
            val pick = sent.map { Json.parseToJsonElement(it).jsonObject }.last { it["method"]?.jsonPrimitive?.content == method }
            vm.open(ChatTarget(gateway, "s2", "Other"))
            socket!!.push("""{"jsonrpc":"2.0","id":${pick["id"]},"result":{"confirm_required":true,"confirm_message":"Switch?"}}""")
            runCurrent()
            assertNull(vm.picker.value.confirm, method)
        }
    }

    private val dispatcher = UnconfinedTestDispatcher()
    private val gateway = SavedGateway("https://hermes.example.ts.net")
    private val json = headersOf(HttpHeaders.ContentType, "application/json")

    private val scope = CoroutineScope(dispatcher)
    private val viewModels = ViewModelStore()

    @BeforeTest fun setUp() = Dispatchers.setMain(dispatcher)

    /** Stops the chat's own coroutines while the test Main is still set, so none outlive the test. */
    @AfterTest fun tearDown() {
        viewModels.clear()
        scope.cancel()
        Dispatchers.resetMain()
    }

    private object NoRecorder : VoiceRecorder {
        override suspend fun record(activity: VoiceActivity, onLevel: (Float) -> Unit, onSpeech: () -> Unit): Recording =
            error("not recording in tests")

        override fun finish() = Unit
    }

    private object NoPlayer : SpeechPlayer {
        override suspend fun play(audio: SpokenAudio) = Unit
    }

    /**
     * A gateway socket that says it's ready and answers every call with an empty result, or with the result [answer]
     * gives for its method; on the session [authority] when asked.
     */
    private class ReadyGateway(
        private val sent: MutableList<String>,
        authority: Boolean = false,
        private val answer: (String) -> String? = { null },
    ) : RpcTransport {
        private val inbound = Channel<String>(Channel.UNLIMITED).apply {
            val ready = if (authority) """{"session_authority":true}""" else "{}"
            trySend("""{"jsonrpc":"2.0","method":"event","params":{"type":"gateway.ready","payload":$ready}}""")
        }

        /** A frame from the gateway. */
        fun push(frame: String) {
            inbound.trySend(frame)
        }

        override val incoming: Flow<String> = inbound.receiveAsFlow()

        override suspend fun send(text: String) {
            sent += text
            val call = Json.parseToJsonElement(text).jsonObject
            val id = call["id"] ?: return
            val method = call["method"]?.jsonPrimitive?.content.orEmpty()
            val result = answer(method)
            // Held: the test answers it later by its id, with [push].
            if (result == HOLD) return
            inbound.send("""{"jsonrpc":"2.0","id":$id,"result":${result ?: "{}"}}""")
        }

        companion object {
            /** What [answer] gives for a call the gateway doesn't answer yet. */
            const val HOLD = "hold"
        }

        override suspend fun close(code: Short, reason: String) {
            inbound.close()
        }
    }

    /** The connection of the last [viewModel]; [GatewayConnection.start] connects it to a [ReadyGateway]. */
    private lateinit var connection: GatewayConnection

    /** The socket of the last [viewModel]'s connection. */
    private var socket: ReadyGateway? = null

    /** Every frame the app sent on the gateway socket. */
    private val sent = mutableListOf<String>()

    /** Where the last [viewModel] remembers the chat to reopen. */
    private lateinit var lastChats: LastChatStore

    private fun viewModel(drafts: DraftStore = DraftStore(InMemoryKeyValueStore()), fileReads: MutableList<Pair<String, String?>>? = null,
        seenStore: SeenStore? = null,
        readState: suspend MockRequestHandleScope.(HttpRequestData) -> HttpResponseData? = { null },
        authority: Boolean = false,
        runningSend: RunningSend = RunningSend.Steer,
        hideKeyboardAfterSend: Boolean = true,
        appScope: CoroutineScope = scope,
        /** Of another window than the app's own. */
        window: ViewModelStore = viewModels,
        deviceDictation: DeviceDictation = NoDeviceDictation,
        answer: (String) -> String? = { null },
    ): Pair<ChatViewModel, ChatHost> {
        val cookies = PersistentCookiesStorage(InMemoryKeyValueStore())
        // On the test dispatcher, so no request is still finishing on another thread when a test ends.
        val engine = MockEngineConfig()
        engine.dispatcher = dispatcher
        engine.addHandler { request ->
            readState(request)?.let { return@addHandler it }
            if (request.url.encodedPath.startsWith("/api/fs/")) {
                fileReads?.add(request.url.host to request.url.parameters["profile"])
                if (request.url.encodedPath.endsWith("read-text")) respond("""{"text":"<p>widget</p>","byte_size":13,"truncated":false,"binary":false}""", HttpStatusCode.OK, json)
                else respond("<p>widget</p>", HttpStatusCode.OK)
            } else if (request.url.encodedPath == "/api/auth/ws-ticket") respond("""{"ticket":"T","ttl_seconds":30}""", HttpStatusCode.OK, json)
            else respond("{}", HttpStatusCode.OK, json)
        }
        val client = createHttpClient(MockEngine(engine), cookies)
        connection = GatewayConnection(AuthApi(client, cookies), { _, _ -> ReadyGateway(sent, authority, answer).also { socket = it } }, scope)
        val sessions = SessionsApi(client)
        val chatHost = ChatHost(connection, sessions, scope)
        lastChats = LastChatStore(InMemoryKeyValueStore())
        val vm = ChatViewModel(
            connection, chatHost, lastChats, drafts,
            ModelsApi(connection), MediaApi(client), SlashApi(connection), sessions, ProfilesApi(client),
            SettingsStore(InMemoryKeyValueStore(), scope).apply { update { it.copy(runningSend = runningSend, hideKeyboardAfterSend = hideKeyboardAfterSend) } }, PetApi(connection), JourneyApi(client), AudioApi(client),
            NoRecorder, NoPlayer, appScope, BotsApi(connection), { null },
            object : VoiceKeepAlive {
                override fun hold(onEnd: () -> Unit, onLost: () -> Unit) = false
                override fun release() = Unit
            },
            deviceDictation,
            { _, _ -> null },
            seen = seenStore,
        )
        window.put("chat", vm)
        return vm to chatHost
    }

    @Test
    fun widgetFilesStayWithTheirTranscriptWhileTheSelectedChatChanges() = runTest(dispatcher) {
        Dispatchers.setMain(kotlinx.coroutines.test.StandardTestDispatcher(testScheduler))
        val reads = mutableListOf<Pair<String, String?>>()
        val (vm, _) = viewModel(fileReads = reads)
        val first = ChatTarget(gateway, "same-id", "First", profile = "first")
        vm.open(first)
        runCurrent()
        val oldTranscript = vm.transcript.value
        val oldFiles = assertNotNull(oldTranscript.widgetFiles)
        val file = dev.hermeskotlin.core.media.GatewayFile("/tmp/widget.html")

        listOf(first.copy(profile = "second"), first.copy(gateway = SavedGateway("https://other.example"))).forEach { next ->
            val previous = vm.transcript.value
            vm.open(next)
            // Session delivery is delayed: the old emission must still carry its old callbacks.
            assertSame(previous, vm.transcript.value)
            runCurrent()
            val newTranscript = vm.transcript.value
            assertEquals("same-id", newTranscript.state.storedSessionId)
            val newFiles = assertNotNull(newTranscript.widgetFiles)
            assertEquals(next.gateway.gatewayUrl to next.profile, newFiles.identity)
            assertTrue(newFiles.cache !== assertNotNull(previous.widgetFiles).cache)
            // The screen may still hold this prior emission while the selected route has changed.
            assertTrue(loadWidget(oldFiles, file) is FileLoad.Ready)
            assertTrue(downloadWidget(oldFiles, file) is FileDownload.Ready)
        }
        assertEquals<List<Pair<String, String?>>>(List(4) { "hermes.example.ts.net" to "first" }, reads)
        assertEquals(first.gateway.gatewayUrl to first.profile, oldFiles.identity)
        assertEquals("same-id", oldTranscript.state.storedSessionId)

        // A new title on the same chat reads the same files, so its widgets keep their key and don't reload.
        val current = vm.transcript.value.widgetFiles
        vm.open(first.copy(gateway = SavedGateway("https://other.example"), title = "Renamed"))
        runCurrent()
        val renamed = assertNotNull(vm.transcript.value.widgetFiles)
        assertEquals(assertNotNull(current).identity, renamed.identity)
        assertSame(current.cache, renamed.cache)
    }

    @Test
    fun theSameChatReopenedAfterTheHostClosedGetsAFreshSession() = runTest(dispatcher) {
        val (vm, host) = viewModel()
        val target = ChatTarget(gateway, "s1", "Chat")
        vm.open(target)
        val first = assertNotNull(host.session.value)

        // An expired session closes the host's chat; signing back in lands on the same chat.
        host.close()
        assertNull(host.session.value)
        vm.open(target)

        assertNotSame(first, assertNotNull(host.session.value))
    }

    @Test
    fun aBotsChatIsRememberedWhereTheChatsListWasTheLaunchProfileIncluded() {
        // Opened from the launch profile's Chats list: the next launch reads the launch profile's last chat.
        assertNull(ChatTarget(gateway, "b1", "Side", profile = "side", bot = BotIdentity("side", "Side")).rememberedIn)
        assertEquals("work", ChatTarget(gateway, "b1", "Side", profile = "side", bot = BotIdentity("side", "Side", chatsProfile = "work")).rememberedIn)
        assertEquals("work", ChatTarget(gateway, "s1", "Chat", profile = "work").rememberedIn)
    }

    private fun attachment(id: String) = OutgoingAttachment(id, "$id.txt", "text/plain", byteArrayOf(1))

    @Test
    fun sendingDropsAReadThatFinishesInTheNextDraft() = runTest(dispatcher) {
        val (vm, _) = viewModel()
        val target = ChatTarget(gateway, "s1", "Chat")
        vm.open(target)
        val pending = CompletableDeferred<OutgoingAttachment>()
        vm.composer.setTextAndPlaceCursorAtEnd("Look at this")
        vm.pasteImages(target) { listOf(withContext(NonCancellable) { pending.await() }) to null }
        try {
            vm.send()
            vm.composer.setTextAndPlaceCursorAtEnd("Next draft")
            vm.pasteImages(target) { listOf(attachment("new")) to null }
        } finally {
            pending.complete(attachment("old"))
        }

        runCurrent()
        assertEquals(listOf("new"), vm.attachments.value.map { it.id })
        assertNull(vm.attachmentError.value)
    }

    @Test
    fun aTimedOutImagePasteShowsAnErrorAndIgnoresALateImage() = runTest(dispatcher) {
        val (vm, _) = viewModel()
        val target = ChatTarget(gateway, "s1", "Chat")
        vm.open(target)
        val result = CompletableDeferred<List<OutgoingAttachment>>()
        vm.pasteImages(target) { withContext(NonCancellable) { result.await() } to null }
        try {
            advanceTimeBy(29_999)
            assertNull(vm.attachmentError.value)

            advanceTimeBy(1)
            runCurrent()
            assertEquals(ComposerNotice.ImagePasteTimedOut, vm.attachmentError.value)
        } finally {
            result.complete(listOf(OutgoingAttachment("image", "copied.jpg", "image/jpeg", byteArrayOf(1))))
        }
        runCurrent()
        assertTrue(vm.attachments.value.isEmpty())
    }

    @Test
    fun aDraftFromOutsideFillsTheNewChatWithoutSending() = runTest(dispatcher) {
        val (vm, _) = viewModel()
        val draft = ComposeDraft(text = "look at this", attachments = listOf(attachment("a"), attachment("b")), notice = "Only some fit.")

        vm.open(ChatTarget(gateway, null, null, nonce = 1, draft = draft))

        assertEquals("look at this", vm.composer.text.toString())
        assertEquals(listOf("a", "b"), vm.attachments.value.map { it.id })
        assertEquals(ComposerNotice.Said("Only some fit."), vm.attachmentError.value)
        assertTrue(vm.state.value.messages.isEmpty())
    }

    @Test
    fun aSharedDraftWinsOverTheStoredNewChatDraft() = runTest(dispatcher) {
        val drafts = DraftStore(InMemoryKeyValueStore())
        drafts.set(gateway.gatewayUrl, null, "half-typed earlier")
        val (vm, _) = viewModel(drafts)

        vm.open(ChatTarget(gateway, null, null, nonce = 1, draft = ComposeDraft(text = "shared")))

        assertEquals("shared", vm.composer.text.toString())
        // Nor does the earlier one come back with it later.
        opens(vm, stored)
        opens(vm, ChatTarget(gateway, null, null, nonce = 2))
        assertEquals("shared", vm.composer.text.toString())
    }

    @Test
    fun aSharedPictureAloneDoesNotBringBackAnOldNewChatDraft() = runTest(dispatcher) {
        val drafts = DraftStore(InMemoryKeyValueStore())
        drafts.set(gateway.gatewayUrl, null, "text of an earlier share")
        val (vm, _) = viewModel(drafts)

        vm.open(ChatTarget(gateway, null, null, nonce = 1, draft = ComposeDraft(attachments = listOf(attachment("p")))))

        assertEquals("", vm.composer.text.toString())
        assertEquals(listOf("p"), vm.attachments.value.map { it.id })
    }

    @Test
    fun aShareDoesNotPickUpFilesLeftInAnEarlierNewChat() = runTest(dispatcher) {
        val (vm, _) = viewModel()
        vm.open(ChatTarget(gateway, null, null, nonce = 1))
        vm.addAttachments(listOf(attachment("old")))
        // Another chat takes the composer; the new chat's file waits in its tray.
        vm.open(ChatTarget(gateway, "s1", "Chat"))

        vm.open(ChatTarget(gateway, null, null, nonce = 2, draft = ComposeDraft(attachments = listOf(attachment("p")))))

        assertEquals(listOf("p"), vm.attachments.value.map { it.id })
    }

    /** What is typed and attached in the open chat. */
    private val ChatViewModel.holds get() = composer.text.toString() to attachments.value.map { it.id }

    /** Opens [chat] and lets it settle, as the app does when the greeting has it [given] the open one's text and files. */
    private fun TestScope.opens(vm: ChatViewModel, chat: ChatTarget, given: Boolean = false) {
        if (given) vm.give { chat }
        vm.open(chat)
        runCurrent()
    }

    @Test
    fun whatWasTypedAndAttachedGoesAlongWhenTheNewChatIsGivenToAnotherProfile() = runTest(dispatcher) {
        val drafts = DraftStore(InMemoryKeyValueStore())
        val (vm, _) = viewModel(drafts)
        opens(vm, ChatTarget(gateway, null, null, nonce = 1))
        vm.composer.setTextAndPlaceCursorAtEnd("half typed")
        vm.addAttachments(listOf(attachment("a")))

        opens(vm, ChatTarget(gateway, null, null, nonce = 2, profile = "work"), given = true)
        assertEquals("half typed" to listOf("a"), vm.holds)

        // It is that one's draft from then on, and no longer the first one's.
        assertEquals(listOf(null, "half typed"), listOf(null, "work").map { drafts.get(gateway.gatewayUrl, null, it) })
        opens(vm, ChatTarget(gateway, null, null, nonce = 3))
        assertEquals("" to emptyList(), vm.holds)
        opens(vm, ChatTarget(gateway, null, null, nonce = 4, profile = "work"))
        assertEquals("half typed" to listOf("a"), vm.holds)
    }

    @Test
    fun whatGoesAlongComesAfterWhatWasLeftUnsentThere() = runTest(dispatcher) {
        val drafts = DraftStore(InMemoryKeyValueStore())
        drafts.set(gateway.gatewayUrl, null, "left there", "work")
        val (vm, _) = viewModel(drafts)
        opens(vm, ChatTarget(gateway, null, null, nonce = 1))
        vm.composer.setTextAndPlaceCursorAtEnd("half typed")

        opens(vm, ChatTarget(gateway, null, null, nonce = 2, profile = "work"), given = true)
        assertEquals("left there\nhalf typed", vm.composer.text.toString())
        assertEquals("left there\nhalf typed", drafts.get(gateway.gatewayUrl, null, "work"))
    }

    @Test
    fun nothingGoesAlongToAnyOtherChatThanTheOneItWasGivenTo() = runTest(dispatcher) {
        val (vm, _) = viewModel()
        val first = ChatTarget(gateway, null, null, nonce = 1)
        opens(vm, first)
        vm.composer.setTextAndPlaceCursorAtEnd("only for work")
        vm.addAttachments(listOf(attachment("a")))

        // Another chat opens before that one does.
        val given = ChatTarget(gateway, null, null, nonce = 2, profile = "work")
        vm.give { given }
        opens(vm, ChatTarget(gateway, null, null, nonce = 3, profile = "ops"))
        assertEquals("" to emptyList(), vm.holds)
        // Nor does it to a later one of the profile it was meant for.
        opens(vm, given.copy(nonce = 4))
        assertEquals("" to emptyList(), vm.holds)

        opens(vm, first.copy(nonce = 5))
        assertEquals("only for work" to listOf("a"), vm.holds)
        opens(vm, ChatTarget(gateway, "s1", "Chat"))
        assertEquals("" to emptyList(), vm.holds)
    }

    /** The drafts on [disk], where [profile]'s are written only once [write] is there, and read only once [read] is. */
    private fun slowly(
        disk: KeyValueStore, profile: String, write: CompletableDeferred<Unit>? = null, read: CompletableDeferred<Unit>? = null,
    ) = DraftStore(object : KeyValueStore by disk {
        override suspend fun put(key: String, value: String) {
            if (key.endsWith("#$profile")) write?.await()
            disk.put(key, value)
        }
        override suspend fun get(key: String): String? {
            if (key.endsWith("#$profile")) read?.await()
            return disk.get(key)
        }
    })

    /** What is saved on [disk] as the new chat's draft of each of these profiles. */
    private suspend fun saved(disk: KeyValueStore, vararg profiles: String?) =
        DraftStore(disk).let { next -> profiles.map { next.get(gateway.gatewayUrl, null, it) } }

    @Test
    fun aDraftTypedWhileTheOneBeforeStillMovesStays() = runTest(dispatcher) {
        val disk = InMemoryKeyValueStore()
        val write = CompletableDeferred<Unit>()
        val (vm, _) = viewModel(slowly(disk, "work", write = write))
        opens(vm, ChatTarget(gateway, null, null, nonce = 1))
        vm.composer.setTextAndPlaceCursorAtEnd("for work")
        opens(vm, ChatTarget(gateway, null, null, nonce = 2, profile = "work"), given = true)

        // Back in the first one before that is saved, something else is typed and left there.
        opens(vm, ChatTarget(gateway, null, null, nonce = 3))
        vm.composer.setTextAndPlaceCursorAtEnd("for myself")
        advanceTimeBy(1_000)
        opens(vm, ChatTarget(gateway, "s1", "Chat"))
        write.complete(Unit)
        runCurrent()

        assertEquals(listOf("for myself", "for work"), saved(disk, null, "work"))
    }

    @Test
    fun whatWasGivenIsStillThereWhenItsNewChatIsLeftAndOpenedAgainBeforeItIsSaved() = runTest(dispatcher) {
        val disk = InMemoryKeyValueStore()
        DraftStore(disk).set(gateway.gatewayUrl, null, "left there", "work")
        val write = CompletableDeferred<Unit>()
        val (vm, _) = viewModel(slowly(disk, "work", write = write))
        opens(vm, ChatTarget(gateway, null, null, nonce = 1, profile = "work"))
        opens(vm, ChatTarget(gateway, null, null, nonce = 2))
        vm.composer.setTextAndPlaceCursorAtEnd("for work")
        vm.addAttachments(listOf(attachment("a")))

        opens(vm, ChatTarget(gateway, null, null, nonce = 3, profile = "work"), given = true)
        opens(vm, ChatTarget(gateway, "s1", "Chat"))
        opens(vm, ChatTarget(gateway, null, null, nonce = 4, profile = "work"))
        opens(vm, ChatTarget(gateway, "s1", "Chat"))
        write.complete(Unit)
        runCurrent()

        assertEquals(listOf(null, "left there\nfor work"), saved(disk, null, "work"))
        opens(vm, ChatTarget(gateway, null, null, nonce = 5, profile = "work"))
        assertEquals("left there\nfor work" to listOf("a"), vm.holds)
    }

    @Test
    fun givenOnToAThirdProfileAtOnceItAllGoesThere() = runTest(dispatcher) {
        val disk = InMemoryKeyValueStore()
        DraftStore(disk).set(gateway.gatewayUrl, null, "left there", "work")
        val read = CompletableDeferred<Unit>()
        val (vm, _) = viewModel(slowly(disk, "work", read = read))
        connection.start(gateway.gatewayUrl)
        vm.connectionState.first { it is ConnectionState.Connected }
        opens(vm, ChatTarget(gateway, null, null, nonce = 1))
        vm.composer.setTextAndPlaceCursorAtEnd("half typed")
        vm.addAttachments(listOf(attachment("a")))

        // What was left unsent in the second is still being read as it is given to the third.
        opens(vm, ChatTarget(gateway, null, null, nonce = 2, profile = "work"), given = true)
        opens(vm, ChatTarget(gateway, null, null, nonce = 3, profile = "ops"), given = true)
        // Nor is it sent there without its text.
        vm.send(null)
        runCurrent()
        assertEquals(emptyList(), sent.filter { "session.create" in it || "prompt.submit" in it })
        read.complete(Unit)
        runCurrent()

        assertEquals("left there\nhalf typed" to listOf("a"), vm.holds)
        assertEquals(listOf(null, null, "left there\nhalf typed"), saved(disk, null, "work", "ops"))
    }

    @Test
    fun closedWhileWhatWasGivenIsStillBeingSavedItIsNotLost() = runTest(dispatcher) {
        val disk = InMemoryKeyValueStore()
        DraftStore(disk).set(gateway.gatewayUrl, null, "left there", "work")
        val write = CompletableDeferred<Unit>()
        val (vm, _) = viewModel(slowly(disk, "work", write = write))
        opens(vm, ChatTarget(gateway, null, null, nonce = 1))
        vm.composer.setTextAndPlaceCursorAtEnd("for work")
        opens(vm, ChatTarget(gateway, null, null, nonce = 2, profile = "work"), given = true)
        viewModels.clear()
        write.complete(Unit)
        runCurrent()

        assertEquals(listOf(null, "left there\nfor work"), saved(disk, null, "work"))
    }

    @Test
    fun whatWasLeftIsThereWhenItsChatIsOpenedAgainAtOnce() = runTest(dispatcher) {
        // The app's own work gets its turn later than the screen's.
        val later = CoroutineScope(backgroundScope.coroutineContext + StandardTestDispatcher(testScheduler))
        val (vm, _) = viewModel(appScope = later)
        vm.open(ChatTarget(gateway, null, null, nonce = 1))
        vm.composer.setTextAndPlaceCursorAtEnd("half typed")
        vm.open(ChatTarget(gateway, "s1", "Chat"))
        vm.open(ChatTarget(gateway, null, null, nonce = 2))

        assertEquals("half typed", vm.composer.text.toString())
    }

    @Test
    fun closedBeforeItsDraftIsReadAChatKeepsWhatWasTypedMeanwhile() = runTest(dispatcher) {
        val disk = InMemoryKeyValueStore()
        DraftStore(disk).set(gateway.gatewayUrl, null, "left there", "work")
        val read = CompletableDeferred<Unit>()
        val (vm, _) = viewModel(slowly(disk, "work", read = read))
        opens(vm, ChatTarget(gateway, null, null, nonce = 1, profile = "work"))
        vm.composer.setTextAndPlaceCursorAtEnd("typed at once")
        viewModels.clear()
        read.complete(Unit)
        runCurrent()

        assertEquals(listOf("left there\ntyped at once"), saved(disk, "work"))
    }

    @Test
    fun whatIsTypedBeforeADraftIsReadGoesAfterIt() = runTest(dispatcher) {
        val disk = InMemoryKeyValueStore()
        DraftStore(disk).set(gateway.gatewayUrl, null, "left there", "work")
        val read = CompletableDeferred<Unit>()
        val (vm, _) = viewModel(slowly(disk, "work", read = read))
        val work = ChatTarget(gateway, null, null, nonce = 1, profile = "work")
        opens(vm, work)
        vm.composer.setTextAndPlaceCursorAtEnd("first")
        opens(vm, ChatTarget(gateway, "s1", "Chat"))
        opens(vm, work.copy(nonce = 2))
        vm.composer.setTextAndPlaceCursorAtEnd("second")
        read.complete(Unit)
        runCurrent()

        assertEquals("left there\nfirst\nsecond", vm.composer.text.toString())
        advanceTimeBy(1_000)
        assertEquals(listOf("left there\nfirst\nsecond"), saved(disk, "work"))
    }

    /** Types [text] and waits until it is saved. */
    private fun TestScope.types(vm: ChatViewModel, text: String) {
        vm.composer.setTextAndPlaceCursorAtEnd(text)
        Snapshot.sendApplyNotifications()
        advanceTimeBy(1_000)
    }

    /**
     * The app's own window and another, on the same drafts, with a new chat of the launch profile open in the first and one of
     * [profile] in the other. [test] ends with what is saved for the launch profile's new chat and for work's.
     */
    private fun inTwoWindows(profile: String?, test: suspend TestScope.(main: ChatViewModel, other: ChatViewModel, close: () -> Unit) -> Pair<String?, String?>) =
        runTest(dispatcher) {
            val disk = InMemoryKeyValueStore()
            val drafts = DraftStore(disk)
            val window = ViewModelStore()
            val (main, _) = viewModel(drafts)
            val (other, _) = viewModel(drafts, window = window)
            opens(main, ChatTarget(gateway, null, null, nonce = 1))
            opens(other, ChatTarget(gateway, null, null, nonce = 100, profile = profile))
            val (own, work) = test(main, other) { window.clear() }
            window.clear()
            opens(main, stored)
            runCurrent()
            assertEquals(listOf(own, work), saved(disk, null, "work"))
        }

    private val toWork = ChatTarget(gateway, null, null, nonce = 2, profile = "work")
    private val stored = ChatTarget(gateway, "s1", "Chat")

    @Test
    fun aNewChatLeftEmptyInAnotherWindowDoesNotEraseWhatItsProfileWasGiven() {
        for (closedFirst in listOf(true, false)) inTwoWindows("work") { main, _, close ->
            types(main, "for work")
            if (closedFirst) close()
            opens(main, toWork, given = true)
            opens(main, stored)
            close()
            null to "for work"
        }
    }

    @Test
    fun whatAnotherWindowTypedInTheNewChatStaysThereWhenItIsGivenAway() {
        for (closedFirst in listOf(true, false)) inTwoWindows(null) { main, other, close ->
            types(other, "of the other window")
            if (closedFirst) close()
            opens(main, toWork, given = true)
            assertEquals("", main.composer.text.toString())
            "of the other window" to null
        }
    }

    @Test
    fun typedInBothWindowsBothStay() {
        // Whichever goes on, and whichever is closed first.
        for (closedFirst in listOf(true, false)) inTwoWindows("work") { main, other, close ->
            types(other, "of the other")
            types(main, "for work")
            opens(main, toWork, given = true)
            assertEquals("of the other\nfor work", main.composer.text.toString())
            types(other, "of the other, and more")
            if (closedFirst) close() else opens(main, stored)
            null to "of the other, and more\nfor work"
        }
        inTwoWindows("work") { main, other, _ ->
            types(main, "for work")
            opens(main, toWork, given = true)
            types(other, "of the other")
            types(main, "for work, and more")
            null to "for work, and more\nof the other"
        }
    }

    @Test
    fun whatAWindowOnlyReadIsNotSavedAgainAfterItWasSentOrGivenAwayInAnother() = runTest(dispatcher) {
        val disk = InMemoryKeyValueStore()
        val drafts = DraftStore(disk)
        val window = ViewModelStore()
        val (main, _) = viewModel(drafts)
        opens(main, ChatTarget(gateway, null, null, nonce = 1))
        types(main, "for work")
        val (other, _) = viewModel(drafts, window = window)
        opens(other, ChatTarget(gateway, null, null, nonce = 100))
        assertEquals("for work", other.composer.text.toString())
        opens(main, toWork, given = true)
        window.clear()
        runCurrent()
        assertEquals(listOf(null, "for work"), saved(disk, null, "work"))
    }

    @Test
    fun aDraftFinishedInAnotherWindowStaysAsItIsWhateverThisOneDoesWithWhatItHad() {
        val plan = "Make a plan\nDo not publish\nSend it for review"
        for (given in listOf(false, true)) runTest(dispatcher) {
            val disk = InMemoryKeyValueStore()
            val drafts = DraftStore(disk)
            val window = ViewModelStore()
            val (main, _) = viewModel(drafts)
            opens(main, ChatTarget(gateway, null, null, nonce = 1))
            types(main, "Do not publish")
            val (other, _) = viewModel(drafts, window = window)
            opens(other, ChatTarget(gateway, null, null, nonce = 100))
            assertEquals("Do not publish", other.composer.text.toString())
            types(other, plan)
            window.clear()

            if (given) opens(main, toWork, given = true) else types(main, "New task")
            opens(main, stored)
            assertEquals(if (given) listOf(plan, "Do not publish") else listOf("$plan\nNew task", null), saved(disk, null, "work"))
        }
    }

    /** A photo is taken for the open chat, and read once this is completed; cancelled as the app's pickers are with their chat. */
    private fun TestScope.takesPhoto(vm: ChatViewModel): CompletableDeferred<Unit> {
        val read = CompletableDeferred<Unit>()
        vm.reading(backgroundScope.launch { read.await(); vm.addAttachments(listOf(attachment("photo"))) })
        return read
    }

    @Test
    fun aNewChatIsGivenAwayOnceItsPhotoIsReadAndNotSentMeanwhile() = runTest(dispatcher) {
        val (vm, _) = viewModel()
        connection.start(gateway.gatewayUrl)
        vm.connectionState.first { it is ConnectionState.Connected }
        val first = ChatTarget(gateway, null, null, nonce = 1)
        opens(vm, first)
        vm.composer.setTextAndPlaceCursorAtEnd("look at this")
        val read = takesPhoto(vm)
        var given = 0
        vm.give { toWork.also { given++ } }
        vm.send(null)
        // Its own profile's name comes in, which leaves it the chat it is.
        opens(vm, first.copy(profile = "default", launchByName = true))
        vm.send(null)
        runCurrent()
        assertEquals(0 to emptyList(), given to sent.filter { "session.create" in it || "prompt.submit" in it })

        read.complete(Unit)
        runCurrent()
        assertEquals(1, given)
        opens(vm, toWork)
        assertEquals("look at this" to listOf("photo"), vm.holds)
    }

    @Test
    fun aPhotoThatIsOneTooManyWhereItsChatGoesStaysWithTheRestOfIt() {
        for ((there, here) in listOf(9 to 0, 10 to 0, 9 to 2)) runTest(dispatcher) {
            val (vm, _) = viewModel()
            val left = (1..there).map { "left$it" }
            val mine = (1..here).map { "mine$it" } + "photo"
            opens(vm, toWork)
            vm.addAttachments(left.map(::attachment))
            opens(vm, ChatTarget(gateway, null, null, nonce = 3))
            vm.composer.setTextAndPlaceCursorAtEnd("look at this")
            vm.addAttachments(mine.dropLast(1).map(::attachment))
            val read = takesPhoto(vm)
            vm.give { toWork.copy(nonce = 4) }
            read.complete(Unit)
            runCurrent()
            opens(vm, toWork.copy(nonce = 4))

            val fits = there + mine.size <= OutgoingAttachment.MAX_COUNT
            assertEquals(if (fits) "look at this" to left + mine else "" to left, vm.holds)
            assertEquals(ComposerNotice.TooManyAttachments(OutgoingAttachment.MAX_COUNT).takeUnless { fits }, vm.attachmentError.value)
            opens(vm, ChatTarget(gateway, null, null, nonce = 5))
            assertEquals(if (fits) "" to emptyList() else "look at this" to mine, vm.holds)
        }
    }

    @Test
    fun aNewChatStaysWhereItIsWhenItsPhotoTakesTooLongAndCanBeSentThen() = runTest(dispatcher) {
        val (vm, _) = viewModel()
        connection.start(gateway.gatewayUrl)
        vm.connectionState.first { it is ConnectionState.Connected }
        opens(vm, ChatTarget(gateway, null, null, nonce = 1))
        vm.composer.setTextAndPlaceCursorAtEnd("look at this")
        takesPhoto(vm)
        vm.give { error("the photo isn't read") }
        advanceTimeBy(31_000)
        vm.send(null)
        runCurrent()
        assertEquals(1, sent.count { "session.create" in it })
    }

    @Test
    fun aChatOpenedMeanwhileIsNotHeldUpByWhatIsReadForTheOneBefore() = runTest(dispatcher) {
        val (vm, _) = viewModel()
        connection.start(gateway.gatewayUrl)
        vm.connectionState.first { it is ConnectionState.Connected }
        opens(vm, ChatTarget(gateway, null, null, nonce = 1))
        // A read that ends only when it gets there, though its chat was left.
        val end = CompletableDeferred<Unit>()
        val read = backgroundScope.launch { withContext(NonCancellable) { end.await() } }
        vm.reading(read)
        vm.give { error("another chat is open") }
        read.cancel()
        opens(vm, ChatTarget(gateway, null, null, nonce = 3, profile = "ops"))
        vm.composer.setTextAndPlaceCursorAtEnd("for ops")
        vm.send(null)
        runCurrent()
        assertEquals(1, sent.count { "session.create" in it })

        opens(vm, ChatTarget(gateway, null, null, nonce = 4))
        vm.composer.setTextAndPlaceCursorAtEnd("for work")
        opens(vm, toWork.copy(nonce = 5), given = true)
        assertEquals("for work" to emptyList(), vm.holds)
        end.complete(Unit)
        runCurrent()
    }

    @Test
    fun whatIsBeingDictatedGoesAlongOnceItIsWrittenDown() = runTest(dispatcher) {
        val finished = CompletableDeferred<Unit>()
        val written = CompletableDeferred<Unit>()
        val (vm, _) = viewModel(deviceDictation = object : DeviceDictation {
            override fun available() = true
            override suspend fun listen(onPartial: (String) -> Unit, onLevel: (Float) -> Unit): String {
                onPartial("ask them")
                finished.await()
                written.await()
                return "ask them about the invoice"
            }
            override fun finish() { finished.complete(Unit) }
        })
        opens(vm, ChatTarget(gateway, null, null, nonce = 1))
        vm.toggleDictation()
        runCurrent()
        assertEquals("ask them", vm.composer.text.toString())

        var given = false
        vm.give { toWork.also { given = true } }
        runCurrent()
        assertTrue(finished.isCompleted)
        assertTrue(!given)
        written.complete(Unit)
        runCurrent()
        assertTrue(given)
        opens(vm, toWork)
        assertEquals("ask them about the invoice", vm.composer.text.toString())
    }

    @Test
    fun aPictureStillBeingPastedIsWaitedForToo() = runTest(dispatcher) {
        val (vm, _) = viewModel()
        val first = ChatTarget(gateway, null, null, nonce = 1)
        opens(vm, first)
        val read = CompletableDeferred<Unit>()
        vm.pasteImages(first) { listOf(attachment("photo")).also { read.await() } to null }
        vm.give { toWork }
        val named = async { vm.composerSettled() }
        runCurrent()
        assertTrue(named.isActive)
        read.complete(Unit)
        runCurrent()
        assertTrue(named.isCompleted)
        opens(vm, toWork)
        assertEquals("" to listOf("photo"), vm.holds)
    }

    @Test
    fun givenToTheSameProfileByItsNameTheDraftStaysTheOneItIs() = runTest(dispatcher) {
        val drafts = DraftStore(InMemoryKeyValueStore())
        val (vm, _) = viewModel(drafts)
        opens(vm, ChatTarget(gateway, null, null, nonce = 1))
        vm.composer.setTextAndPlaceCursorAtEnd("half typed")
        vm.addAttachments(listOf(attachment("a")))
        advanceTimeBy(1_000)

        opens(vm, ChatTarget(gateway, null, null, nonce = 2, profile = "default", launchByName = true), given = true)
        assertEquals("half typed" to listOf("a"), vm.holds)
        assertEquals("half typed", drafts.get(gateway.gatewayUrl, null))
        advanceTimeBy(1_000)
        assertEquals("half typed", drafts.get(gateway.gatewayUrl, null))
    }

    @Test
    fun withMoreFilesThanAMessageTakesNothingGoesAlong() = runTest(dispatcher) {
        val (vm, _) = viewModel()
        val work = ChatTarget(gateway, null, null, nonce = 1, profile = "work")
        val left = (1..OutgoingAttachment.MAX_COUNT).map { attachment("f$it") }
        opens(vm, work)
        vm.composer.setTextAndPlaceCursorAtEnd("left there")
        vm.addAttachments(left)
        opens(vm, ChatTarget(gateway, null, null, nonce = 2))
        vm.composer.setTextAndPlaceCursorAtEnd("look at this")
        vm.addAttachments(listOf(attachment("photo")))

        opens(vm, work.copy(nonce = 3), given = true)
        assertEquals("left there" to left.map { it.id }, vm.holds)
        assertEquals(ComposerNotice.TooManyAttachments(OutgoingAttachment.MAX_COUNT), vm.attachmentError.value)
        vm.removeAttachment("f1")
        opens(vm, ChatTarget(gateway, null, null, nonce = 4))
        assertEquals("look at this" to listOf("photo"), vm.holds)

        // With one less there it is as many as it takes.
        opens(vm, work.copy(nonce = 5), given = true)
        assertEquals("left there\nlook at this" to left.drop(1).map { it.id } + "photo", vm.holds)
        assertNull(vm.attachmentError.value)
    }

    @Test
    fun aNewChatThatGoesByItsProfilesNameIsMadeThereWhoeverTheGatewayRunsAs() = runTest(dispatcher) {
        val (vm, _) = viewModel()
        connection.start(gateway.gatewayUrl)
        vm.connectionState.first { it is ConnectionState.Connected }
        vm.open(ChatTarget(gateway, null, null, nonce = 1, profile = "default", launchByName = true))
        vm.composer.setTextAndPlaceCursorAtEnd("for this one only")
        vm.send(null)
        val create = sent.map { Json.parseToJsonElement(it).jsonObject }.first { it["method"]?.jsonPrimitive?.content == "session.create" }
        assertEquals("default", create["params"]?.jsonObject?.get("profile")?.jsonPrimitive?.content)
    }

    @Test
    fun givenToAProfileWhileItIsNotKnownWhoseItWasTheFirstMessageGoesToThatOneWithAllThatWasTyped() {
        // Whichever is picked, the gateway is asked by its name: it may run as any of them.
        for (picked in listOf("default", "research")) runTest(dispatcher) {
            sent.clear()
            val (vm, _) = viewModel(answer = { if (it == "session.create") """{"session_id":"rt1"}""" else null })
            connection.start(gateway.gatewayUrl)
            vm.connectionState.first { it is ConnectionState.Connected }
            opens(vm, ChatTarget(gateway, null, null, nonce = 1))
            vm.composer.setTextAndPlaceCursorAtEnd("moving")
            opens(vm, ChatTarget(gateway, null, null, nonce = 2, profile = picked), given = true)
            vm.send(null)
            runCurrent()
            val frames = sent.map { Json.parseToJsonElement(it).jsonObject }
            fun param(method: String, name: String) =
                frames.first { it["method"]?.jsonPrimitive?.content == method }["params"]?.jsonObject?.get(name)?.jsonPrimitive?.content
            assertEquals(picked, param("session.create", "profile"))
            assertEquals("moving", param("prompt.submit", "text"))
        }
    }

    @Test
    fun pickingAProjectKeepsTheNewChatAndStartsItThere() = runTest(dispatcher) {
        val (vm, host) = viewModel()
        connection.start(gateway.gatewayUrl)
        vm.connectionState.first { it is ConnectionState.Connected }
        val fresh = ChatTarget(gateway, null, null, nonce = 1)
        vm.open(fresh)
        val chat = assertNotNull(host.session.value)
        vm.composer.setTextAndPlaceCursorAtEnd("half typed")
        vm.addAttachments(listOf(attachment("a")))

        // The greeting's project menu moves the chat before anything was sent in it.
        vm.open(fresh.copy(cwd = "/srv/site"))

        assertSame(chat, host.session.value)
        assertEquals("half typed", vm.composer.text.toString())
        assertEquals(listOf("a"), vm.attachments.value.map { it.id })
        vm.send(null)
        val create = sent.map { Json.parseToJsonElement(it).jsonObject }.first { it["method"]?.toString() == "\"session.create\"" }
        assertEquals("\"/srv/site\"", create["params"]?.jsonObject?.get("cwd")?.toString())
    }

    @Test
    fun anEmptyListItemLeftAtTheEndIsntSent() = runTest(dispatcher) {
        val (vm, _) = viewModel()
        connection.start(gateway.gatewayUrl)
        vm.connectionState.first { it is ConnectionState.Connected }
        vm.open(ChatTarget(gateway, null, null, nonce = 1))
        // What Enter after the last item leaves behind.
        vm.composer.setTextAndPlaceCursorAtEnd("1. eggs\n2. bread\n3. ")
        vm.send(null)
        // The fake gateway can't start the chat, so what was sent comes back to the composer as it went out.
        assertEquals("1. eggs\n2. bread", vm.composer.text.toString())
    }

    private val scribe = BotIdentity("scribe", "Scribe")

    @Test
    fun aShareToABotGoesAfterWhatWasTypedInItsChat() = runTest(dispatcher) {
        val drafts = DraftStore(InMemoryKeyValueStore())
        drafts.set(gateway.gatewayUrl, "b1", "my own note", "scribe")
        val (vm, _) = viewModel(drafts)

        vm.open(ChatTarget(gateway, "b1", "Scribe", profile = "scribe", bot = scribe, draft = ComposeDraft(text = "shared link", attachments = listOf(attachment("p")))))

        assertEquals("my own note\nshared link", vm.composer.text.toString())
        assertEquals(listOf("p"), vm.attachments.value.map { it.id })
        assertTrue(vm.state.value.messages.none { it is ChatMessage.User })
    }

    @Test
    fun aShareIntoTheOpenBotChatKeepsItsTextAndFiles() = runTest(dispatcher) {
        val (vm, _) = viewModel()
        vm.open(ChatTarget(gateway, "b1", "Scribe", profile = "scribe", bot = scribe))
        vm.composer.setTextAndPlaceCursorAtEnd("half typed")
        vm.addAttachments(listOf(attachment("old")))

        vm.open(ChatTarget(gateway, "b1", "Scribe", profile = "scribe", bot = scribe, draft = ComposeDraft(text = "shared", attachments = listOf(attachment("p")))))

        assertEquals("half typed\nshared", vm.composer.text.toString())
        assertEquals(listOf("old", "p"), vm.attachments.value.map { it.id })
    }

    @Test
    fun aSharedPictureAloneKeepsTheBotChatsText() = runTest(dispatcher) {
        val drafts = DraftStore(InMemoryKeyValueStore())
        drafts.set(gateway.gatewayUrl, "b1", "my own note", "scribe")
        val (vm, _) = viewModel(drafts)

        vm.open(ChatTarget(gateway, "b1", "Scribe", profile = "scribe", bot = scribe, draft = ComposeDraft(attachments = listOf(attachment("p")))))

        assertEquals("my own note", vm.composer.text.toString())
        assertEquals(listOf("p"), vm.attachments.value.map { it.id })
    }

    @Test
    fun aShareThatOverfillsTheBotChatsTraySaysSo() = runTest(dispatcher) {
        val (vm, _) = viewModel()
        vm.open(ChatTarget(gateway, "b1", "Scribe", profile = "scribe", bot = scribe))
        vm.addAttachments((1..3).map { attachment("old$it") })
        val shared = (1..OutgoingAttachment.MAX_COUNT).map { attachment("f$it") }

        // The share sheet sent more files than fit, and the tray already holds some.
        vm.open(ChatTarget(gateway, "b1", "Scribe", profile = "scribe", bot = scribe, draft = ComposeDraft(attachments = shared, notice = "Only the first 10 files were attached.")))

        assertEquals(OutgoingAttachment.MAX_COUNT, vm.attachments.value.size)
        // Not "the first 10 were attached": only 7 of them were.
        assertEquals(ComposerNotice.TooManyAttachments(OutgoingAttachment.MAX_COUNT), vm.attachmentError.value)
    }

    @Test
    fun aFileOverTheSizeLimitStaysOutOfTheTray() = runTest(dispatcher) {
        val (vm, _) = viewModel()
        // A drop or a share comes without the picker's check; past what the gateway takes it couldn't be sent.
        val huge = OutgoingAttachment(
            "d1", "dump.bin", "application/octet-stream", ByteArray(0),
            source = dev.hermeskotlin.core.chat.AttachmentSource(OutgoingAttachment.MAX_BYTES + 1L) { error("not read") },
        )

        vm.addAttachments(listOf(attachment("ok"), huge))

        assertEquals(listOf("ok"), vm.attachments.value.map { it.id })
        assertEquals(ComposerNotice.FileTooLarge("dump.bin", 100), vm.attachmentError.value)
    }

    @Test
    fun sharedFilesStopAtTheTrayLimit() = runTest(dispatcher) {
        val (vm, _) = viewModel()
        val many = (1..OutgoingAttachment.MAX_COUNT + 2).map { attachment("f$it") }

        vm.open(ChatTarget(gateway, null, null, nonce = 1, draft = ComposeDraft(attachments = many)))

        assertEquals(OutgoingAttachment.MAX_COUNT, vm.attachments.value.size)
    }

    @Test
    fun theVoiceShortcutAsksTheScreenToDictate() = runTest(dispatcher) {
        val (vm, _) = viewModel()

        vm.open(ChatTarget(gateway, null, null, nonce = 1, draft = ComposeDraft(start = DraftStart.Dictation)))

        assertEquals(ChatRequest.StartDictation, vm.requests.first())
    }

    @Test
    fun aChatOpenedToTypeInAsksTheScreenForTheKeyboard() = runTest(dispatcher) {
        val (vm, _) = viewModel()

        vm.open(ChatTarget(gateway, null, null, nonce = 1, draft = ComposeDraft(start = DraftStart.Typing)))

        assertEquals(ChatRequest.FocusComposer, vm.requests.first())
    }

    @Test
    fun onlyAChatOpenedToTypeInAsksForTheKeyboard() = runTest(dispatcher) {
        val (vm, _) = viewModel()
        val requests = mutableListOf<ChatRequest>()
        backgroundScope.launch(dispatcher) { vm.requests.collect { requests += it } }

        val starts = listOf(null) + DraftStart.entries.filter { it != DraftStart.Typing }
        starts.forEachIndexed { i, start ->
            vm.open(ChatTarget(gateway, null, null, nonce = i + 1L, draft = ComposeDraft(text = "hi", start = start)))
        }
        vm.open(ChatTarget(gateway, null, null, nonce = 100))

        assertTrue(ChatRequest.FocusComposer !in requests, "asked for the keyboard: $requests")
    }

    @Test
    fun theCallShortcutStartsVoiceOnceInItsFreshChat() = runTest(dispatcher) {
        val (vm, host) = viewModel()
        connection.start(gateway.gatewayUrl)
        vm.connectionState.first { it is ConnectionState.Connected }
        vm.open(ChatTarget(gateway, "s1", "Previous chat"))
        val previous = host.session.value
        val requests = mutableListOf<ChatRequest>()
        backgroundScope.launch(dispatcher) { vm.requests.collect { requests += it } }

        val call = ChatTarget(gateway, null, null, nonce = 1, draft = ComposeDraft(start = DraftStart.VoiceChat))
        vm.open(call)
        assertEquals(listOf<ChatRequest>(ChatRequest.StartCall), requests)
        assertNotSame(previous, host.session.value)
        assertNull(vm.state.value.storedSessionId)

        // The same shortcut isn't replayed, and a plain new chat starts nothing.
        vm.open(call)
        vm.open(ChatTarget(gateway, null, null, nonce = 2))
        assertEquals(listOf<ChatRequest>(ChatRequest.StartCall), requests)
    }

    @Test
    fun theCallShortcutWaitsForTheGateway() = runTest(dispatcher) {
        val (vm, _) = viewModel()
        val requests = mutableListOf<ChatRequest>()
        backgroundScope.launch(dispatcher) { vm.requests.collect { requests += it } }

        vm.open(ChatTarget(gateway, null, null, nonce = 1, draft = ComposeDraft(start = DraftStart.VoiceChat)))
        assertEquals(emptyList(), requests)

        connection.start(gateway.gatewayUrl)
        vm.connectionState.first { it is ConnectionState.Connected }
        assertEquals(listOf<ChatRequest>(ChatRequest.StartCall), requests)
    }

    @Test
    fun theCallShortcutGivesUpWithANoticeWhenTheGatewayNeverAnswers() = runTest(dispatcher) {
        val (vm, _) = viewModel()
        val requests = mutableListOf<ChatRequest>()
        backgroundScope.launch(dispatcher) { vm.requests.collect { requests += it } }

        vm.open(ChatTarget(gateway, null, null, nonce = 1, draft = ComposeDraft(start = DraftStart.VoiceChat)))
        advanceTimeBy(30_001)

        assertEquals(emptyList(), requests)
        assertEquals(ComposerNotice.CallNotStarted, vm.attachmentError.value)
        // Connecting afterwards doesn't start a call the person has given up on.
        connection.start(gateway.gatewayUrl)
        vm.connectionState.first { it is ConnectionState.Connected }
        assertEquals(emptyList(), requests)
    }

    @Test
    fun theCallShortcutWaitsForThePersonToComeBackToTheApp() = runTest(dispatcher) {
        val (vm, _) = viewModel()
        val requests = mutableListOf<ChatRequest>()
        backgroundScope.launch(dispatcher) { vm.requests.collect { requests += it } }

        vm.open(ChatTarget(gateway, null, null, nonce = 1, draft = ComposeDraft(start = DraftStart.VoiceChat)))
        vm.onScreen(false)
        connection.start(gateway.gatewayUrl)
        vm.connectionState.first { it is ConnectionState.Connected }
        assertEquals(emptyList(), requests)

        vm.onScreen(true)
        assertEquals(listOf<ChatRequest>(ChatRequest.StartCall), requests)
    }

    @Test
    fun aStoredCallStillStartsAfterItsUnreadPositionChanges() = runTest(dispatcher) {
        val (vm, _) = viewModel()
        val requests = mutableListOf<ChatRequest>()
        backgroundScope.launch(dispatcher) { vm.requests.collect { requests += it } }
        vm.onScreen(false)
        val call = ChatTarget(gateway, "s1", "Call target", nonce = 1, draft = ComposeDraft(start = DraftStart.VoiceChat))
        vm.open(call)
        val updated = call.copy(readUpTo = 1_000.0)
        vm.open(updated)
        connection.start(gateway.gatewayUrl)
        vm.connectionState.first { it is ConnectionState.Connected }
        assertEquals(emptyList(), requests)

        vm.onScreen(true)
        vm.open(updated)
        assertEquals(listOf<ChatRequest>(ChatRequest.StartCall), requests)
    }

    @Test
    fun theCallShortcutGivesUpQuietlyWhenThePersonStaysAway() = runTest(dispatcher) {
        val (vm, _) = viewModel()
        val requests = mutableListOf<ChatRequest>()
        backgroundScope.launch(dispatcher) { vm.requests.collect { requests += it } }

        vm.open(ChatTarget(gateway, null, null, nonce = 1, draft = ComposeDraft(start = DraftStart.VoiceChat)))
        vm.onScreen(false)
        connection.start(gateway.gatewayUrl)
        vm.connectionState.first { it is ConnectionState.Connected }
        advanceTimeBy(30_001)
        vm.onScreen(true)

        assertEquals(emptyList(), requests)
        // The gateway was there; the notice would blame it wrongly.
        assertNull(vm.attachmentError.value)
    }

    @Test
    fun theCallShortcutDoesNotFollowThePersonToAnotherChat() = runTest(dispatcher) {
        val (vm, _) = viewModel()
        val requests = mutableListOf<ChatRequest>()
        backgroundScope.launch(dispatcher) { vm.requests.collect { requests += it } }

        vm.open(ChatTarget(gateway, null, null, nonce = 1, draft = ComposeDraft(start = DraftStart.VoiceChat)))
        vm.open(ChatTarget(gateway, "s1", "Another chat"))
        connection.start(gateway.gatewayUrl)
        vm.connectionState.first { it is ConnectionState.Connected }

        assertEquals(emptyList(), requests)
    }

    @Test
    fun reopeningTheOpenChatKeepsItsSession() = runTest(dispatcher) {
        val (vm, host) = viewModel()
        val target = ChatTarget(gateway, "s1", "Chat")
        vm.open(target)
        val first = host.session.value

        vm.open(target)

        assertSame(first, host.session.value)
    }

    @Test
    fun theSameChatWithANewReadPositionKeepsItsSession() = runTest(dispatcher) {
        val (vm, host) = viewModel()
        val target = ChatTarget(gateway, "s1", "Chat")
        vm.open(target)
        val first = assertNotNull(host.session.value)

        // Reopened from a notification: only where the "New messages" line goes has changed.
        vm.open(target.copy(readUpTo = 1_300.0))

        assertSame(first, host.session.value)
    }

    @Test
    fun whereTheReaderWasIsntKeptForTheSameChatReopenedAtANewReadPosition() = runTest(dispatcher) {
        val (vm, _) = viewModel()
        val target = ChatTarget(gateway, "s1", "Chat")
        vm.open(target)
        val key = "s1-list"
        vm.saveViewport(TranscriptViewport(key, "m13", 0, pinned = false, readUpTo = null, savedCopy = false,
            readerNavigated = true, unreadSettled = true, positioned = true, unreadFrom = null, unreadPagesLoaded = 0))
        assertNotNull(vm.viewportFor(key, target))

        // Reopened from a notification: the screen asks before open() has run, and the list opens afresh.
        val reopened = target.copy(readUpTo = 1_300.0)
        assertNull(vm.viewportFor(key, reopened))
        vm.open(reopened)
        assertNull(vm.viewportFor(key, reopened))
    }

    @Test
    fun aShareIntoTheOpenChatJoinsItsComposerWithoutReopeningIt() = runTest(dispatcher) {
        val (vm, _) = viewModel()
        val target = ChatTarget(gateway, "s1", "Chat")
        vm.open(target)
        runCurrent()
        assertEquals(target, vm.readPosition.value?.target)
        vm.composer.setTextAndPlaceCursorAtEnd("half typed")
        vm.addAttachments(listOf(attachment("old")))
        val key = "s1-list"
        vm.saveViewport(TranscriptViewport(key, "m13", 0, pinned = false, readUpTo = null, savedCopy = false,
            readerNavigated = true, unreadSettled = true, positioned = true, unreadFrom = null, unreadPagesLoaded = 0))

        // Picked in the share sheet while it's the chat on screen: the list stays where it was read to.
        val shared = target.copy(draft = ComposeDraft(text = "shared", attachments = listOf(attachment("p"))))
        vm.open(shared)

        assertEquals("half typed\nshared", vm.composer.text.toString())
        assertEquals(listOf("old", "p"), vm.attachments.value.map { it.id })
        assertNotNull(vm.viewportFor(key, shared))
        // The screen, now given the target with the share, still finds the chat's transcript and read position.
        assertEquals(shared, vm.readPosition.value?.target)
        assertEquals(shared, vm.transcript.first { it.owner == shared }.owner)

        // The screen rebuilt (turned) opens the same target again: the share isn't added twice.
        vm.open(shared)
        assertEquals("half typed\nshared", vm.composer.text.toString())
        assertEquals(listOf("old", "p"), vm.attachments.value.map { it.id })
    }

    @Test
    fun theSameChatFromANotificationAfterTheHostClosedGetsAFreshSession() = runTest(dispatcher) {
        val (vm, host) = viewModel()
        val target = ChatTarget(gateway, "s1", "Chat")
        vm.open(target)
        val first = assertNotNull(host.session.value)

        // The session expired while away; the reply's notification reopens the chat with a read position.
        host.close()
        vm.open(target.copy(readUpTo = 1_300.0))

        assertNotSame(first, assertNotNull(host.session.value))
    }
    @Test
    fun sharedReadPositionsAreUsedForRegularAndBotChats() = runTest(dispatcher) {
        for (bot in listOf(false, true)) {
            val reads = mutableListOf<String?>()
            val (vm, _) = viewModel(readState = { request ->
                if (request.url.encodedPath == "/api/sessions/s1") {
                    reads += request.url.parameters["profile"]
                    respond("""{"id":"s1","last_read_at":1200.0}""", HttpStatusCode.OK, json)
                } else null
            })
            connection.start(gateway.gatewayUrl)
            connection.state.first { it is ConnectionState.Connected }
            val target = ChatTarget(gateway, "s1", "Chat", profile = "scribe".takeIf { bot },
                bot = BotIdentity("scribe", "Scribe").takeIf { bot }, readUpTo = 1000.0)
            vm.open(target)
            runCurrent()

            assertEquals(1200.0, assertNotNull(vm.readPosition.value).readUpTo)
            assertEquals(listOf("scribe".takeIf { bot }), reads)
        }
    }

    @Test
    fun untrackedAndUnavailableReadStateKeepTheLocalFallback() = runTest(dispatcher) {
        for (body in listOf("{}", """{"last_read_at":null}""", """{"last_read_at":0}""", """{"last_read_at":-1}""")) {
            val (vm, _) = viewModel(readState = { request ->
                if (request.url.encodedPath == "/api/sessions/s1") respond(body, HttpStatusCode.OK, json) else null
            })
            connection.start(gateway.gatewayUrl)
            connection.state.first { it is ConnectionState.Connected }
            vm.open(ChatTarget(gateway, "s1", "Chat", readUpTo = 1000.0))
            runCurrent()
            assertEquals(1000.0, assertNotNull(vm.readPosition.value).readUpTo, body)
        }
        val (vm, _) = viewModel(readState = { request ->
            if (request.url.encodedPath == "/api/sessions/s1") respond("{}", HttpStatusCode.ServiceUnavailable, json) else null
        })
        connection.start(gateway.gatewayUrl)
        connection.state.first { it is ConnectionState.Connected }
        vm.open(ChatTarget(gateway, "s1", "Chat", readUpTo = 1000.0))
        runCurrent()
        assertEquals(1000.0, assertNotNull(vm.readPosition.value).readUpTo)
    }

    @Test
    fun aLateReadPositionDoesNotCrossGatewayOrProfile() = runTest(dispatcher) {
        val pending = CompletableDeferred<Unit>()
        val (vm, _) = viewModel(readState = { request ->
            if (request.url.encodedPath == "/api/sessions/s1") {
                if (request.url.host == gateway.gatewayUrl.host) pending.await()
                respond("""{"last_read_at":1200.0}""", HttpStatusCode.OK, json)
            } else null
        })
        connection.start(gateway.gatewayUrl)
        connection.state.first { it is ConnectionState.Connected }
        vm.open(ChatTarget(gateway, "s1", "First", profile = "first"))
        runCurrent()
        val next = ChatTarget(SavedGateway("https://other.example.test"), "s1", "Second", profile = "second", readUpTo = 900.0)
        vm.open(next)
        runCurrent()
        pending.complete(Unit)
        runCurrent()

        assertEquals(next, assertNotNull(vm.readPosition.value).target)
        assertEquals(1200.0, vm.readPosition.value?.readUpTo)
    }

    @Test
    fun aReadStateTimeoutKeepsTheLocalBoundaryAndDoesNotJumpLater() = runTest(dispatcher) {
        val pending = CompletableDeferred<Unit>()
        val (vm, _) = viewModel(readState = { request ->
            if (request.url.encodedPath == "/api/sessions/s1") {
                pending.await()
                respond("""{"last_read_at":1500}""", HttpStatusCode.OK, json)
            } else null
        })
        val target = ChatTarget(gateway, "s1", "Chat", readUpTo = 1000.0)
        vm.open(target)
        runCurrent()
        assertNull(vm.readPosition.value)
        advanceTimeBy(5_001)
        runCurrent()
        assertEquals(1000.0, assertNotNull(vm.readPosition.value).readUpTo)
        pending.complete(Unit)
        runCurrent()
        vm.open(target)
        assertEquals(1000.0, vm.readPosition.value?.readUpTo)
    }

    @Test
    fun sharedReadStateDoesNotDependOnTheSocketAlreadyBeingConnected() = runTest(dispatcher) {
        var reads = 0
        val (vm, _) = viewModel(readState = { request ->
            if (request.url.encodedPath == "/api/sessions/s1") {
                reads++
                respond("""{"last_read_at":1500}""", HttpStatusCode.OK, json)
            } else null
        })
        val target = ChatTarget(gateway, "s1", "Chat", readUpTo = 1000.0)
        vm.open(target)
        runCurrent()
        assertEquals(1500.0, vm.readPosition.value?.readUpTo)
        vm.open(target)
        runCurrent()
        assertEquals(1, reads)
    }

    @Test
    fun onlyReachingTheLatestMessagesMarksRegularAndBotChatsRead() = runTest(dispatcher) {
        for (bot in listOf(false, true)) {
            val writes = mutableListOf<Pair<String, String?>>()
            val seen = SeenStore(InMemoryKeyValueStore()) { 1000.0 }
            val (vm, host) = viewModel(seenStore = seen, readState = { request ->
                when {
                    request.url.encodedPath.endsWith("/messages") -> respond(
                        """{"session_id":"s1","messages":[{"id":1,"role":"user","content":"Hello","timestamp":1100},{"id":2,"role":"assistant","content":"Reply","timestamp":1300}]}""",
                        HttpStatusCode.OK, json,
                    )
                    request.url.encodedPath.endsWith("/mutation-snapshot") -> respond("""{"detail":"Not Found"}""", HttpStatusCode.NotFound, json)
                    request.method == HttpMethod.Patch -> {
                        writes += request.url.encodedPath to (request.body as io.ktor.http.content.TextContent).text
                        // A failed shared write keeps the actual local look and is not blindly retried.
                        respond("{}", if (bot) HttpStatusCode.ServiceUnavailable else HttpStatusCode.OK, json)
                    }
                    request.url.encodedPath == "/api/sessions/s1" -> respond("""{"last_read_at":1200}""", HttpStatusCode.OK, json)
                    else -> null
                }
            })
            connection.start(gateway.gatewayUrl)
            connection.state.first { it is ConnectionState.Connected }
            val profile = "scribe".takeIf { bot }
            val target = ChatTarget(gateway, "s1", "Chat", profile = profile, bot = BotIdentity("scribe", "Scribe").takeIf { bot })
            vm.open(target)
            runCurrent()
            vm.markLooked()
            runCurrent()
            assertTrue(writes.isEmpty())
            assertEquals(1000.0, seen.lastLook(gateway.gatewayUrl, "s1", profile))

            val loaded = assertNotNull(host.session.value).state.value
            assertTrue(loaded.historyLoaded, loaded.toString())
            assertTrue(loaded.historyRead, loaded.toString())
            assertTrue(!loaded.running, loaded.toString())
            assertEquals(2, loaded.messages.size, loaded.toString())
            assertEquals(target, vm.readPosition.value?.target)
            vm.readLatest(target, loaded.copy(messages = loaded.messages.dropLast(1)))
            runCurrent()
            assertTrue(writes.isEmpty())
            assertEquals(1000.0, seen.lastLook(gateway.gatewayUrl, "s1", profile))
            vm.onScreen(false)
            vm.readLatest(target, loaded)
            runCurrent()
            assertTrue(writes.isEmpty())
            vm.onScreen(true)
            vm.readLatest(target, loaded.copy(storedSessionId = "other"))
            runCurrent()
            assertTrue(writes.isEmpty())
            vm.readLatest(target, loaded)
            vm.readLatest(target, loaded)
            runCurrent()
            assertEquals(1, writes.size)
            assertEquals("/api/sessions/s1", writes.single().first)
            val body = Json.parseToJsonElement(writes.single().second!!).jsonObject
            assertEquals("false", body["unread"].toString())
            assertEquals(profile, body["profile"]?.let { (it as kotlinx.serialization.json.JsonPrimitive).content })
            assertEquals(1300.0, seen.lastLook(gateway.gatewayUrl, "s1", profile))
            vm.readLatest(target.copy(profile = "other"), loaded)
            runCurrent()
            assertEquals(1, writes.size)
        }
    }

    @Test
    fun reopeningAReadBotChatUsesItsLocalReadWhenTheSharedWriteWasInterrupted() = runTest(dispatcher) {
        val seen = SeenStore(InMemoryKeyValueStore()) { 1250.0 }
        val snapshot = CompletableDeferred<Unit>()
        val writes = mutableListOf<String>()
        val (vm, host) = readableChat(seen, """{"last_read_at":1200}""", writes, snapshot)
        connection.start(gateway.gatewayUrl)
        connection.state.first { it is ConnectionState.Connected }
        val bot = ChatTarget(
            gateway, "s1", "Scribe", profile = "scribe", bot = BotIdentity("scribe", "Scribe"), preferLocalRead = true,
        )
        val other = ChatTarget(gateway, "s2", "Other")
        vm.open(bot)
        runCurrent()
        vm.open(other)
        runCurrent()
        vm.open(bot)
        runCurrent()
        assertEquals(1200.0, vm.readPosition.value?.readUpTo, "Leaving above the latest is not a read")

        vm.readLatest(bot, assertNotNull(host.session.value).state.value)
        runCurrent()
        assertEquals(1300.0, seen.lastLook(gateway.gatewayUrl, "s1", "scribe"))

        vm.open(other)
        runCurrent()
        snapshot.complete(Unit)
        runCurrent()
        assertTrue(writes.isEmpty())

        vm.open(bot.copy(readUpTo = seen.lastLook(gateway.gatewayUrl, "s1", "scribe")))
        runCurrent()
        assertEquals(1300.0, vm.readPosition.value?.readUpTo)

        // An explicit opening still uses the shared watermark.
        vm.open(bot.copy(readUpTo = 1100.0, preferLocalRead = false))
        runCurrent()
        assertEquals(1200.0, vm.readPosition.value?.readUpTo)

        // The local mark remains authoritative for an ordinary switch.
        seen.markUnread(gateway.gatewayUrl, "s1", 1200.0, "scribe")
        vm.open(bot)
        runCurrent()
        assertEquals(1200.0, vm.readPosition.value?.readUpTo)
    }

    @Test
    fun reopeningTheSameBotChatWithADifferentReadPreferenceKeepsItsSessionAndViewport() = runTest(dispatcher) {
        val seen = SeenStore(InMemoryKeyValueStore()) { 1250.0 }
        val writes = mutableListOf<String>()
        val (vm, host) = readableChat(seen, """{"last_read_at":1200}""", writes)
        connection.start(gateway.gatewayUrl)
        connection.state.first { it is ConnectionState.Connected }
        val ordinary = ChatTarget(
            gateway, "s1", "Scribe", profile = "scribe", bot = BotIdentity("scribe", "Scribe"), preferLocalRead = true,
        )
        vm.open(ordinary)
        runCurrent()
        val sessionBefore = assertNotNull(host.session.value)
        val key = Triple(gateway.gatewayUrl, "scribe", "s1")
        val saved = TranscriptViewport(
            conversationKey = key,
            firstKey = "row-1",
            firstOffset = 42,
            pinned = false,
            readUpTo = 1200.0,
            savedCopy = false,
            readerNavigated = true,
            unreadSettled = true,
            positioned = true,
            unreadFrom = "row-2",
            unreadPagesLoaded = 0,
        )
        vm.saveViewport(saved)

        // Reopening the same stored chat from another path with the same readUpTo keeps its session and viewport.
        val explicit = ordinary.copy(preferLocalRead = false)
        vm.open(explicit)
        assertNotNull(vm.readPosition.value, "Same chat must not clear its read position while refreshing")
        runCurrent()
        assertSame(sessionBefore, host.session.value)
        assertEquals(saved, vm.viewportFor(key, explicit))

        // Joining a share into the already-open bot chat still reuses the open session when preferLocalRead differs.
        vm.open(ordinary.copy(draft = ComposeDraft(text = "Shared note")))
        runCurrent()
        assertSame(sessionBefore, host.session.value)
        assertEquals("Shared note", vm.composer.text.toString())
    }

    @Test
    fun reopeningAReadBotChatStillWorksWhenTrackingStartedAfterTheReply() = runTest(dispatcher) {
        // SeenStore initializes lazily after the stored reply (1300); leaving before reading must not poison the look.
        val seen = SeenStore(InMemoryKeyValueStore()) { 1350.0 }
        val snapshot = CompletableDeferred<Unit>()
        val writes = mutableListOf<String>()
        val (vm, host) = readableChat(seen, """{"last_read_at":1200}""", writes, snapshot)
        connection.start(gateway.gatewayUrl)
        connection.state.first { it is ConnectionState.Connected }
        val bot = ChatTarget(
            gateway, "s1", "Scribe", profile = "scribe", bot = BotIdentity("scribe", "Scribe"), preferLocalRead = true,
        )
        val other = ChatTarget(gateway, "s2", "Other")
        vm.open(bot)
        runCurrent()
        vm.open(other)
        runCurrent()
        vm.open(bot)
        runCurrent()
        assertEquals(1200.0, vm.readPosition.value?.readUpTo, "Leaving above the latest is not a read")

        vm.readLatest(bot, assertNotNull(host.session.value).state.value)
        runCurrent()
        vm.open(other)
        runCurrent()
        snapshot.complete(Unit)
        runCurrent()
        assertTrue(writes.isEmpty())

        vm.open(bot)
        runCurrent()
        assertEquals(1300.0, vm.readPosition.value?.readUpTo)
    }

    @Test
    fun aSkewedLocalLookDoesNotHideAnUnreadReplyOnReopen() = runTest(dispatcher) {
        val seen = SeenStore(InMemoryKeyValueStore()) { 1000.0 }
        val writes = mutableListOf<String>()
        val (vm, host) = readableChat(seen, """{"last_read_at":1200}""", writes)
        connection.start(gateway.gatewayUrl)
        connection.state.first { it is ConnectionState.Connected }
        val bot = ChatTarget(
            gateway, "s1", "Scribe", profile = "scribe", bot = BotIdentity("scribe", "Scribe"), preferLocalRead = true,
        )
        val other = ChatTarget(gateway, "s2", "Other")

        // A local look stamped ahead of the gateway clock (clock skew) must not hide a reply at 1300.
        seen.markLooked(gateway.gatewayUrl, "s1", 1320.0, "scribe")
        vm.open(bot)
        runCurrent()
        assertEquals(1200.0, vm.readPosition.value?.readUpTo)

        // After the shared read write succeeds, reopening trusts the gateway watermark rather than a skewed local look.
        vm.readLatest(bot, assertNotNull(host.session.value).state.value)
        runCurrent()
        assertEquals(listOf("/api/sessions/s1"), writes)
        vm.open(other)
        runCurrent()
        vm.open(bot)
        runCurrent()
        assertEquals(1200.0, vm.readPosition.value?.readUpTo)
    }

    /** A chat with a prompt at 1100 and a reply at 1300; the detail route answers [detail], PATCHes go to [writes]. */
    private fun readableChat(seen: SeenStore, detail: String, writes: MutableList<String>,
        snapshot: CompletableDeferred<Unit>? = null, pending: () -> CompletableDeferred<Unit>? = { null }) =
        viewModel(seenStore = seen, answer = {
            if (it == "session.resume") """{"session_id":"s1","running":false}""" else null
        }, readState = { request ->
            when {
                request.url.encodedPath.endsWith("/messages") -> respond(
                    """{"session_id":"s1","messages":[{"id":1,"role":"user","content":"Hello","timestamp":1100},{"id":2,"role":"assistant","content":"Reply","timestamp":1300}]}""",
                    HttpStatusCode.OK, json,
                )
                request.url.encodedPath.endsWith("/mutation-snapshot") -> {
                    snapshot?.await()
                    respond("""{"detail":"No such API endpoint"}""", HttpStatusCode.NotFound, json)
                }
                request.method == HttpMethod.Patch -> {
                    writes += request.url.encodedPath
                    respond("{}", HttpStatusCode.OK, json)
                }
                request.url.encodedPath == "/api/sessions/s1" -> {
                    pending()?.await()
                    respond(detail, HttpStatusCode.OK, json)
                }
                else -> null
            }
        })

    @Test
    fun aChatTheListFoundReadOpensAtItsEnd() = runTest(dispatcher) {
        // Never opened here, from a messaging platform, on a gateway without read tracking: nothing marks it new.
        val seen = SeenStore(InMemoryKeyValueStore()) { 1000.0 }
        val (vm, _) = readableChat(seen, "{}", mutableListOf())
        connection.start(gateway.gatewayUrl)
        connection.state.first { it is ConnectionState.Connected }
        vm.open(ChatTarget(gateway, "s1", "Chat"))
        runCurrent()

        assertNull(assertNotNull(vm.readPosition.value).readUpTo)
    }

    @Test
    fun readingToTheEndStartsSharedTrackingOnlyForNativeChats() = runTest(dispatcher) {
        for ((detail, expected) in listOf(
            """{"source":"desktop","last_read_at":null}""" to true,
            """{"source":" CLI ","last_read_at":null}""" to true,
            """{"source":"desktop","created_source":"custom-bridge","last_read_at":null}""" to false,
            """{"source":"desktop","created_source":"api","last_read_at":null}""" to false,
            """{"source":"desktop","created_source":" CLI ","last_read_at":null}""" to true,
            """{"source":"desktop"}""" to false,
            """{"source":"desktop","last_read_at":-1}""" to false,
            """{"last_read_at":null}""" to false,
            """{"source":"unknown","last_read_at":null}""" to false,
            """{"source":"discord","created_source":"desktop","last_read_at":null}""" to false,
            """{"source":"telegram","last_read_at":null}""" to false,
            """{"source":"custom-bridge","last_read_at":null}""" to false,
            """{"source":"cron","last_read_at":null}""" to false,
            """{"source":"oneshot","last_read_at":null}""" to false,
            """{"source":"discord","last_read_at":0}""" to true,
            """{"source":"telegram","last_read_at":1200}""" to true,
        )) {
            val seen = SeenStore(InMemoryKeyValueStore()) { 1000.0 }
            val writes = mutableListOf<String>()
            val (vm, host) = readableChat(seen, detail, writes)
            connection.start(gateway.gatewayUrl)
            connection.state.first { it is ConnectionState.Connected }
            val target = ChatTarget(gateway, "s1", "Chat")
            vm.open(target)
            runCurrent()
            val loaded = assertNotNull(host.session.value).state.value
            vm.readLatest(target, loaded.copy(messages = loaded.messages.dropLast(1)))
            runCurrent()
            assertTrue(writes.isEmpty(), detail)
            repeat(2) { vm.readLatest(target, loaded) }
            runCurrent()
            assertEquals(if (expected) listOf("/api/sessions/s1") else emptyList(), writes, detail)
            assertEquals(1300.0, seen.lastLook(gateway.gatewayUrl, "s1"), detail)
        }
    }

    @Test
    fun aPendingReadSurvivesAShareButStopsForNewTurnsOrBackgrounding() = runTest(dispatcher) {
        for (event in listOf("share", "background", "turn", "disconnect")) for (delaySnapshot in listOf(true, false)) {
            val release = CompletableDeferred<Unit>()
            val backing = InMemoryKeyValueStore()
            val seen = SeenStore(object : KeyValueStore by backing {
                override suspend fun put(key: String, value: String) {
                    if (!delaySnapshot) release.await()
                    backing.put(key, value)
                }
            }) { 1000.0 }
            val writes = mutableListOf<String>()
            val (vm, host) = readableChat(seen, """{"source":"desktop","last_read_at":null}""", writes,
                snapshot = release.takeIf { delaySnapshot })
            connection.start(gateway.gatewayUrl)
            connection.state.first { it is ConnectionState.Connected }
            val target = ChatTarget(gateway, "s1", "Chat")
            vm.open(target)
            runCurrent()
            val chat = assertNotNull(host.session.value)
            vm.readLatest(target, chat.state.value)
            runCurrent()
            when (event) {
                "share" -> vm.open(target.copy(draft = ComposeDraft(text = "shared")))
                "disconnect" -> connection.stop()
                "background" -> vm.onScreen(false)
                "turn" -> socket!!.push("""{"jsonrpc":"2.0","method":"event","params":{"type":"message.start","session_id":"s1","payload":{}}}""")
            }
            runCurrent()
            assertEquals(event == "turn", chat.state.value.running)
            release.complete(Unit)
            runCurrent()
            assertEquals(1300.0, seen.lastLook(gateway.gatewayUrl, "s1"))
            assertEquals(if (event == "share") listOf("/api/sessions/s1") else emptyList(), writes, "$event, delaySnapshot=$delaySnapshot")
            if (event == "background") {
                vm.onScreen(true)
                repeat(2) { vm.readLatest(target, chat.state.value) }
                runCurrent()
                assertEquals(listOf("/api/sessions/s1"), writes, "delaySnapshot=$delaySnapshot")
            }
        }
    }

    @Test
    fun aGatewayWithoutReadTrackingIsNotWrittenTo() = runTest(dispatcher) {
        val seen = SeenStore(InMemoryKeyValueStore()) { 1000.0 }
        val writes = mutableListOf<String>()
        val (vm, host) = readableChat(seen, """{"id":"s1"}""", writes)
        connection.start(gateway.gatewayUrl)
        connection.state.first { it is ConnectionState.Connected }
        val target = ChatTarget(gateway, "s1", "Chat")
        vm.open(target)
        runCurrent()
        vm.readLatest(target, assertNotNull(host.session.value).state.value)
        runCurrent()

        assertTrue(writes.isEmpty(), writes.toString())
        // Read here all the same.
        assertEquals(1300.0, seen.lastLook(gateway.gatewayUrl, "s1"))
    }

    @Test
    fun aChatReadToItsEndIsCaughtUpUntilTheUserLeaves() = runTest(dispatcher) {
        val seen = SeenStore(InMemoryKeyValueStore()) { 1000.0 }
        val (vm, host) = readableChat(seen, """{"last_read_at":1200}""", mutableListOf())
        connection.start(gateway.gatewayUrl)
        connection.state.first { it is ConnectionState.Connected }
        val target = ChatTarget(gateway, "s1", "Chat", profile = "scribe")
        vm.open(target)
        runCurrent()
        assertNull(seen.caughtUp.value)
        vm.readLatest(target, assertNotNull(host.session.value).state.value)
        runCurrent()
        assertEquals(CaughtUp(gateway.gatewayUrl, "scribe", "s1"), seen.caughtUp.value)

        // Something in the chat's place (a room) is enough, without the app leaving the screen.
        vm.onScreen(false)
        assertNull(seen.caughtUp.value)
        // Marked unread meanwhile: leaving isn't reading, so the mark stays.
        seen.markUnread(gateway.gatewayUrl, "s1", readAt = 1200.0, profile = "scribe")
        vm.markLooked()
        runCurrent()
        assertNull(seen.caughtUp.value)
        assertTrue("s1" in seen.seen(gateway.gatewayUrl, "scribe").first().markedUnread)
        // Shown again on the same end: caught up again without another write.
        vm.onScreen(true)
        vm.readLatest(target, assertNotNull(host.session.value).state.value)
        assertEquals(CaughtUp(gateway.gatewayUrl, "scribe", "s1"), seen.caughtUp.value)
        // Another chat opened lets go of it.
        vm.open(ChatTarget(gateway, "s2", "Other", profile = "scribe"))
        runCurrent()
        assertNull(seen.caughtUp.value)
    }

    @Test
    fun theSameChatReopenedAfterSigningInWaitsForItsReadStateBeforeReading() = runTest(dispatcher) {
        val seen = SeenStore(InMemoryKeyValueStore()) { 1000.0 }
        val writes = mutableListOf<String>()
        var pending: CompletableDeferred<Unit>? = null
        val (vm, host) = readableChat(seen, """{"last_read_at":1200}""", writes) { pending }
        connection.start(gateway.gatewayUrl)
        connection.state.first { it is ConnectionState.Connected }
        val target = ChatTarget(gateway, "s1", "Chat")
        vm.open(target)
        runCurrent()
        val first = assertNotNull(host.session.value).state.value
        vm.readLatest(target, first)
        runCurrent()
        assertEquals(1, writes.size)

        // Signed in again on the same chat: until the gateway answers again, reaching the end records nothing.
        host.close()
        pending = CompletableDeferred()
        vm.open(target)
        runCurrent()
        vm.readLatest(target, assertNotNull(host.session.value).state.value)
        runCurrent()
        assertEquals(1, writes.size)
        assertNull(seen.caughtUp.value)
        pending.complete(Unit)
    }

    @Test
    fun theSameChatReopenedKeepsItsTranscriptWhileTheNewPositionIsRead() = runTest(dispatcher) {
        val seen = SeenStore(InMemoryKeyValueStore()) { 1000.0 }
        var pending: CompletableDeferred<Unit>? = null
        val (vm, _) = viewModel(seenStore = seen, readState = { request ->
            if (request.url.encodedPath == "/api/sessions/s1") {
                pending?.await()
                respond("""{"last_read_at":1200}""", HttpStatusCode.OK, json)
            } else null
        })
        connection.start(gateway.gatewayUrl)
        connection.state.first { it is ConnectionState.Connected }
        val target = ChatTarget(gateway, "s1", "Chat", readUpTo = 1000.0)
        vm.open(target)
        runCurrent()
        assertEquals(1200.0, vm.readPosition.value?.readUpTo)

        // A notification for it: the old position stays (the screen keeps its list) until the new one comes.
        pending = CompletableDeferred()
        val again = target.copy(readUpTo = 1100.0)
        vm.open(again)
        runCurrent()
        assertEquals(target, vm.readPosition.value?.target)
        pending.complete(Unit)
        runCurrent()
        assertEquals(again, vm.readPosition.value?.target)
    }

    @Test
    fun lateLegacyStopReturnsQueuedTextOnlyToItsOwnChat() = runTest(dispatcher) {
        checkLateReturn("session.interrupt", "queued", """{"result":{"status":"interrupted"}}""") { vm ->
            vm.send(RunningSend.Queue)
            vm.state.first { s -> s.messages.any { it is ChatMessage.User && it.queued } }
            vm.interrupt()
        }
    }

    @Test
    fun rejectedSteerCommandReturnsToItsOwnChat() = runTest(dispatcher) {
        checkLateReturn("session.steer", "/steer shorter", """{"error":{"code":4001,"message":"refused"}}""") { it.send(null) }
    }

    @Test
    fun aRefusedRewindAfterSwitchingChatsKeepsTheEditInTheOriginalDraft() = runTest(dispatcher) {
        val (vm, _) = viewModel(readState = { request ->
            if (request.url.encodedPath == "/api/sessions/s1/messages") {
                respond("""{"session_id":"s1","messages":[{"id":1,"role":"user","content":"original","timestamp":1000}]}""", HttpStatusCode.OK, json)
            } else null
        }, answer = { method ->
            when (method) {
                "session.resume" -> """{"session_id":"rt","running":false}"""
                "prompt.submit" -> ReadyGateway.HOLD
                else -> null
            }
        })
        connection.start(gateway.gatewayUrl)
        vm.connectionState.first { it is ConnectionState.Connected }
        val first = ChatTarget(gateway, "s1", "First")
        vm.open(first)
        runCurrent()
        val key = vm.state.value.messages.filterIsInstance<ChatMessage.User>().single().key
        vm.startEdit(key)
        assertEquals(key, vm.editing.value)
        vm.composer.setTextAndPlaceCursorAtEnd("correction")
        vm.send(null)
        runCurrent()
        val call = sent.map { Json.parseToJsonElement(it).jsonObject }.single { it["method"]?.jsonPrimitive?.content == "prompt.submit" }
        vm.open(first.copy(storedSessionId = "s2"))
        runCurrent()
        vm.composer.setTextAndPlaceCursorAtEnd("unrelated")
        socket!!.push("""{"jsonrpc":"2.0","id":${call["id"]},"error":{"code":4001,"message":"refused"}}""")
        runCurrent()
        assertNull(vm.editing.value)
        assertEquals("unrelated", vm.composer.text.toString())
        vm.open(first)
        runCurrent()
        assertEquals("correction", vm.composer.text.toString())
    }

    @Test
    fun undoReturnsTheRemovedPromptToItsOriginalChat() = runTest(dispatcher) {
        checkLateReturn("slash.exec", "/undo", """{"result":{"type":"prefill","message":"removed"}}""", restored = "removed") {
            it.send(null)
        }
    }

    private suspend fun TestScope.checkLateReturn(
        held: String,
        text: String,
        reply: String,
        restored: String = text,
        send: suspend (ChatViewModel) -> Unit,
    ) {
        val (vm, _) = viewModel(answer = { method ->
            when (method) {
                "session.resume" -> """{"session_id":"rt","running":true}"""
                "prompt.submit" -> """{"status":"queued"}"""
                held -> ReadyGateway.HOLD
                else -> null
            }
        })
        connection.start(gateway.gatewayUrl)
        vm.connectionState.first { it is ConnectionState.Connected }
        val first = ChatTarget(gateway, "s1", "First")
        vm.open(first)
        vm.state.first { it.runtimeSessionId == "rt" && it.running }
        vm.composer.setTextAndPlaceCursorAtEnd(text)
        send(vm)
        runCurrent()
        val call = sent.map { Json.parseToJsonElement(it).jsonObject }.last { it["method"]?.jsonPrimitive?.content == held }
        vm.open(first.copy(storedSessionId = "s2"))
        runCurrent()
        vm.composer.setTextAndPlaceCursorAtEnd("unrelated")
        socket!!.push("""{"jsonrpc":"2.0","id":${call["id"]},${reply.removeSurrounding("{", "}")}}""")
        runCurrent()
        assertEquals("unrelated", vm.composer.text.toString())
        vm.open(first)
        runCurrent()
        assertEquals(restored, vm.composer.text.toString())
    }

    @Test
    fun askAsideLeavesAnUnsentDraftAlone() = runTest(dispatcher) {
        val (vm, _) = viewModel()
        val source = CommentSource("reply", LAST_REPLY)
        val selection = SelectionAnchor(listOf("Approved"), 0, 0, 0, 8)
        vm.composer.setTextAndPlaceCursorAtEnd("Keep this")
        vm.askAside(source, selection)
        assertEquals("Keep this", vm.composer.text.toString())
        vm.composer.setTextAndPlaceCursorAtEnd("")
        vm.addAttachments(listOf(attachment("one")))
        vm.askAside(source, selection)
        assertTrue(vm.composer.text.isEmpty())
        vm.removeAttachment("one")
        vm.askAside(source, selection)
        assertTrue(vm.composer.text.startsWith("/btw About “Approved”"))
    }

    @Test
    fun refusedExplanationReturnsOnlyToTheOriginalChat() = runTest(dispatcher) {
        val (vm, _) = viewModel(answer = { method ->
            when (method) {
                "session.resume" -> """{"session_id":"rt","running":false}"""
                "prompt.submit" -> ReadyGateway.HOLD
                else -> null
            }
        })
        connection.start(gateway.gatewayUrl)
        vm.connectionState.first { it is ConnectionState.Connected }
        val first = ChatTarget(gateway, "s1", "First", profile = "work")
        vm.open(first)
        runCurrent()
        vm.explain(CommentSource("reply", LAST_REPLY), SelectionAnchor(listOf("Approved"), 0, 0, 0, 8))
        runCurrent()
        val call = sent.map { Json.parseToJsonElement(it).jsonObject }.single { it["method"]?.jsonPrimitive?.content == "prompt.submit" }
        vm.open(first.copy(storedSessionId = "s2"))
        runCurrent()
        socket!!.push("""{"jsonrpc":"2.0","id":${call["id"]},"error":{"code":4001,"message":"refused"}}""")
        runCurrent()
        assertTrue(vm.comments.value.isEmpty())
        vm.open(first)
        runCurrent()
        assertEquals("Approved", vm.comments.value.single().quote)
    }

    @Test
    fun aRefusedResendReturnsOnlyToTheOriginalChat() = runTest(dispatcher) {
        var firstSend = true
        val (vm, _) = viewModel(readState = { request ->
            if (request.url.encodedPath.endsWith("/messages")) respond("{}", HttpStatusCode.ServiceUnavailable, json)
            else null
        }, answer = { method ->
            when (method) {
                "session.resume" -> """{"session_id":"rt","running":false}"""
                "prompt.submit" -> if (firstSend) {
                    firstSend = false
                    error("Connection lost")
                } else ReadyGateway.HOLD
                else -> null
            }
        })
        connection.start(gateway.gatewayUrl)
        vm.connectionState.first { it is ConnectionState.Connected }
        val first = ChatTarget(gateway, "s1", "First", profile = "work")
        vm.open(first)
        runCurrent()
        vm.composer.setTextAndPlaceCursorAtEnd("first")
        vm.addComment(CommentSource("reply", LAST_REPLY), SelectionAnchor(listOf("Approved"), 0, 0, 0, 8))
        vm.send(null)
        val key = vm.state.first { state ->
            state.messages.any { it is ChatMessage.User && it.check == SendCheck.Unknown }
        }.messages.filterIsInstance<ChatMessage.User>().single().key
        vm.resend(key)
        runCurrent()
        val calls = sent.map { Json.parseToJsonElement(it).jsonObject }.filter { it["method"]?.jsonPrimitive?.content == "prompt.submit" }
        assertEquals(2, calls.size)
        vm.open(first.copy(storedSessionId = "s2"))
        runCurrent()
        vm.composer.setTextAndPlaceCursorAtEnd("second")
        socket!!.push("""{"jsonrpc":"2.0","id":${calls.last()["id"]},"error":{"code":4001,"message":"refused"}}""")
        runCurrent()
        assertEquals("second", vm.composer.text.toString())
        assertTrue(vm.comments.value.isEmpty())
        vm.open(first)
        runCurrent()
        assertEquals("first", vm.composer.text.toString())
        assertEquals("Approved", vm.comments.value.single().quote)
    }

    @Test
    fun aRefusalKeepsBothUnstoredDraftsAndTheirFiles() = runTest(dispatcher) {
        val (vm, _) = viewModel(answer = { if (it == "session.create") ReadyGateway.HOLD else null })
        connection.start(gateway.gatewayUrl)
        vm.connectionState.first { it is ConnectionState.Connected }
        val fresh = ChatTarget(gateway, null, null, nonce = 1)
        vm.open(fresh)
        runCurrent()
        vm.composer.setTextAndPlaceCursorAtEnd("first")
        vm.addAttachments(listOf(attachment("one")))
        vm.send(null) { error("A refusal must leave the keyboard alone") }
        runCurrent()
        val call = sent.map { Json.parseToJsonElement(it).jsonObject }.single { it["method"]?.jsonPrimitive?.content == "session.create" }
        vm.open(fresh.copy(nonce = 2))
        runCurrent()
        vm.composer.setTextAndPlaceCursorAtEnd("later")
        vm.addAttachments(listOf(attachment("two")))
        socket!!.push("""{"jsonrpc":"2.0","id":${call["id"]},"error":{"code":4001,"message":"refused"}}""")
        runCurrent()
        assertEquals("first\n\nlater", vm.composer.text.toString())
        assertEquals(listOf("one", "two"), vm.attachments.value.map { it.id })
    }

    @Test
    fun rejectedSendRestoresTextAndFilesOnlyToTheOriginatingChat() = runTest(dispatcher) {
        val saving = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val memory = InMemoryKeyValueStore()
        val delayed = object : KeyValueStore by memory {
            override suspend fun put(key: String, value: String) {
                if ("later" in value) {
                    saving.complete(Unit)
                    release.await()
                }
                memory.put(key, value)
            }
        }
        val (vm, _) = viewModel(DraftStore(delayed), answer = { method ->
            when (method) {
                "session.resume" -> """{"session_id":"rt","running":false}"""
                "file.attach" -> """{"attached":true,"ref_text":"@file:/tmp/one.txt"}"""
                "prompt.submit" -> ReadyGateway.HOLD
                else -> null
            }
        })
        connection.start(gateway.gatewayUrl)
        vm.connectionState.first { it is ConnectionState.Connected }
        val first = ChatTarget(gateway, "s1", "First", profile = "work")
        vm.open(first)
        runCurrent()
        vm.composer.setTextAndPlaceCursorAtEnd("first")
        vm.addAttachments(listOf(attachment("one")))
        vm.send(null)
        runCurrent()
        val call = sent.map { Json.parseToJsonElement(it).jsonObject }.last { it["method"]?.jsonPrimitive?.content == "prompt.submit" }
        vm.composer.setTextAndPlaceCursorAtEnd("later")
        vm.open(first.copy(storedSessionId = "s2"))
        runCurrent()
        vm.composer.setTextAndPlaceCursorAtEnd("second")
        vm.addAttachments(listOf(attachment("two")))
        assertTrue(saving.isCompleted)
        socket!!.push("""{"jsonrpc":"2.0","id":${call["id"]},"error":{"code":4001,"message":"refused"}}""")
        runCurrent()
        assertEquals("second", vm.composer.text.toString())
        assertEquals(listOf("two"), vm.attachments.value.map { it.id })
        release.complete(Unit)
        runCurrent()
        vm.open(first)
        runCurrent()
        assertEquals("first\n\nlater", vm.composer.text.toString())
        assertEquals(listOf("one"), vm.attachments.value.map { it.id })
    }

    @Test
    fun deliveredFilesKeepTheirLiteralPathAndProfileAfterSwitchingChats() = runTest(dispatcher) {
        val requests = mutableListOf<List<String?>>()
        val (vm, _) = viewModel(readState = { request ->
            val url = request.url
            if (url.encodedPath.startsWith("/api/fs/")) {
                requests.add(listOf(url.host, url.parameters["profile"], url.encodedPath, url.parameters["path"]))
            }
            null
        })
        val owner = ChatTarget(gateway, "same-id", "First", profile = "writer")
        vm.open(owner)
        runCurrent()
        val files = assertNotNull(vm.transcript.value.widgetFiles)
        vm.open(owner.copy(gateway = SavedGateway("https://other.example"), profile = "other"))
        runCurrent()

        val path = "E:/reports/a%20b.txt#L12"
        val file = assertNotNull(dev.hermeskotlin.core.media.GatewayFile.fromDelivery(path))
        assertTrue(files.load(file) is FileLoad.Ready)
        assertTrue(files.downloadSharedFile(file) is FileDownload.Ready)
        assertEquals<List<List<String?>>>(
            listOf("/api/fs/read-text", "/api/fs/download").map { listOf("hermes.example.ts.net", "writer", it, path) },
            requests,
        )
    }

    @Test
    fun filesReadsFreshBytesFromItsOwnerWithoutChangingTheCurrentChatsCache() = runTest(dispatcher) {
        val owner = ChatTarget(gateway, "same-id", "First", profile = "work")
        val path = "/tmp/photo.png"
        val hosts = mutableListOf<String>()
        val (vm, _) = viewModel(readState = { request ->
            if (request.url.encodedPath == "/api/files/download") {
                hosts.add(request.url.host)
                respond(byteArrayOf(hosts.size.toByte()), HttpStatusCode.OK)
            } else null
        })
        vm.open(owner)
        runCurrent()
        assertEquals(listOf<Byte>(1), vm.loadMedia(path)?.toList())
        assertEquals(listOf<Byte>(2), vm.fetchMediaBytes(path, owner)?.toList())
        assertEquals(listOf<Byte>(1), vm.cachedMedia(path)?.toList())
        vm.open(owner.copy(gateway = SavedGateway("https://other.example")))
        runCurrent()
        assertEquals(listOf<Byte>(3), vm.fetchMediaBytes(path, owner)?.toList())
        assertNull(vm.cachedMedia(path))
        assertEquals(List(3) { "hermes.example.ts.net" }, hosts)
    }

    @Test
    fun cachedGalleryPicturesStayWithTheirGatewayAndProfile() = runTest(dispatcher) {
        val (vm, _) = viewModel()
        val first = ChatTarget(gateway, "same-id", "Chat", profile = "work")
        val source = "data:image/png;base64,AQID"
        vm.open(first)
        val bytes = assertNotNull(vm.loadMedia(source))
        assertSame(bytes, vm.cachedMedia(source))
        vm.open(first.copy(profile = "home"))
        assertNull(vm.cachedMedia(source))
        vm.open(first.copy(gateway = SavedGateway("https://other.example")))
        assertNull(vm.cachedMedia(source))
        vm.open(first)
        assertSame(bytes, vm.cachedMedia(source))
    }

    @Test
    fun matchingChatIdsKeepSeparateDraftsAcrossGatewaysAndProfiles() = runTest(dispatcher) {
        val drafts = DraftStore(InMemoryKeyValueStore())
        val (vm, _) = viewModel(drafts)
        val first = ChatTarget(gateway, "same-id", "First", profile = "work")
        val other = first.copy(gateway = SavedGateway("https://other.example"))
        drafts.set(other.gateway.gatewayUrl, "same-id", "second draft", "work")
        vm.open(first)
        runCurrent()
        vm.composer.setTextAndPlaceCursorAtEnd("first draft")

        vm.open(other)
        runCurrent()
        assertEquals("second draft", vm.composer.text.toString())
        vm.open(other.copy(profile = "home"))
        runCurrent()
        assertEquals("", vm.composer.text.toString())
        vm.open(first)
        runCurrent()
        assertEquals("first draft", vm.composer.text.toString())
    }

    @Test
    fun aChatThatGoesByTheLaunchProfilesNameKeepsWhatWasTypedInItUnderNone() = runTest(dispatcher) {
        val drafts = DraftStore(InMemoryKeyValueStore())
        val (vm, host) = viewModel(drafts) { if (it == "session.resume") """{"session_id":"rt1","running":false}""" else null }
        connection.start(gateway.gatewayUrl)
        vm.connectionState.first { it is ConnectionState.Connected }
        val byName = ChatTarget(gateway, "same-id", "Chat", profile = "default", launchByName = true)
        vm.open(byName)
        runCurrent()
        vm.composer.setTextAndPlaceCursorAtEnd("half a thought")

        // The same chat, opened from the list of one profile.
        vm.open(ChatTarget(gateway, "same-id", "Chat"))
        runCurrent()
        assertEquals("half a thought", vm.composer.text.toString())
        // The other profile's chat of that id has none of it, also when the gateway runs as that profile now.
        vm.open(byName.copy(profile = "research", launchByName = false))
        runCurrent()
        assertEquals("", vm.composer.text.toString())
        assertEquals("half a thought", drafts.get(gateway.gatewayUrl, "same-id", null))

        // The gateway is asked by the name, and what was typed is back.
        vm.open(byName)
        runCurrent()
        assertEquals("default" to null, assertNotNull(host.session.value).let { it.profile to it.keptIn })
        assertEquals("half a thought", vm.composer.text.toString())
        // So it is on the next launch, when this is the chat to go on with.
        assertEquals(LastChat("same-id", "Chat", launch = "default"), byName.lastChat("same-id", "Chat"))
        assertNull(lastChats.get(gateway.gatewayUrl, "default"))
    }

    @Test
    fun closingAChatSavesTheLastKeystrokesBeforeDebounce() = runTest(dispatcher) {
        val drafts = DraftStore(InMemoryKeyValueStore())
        val (vm, _) = viewModel(drafts)
        vm.open(ChatTarget(gateway, "s1", "Chat", profile = "work"))
        runCurrent()
        vm.composer.setTextAndPlaceCursorAtEnd("one last thought")
        viewModels.clear()
        runCurrent()

        assertEquals("one last thought", drafts.get(gateway.gatewayUrl, "s1", "work"))
        assertNull(drafts.get(gateway.gatewayUrl, "s1"))
    }

    @Test
    fun closingDuringAQueuedEditSavesTheOriginalDraft() = runTest(dispatcher) {
        val drafts = DraftStore(InMemoryKeyValueStore())
        val vm = queuedChat(drafts = drafts)
        vm.composer.setTextAndPlaceCursorAtEnd("draft")
        vm.startQueuedEdit(vm.queuedKey())
        vm.composer.setTextAndPlaceCursorAtEnd("edited prompt")
        viewModels.clear()
        runCurrent()

        assertEquals("draft", drafts.get(gateway.gatewayUrl, "s1"))
    }

    // --- Editing a prompt queued behind the running turn ---

    /**
     * Chat `s1` open on the session authority with a turn running and "second" queued behind it as `adm-2`, which the
     * gateway offers to replace; `prompt.replace_queued` admits the edit as `adm-3`.
     */
    private suspend fun queuedChat(
        replace: String = """{"admission_id":"adm-3","status":"queued","sequence":3,"outcome":null,"authority_epoch":1}""",
        drafts: DraftStore = DraftStore(InMemoryKeyValueStore()),
    ): ChatViewModel {
        val (vm, _) = viewModel(drafts, authority = true, answer = { method ->
            when (method) {
                "session.resume" -> """{"session_id":"s1","running":true,"revision":1,"execution_generation":2}"""
                "prompt.submit" -> """{"status":"queued","admission_id":"adm-2","execution_generation":2}"""
                "prompt.replace_queued" -> replace
                else -> null
            }
        })
        connection.start(gateway.gatewayUrl)
        vm.connectionState.first { it is ConnectionState.Connected }
        vm.open(ChatTarget(gateway, "s1", "Chat"))
        vm.state.first { it.runtimeSessionId == "s1" && it.running }
        vm.composer.setTextAndPlaceCursorAtEnd("second")
        vm.send(RunningSend.Queue)
        vm.state.first { s -> s.messages.any { it is ChatMessage.User && it.queued } }
        socket!!.push(
            """{"jsonrpc":"2.0","method":"event","params":{"type":"session.info","session_id":"s1","payload":{"pending":[""" +
                """{"admission_id":"adm-2","status":"queued","text":"second","input_id":"x","controls":["steer","replace"]}]}}}""",
        )
        vm.state.first { "adm-2" in it.replaceableAdmissions }
        return vm
    }

    private fun ChatViewModel.queuedKey() = state.value.messages.filterIsInstance<ChatMessage.User>().last().key

    private fun sentMethods() = sent.mapNotNull { Json.parseToJsonElement(it).jsonObject["method"]?.jsonPrimitive?.content }

    @Test
    fun aQueuedPromptsEditChangesItWhereItWaits() = runTest(dispatcher) {
        val vm = queuedChat()
        vm.composer.setTextAndPlaceCursorAtEnd("half-typed")
        val key = vm.queuedKey()

        vm.startQueuedEdit(key)
        assertEquals(key, vm.editing.value)
        assertTrue(vm.editingQueued.value)
        assertEquals("second", vm.composer.text.toString())

        vm.composer.setTextAndPlaceCursorAtEnd("second, edited")
        vm.send(null)
        vm.state.first { s -> s.messages.any { it is ChatMessage.User && it.text == "second, edited" } }

        assertTrue("prompt.replace_queued" in sentMethods())
        // Nothing else went out for it: no new prompt, no steer.
        assertEquals(1, sentMethods().count { it == "prompt.submit" })
        val prompt = vm.state.value.messages.filterIsInstance<ChatMessage.User>().last()
        assertTrue(prompt.queued)
        assertEquals("adm-3", prompt.admissionId)
        assertNull(vm.editing.value)
        assertEquals("half-typed", vm.composer.text.toString())
    }

    @Test
    fun aSharePickedForTheOpenChatMidEditEndsTheEditFirst() = runTest(dispatcher) {
        val vm = queuedChat()
        vm.composer.setTextAndPlaceCursorAtEnd("half-typed")
        vm.startQueuedEdit(vm.queuedKey())
        runCurrent()

        // The share goes after what was typed, not into the prompt being edited.
        vm.open(ChatTarget(gateway, "s1", "Chat", draft = ComposeDraft(text = "shared")))

        assertNull(vm.editing.value)
        assertEquals("half-typed\nshared", vm.composer.text.toString())
        assertTrue("prompt.replace_queued" !in sentMethods())
    }

    @Test
    fun cancellingAQueuedPromptsEditLeavesItAsItWas() = runTest(dispatcher) {
        val vm = queuedChat()
        val key = vm.queuedKey()

        vm.startQueuedEdit(key)
        vm.composer.setTextAndPlaceCursorAtEnd("never mind")
        vm.cancelEdit()

        assertNull(vm.editing.value)
        assertTrue(!vm.editingQueued.value)
        assertEquals("", vm.composer.text.toString())
        assertTrue("prompt.replace_queued" !in sentMethods())
        assertEquals("second", (vm.state.value.messages.first { it.key == key } as ChatMessage.User).text)
    }

    @Test
    fun aQueuedPromptWhoseTurnStartsMidEditKeepsTheEditInTheComposer() = runTest(dispatcher) {
        val vm = queuedChat()
        val key = vm.queuedKey()
        vm.startQueuedEdit(key)
        vm.composer.setTextAndPlaceCursorAtEnd("second, edited")

        // The running turn ends and the gateway starts the queued one, as it was.
        socket!!.push("""{"jsonrpc":"2.0","method":"event","params":{"type":"message.complete","session_id":"s1","payload":{"status":"complete"}}}""")
        socket!!.push("""{"jsonrpc":"2.0","method":"event","params":{"type":"message.start","session_id":"s1","admission_id":"adm-2","payload":{}}}""")
        vm.state.first { s -> s.messages.none { it is ChatMessage.User && it.queued } }
        runCurrent()

        assertNull(vm.editing.value)
        assertEquals("second, edited", vm.composer.text.toString())
        assertEquals(ComposerNotice.QueuedEditOvertaken, vm.attachmentError.value)
        assertTrue("prompt.replace_queued" !in sentMethods())
        assertEquals("second", (vm.state.value.messages.first { it.key == key } as ChatMessage.User).text)
    }

    @Test
    fun aQueuedPromptTheGatewayDoesNotOfferIsNotEdited() = runTest(dispatcher) {
        val (vm, _) = viewModel(answer = { method ->
            when (method) {
                "session.resume" -> """{"session_id":"s1","running":true}"""
                "prompt.submit" -> """{"status":"queued"}"""
                else -> null
            }
        })
        connection.start(gateway.gatewayUrl)
        vm.connectionState.first { it is ConnectionState.Connected }
        vm.open(ChatTarget(gateway, "s1", "Chat"))
        vm.state.first { it.runtimeSessionId == "s1" && it.running }
        vm.composer.setTextAndPlaceCursorAtEnd("second")
        vm.send(RunningSend.Queue)
        vm.state.first { s -> s.messages.any { it is ChatMessage.User && it.queued } }

        vm.startQueuedEdit(vm.queuedKey())

        assertNull(vm.editing.value)
        assertEquals("", vm.composer.text.toString())
    }

    @Test
    fun aQueuedEditsLateRefusalAfterAChatSwitchLeavesTheNewChatAlone() = runTest(dispatcher) {
        val vm = queuedChat(replace = ReadyGateway.HOLD)
        val key = vm.queuedKey()
        vm.startQueuedEdit(key)
        vm.composer.setTextAndPlaceCursorAtEnd("second, edited")
        vm.send(null)
        val call = sent.map { Json.parseToJsonElement(it).jsonObject }.last { it["method"]?.jsonPrimitive?.content == "prompt.replace_queued" }

        vm.open(ChatTarget(gateway, "s2", "Other"))
        runCurrent()
        // Its turn took it first; the answer comes once another chat is open.
        socket!!.push("""{"jsonrpc":"2.0","id":${call["id"]},"error":{"code":4001,"message":"admission_started","data":{"reason":"admission_started"}}}""")
        runCurrent()

        assertNull(vm.editing.value)
        assertTrue("second, edited" !in vm.composer.text.toString())
        vm.open(ChatTarget(gateway, "s1", "Chat"))
        runCurrent()
        assertEquals("second, edited", vm.composer.text.toString())
    }

    @Test
    fun stoppingTheActiveTurnDoesNotReturnADurablePromptForResending() = runTest(dispatcher) {
        val vm = queuedChat()
        val key = vm.queuedKey()
        vm.composer.setTextAndPlaceCursorAtEnd("later")
        vm.interrupt()
        runCurrent()
        assertTrue("session.interrupt" in sentMethods())
        assertEquals("later", vm.composer.text.toString())
        assertTrue(vm.state.value.messages.any { it.key == key && it is ChatMessage.User && it.queued })

        socket!!.push("""{"jsonrpc":"2.0","method":"event","params":{"type":"message.complete","session_id":"s1","admission_id":"adm-1","payload":{"status":"interrupted"}}}""")
        socket!!.push("""{"jsonrpc":"2.0","method":"event","params":{"type":"message.start","session_id":"s1","admission_id":"adm-2","payload":{}}}""")
        runCurrent()
        assertTrue(vm.state.value.messages.single { it.key == key }.let { it is ChatMessage.User && !it.queued })
        assertEquals(1, sentMethods().count { it == "prompt.submit" })
    }

    @Test
    fun aStopWhileEditingAQueuedPromptDoesNotSayItsTurnStarted() = runTest(dispatcher) {
        val vm = queuedChat()
        val key = vm.queuedKey()
        vm.startQueuedEdit(key)
        vm.composer.setTextAndPlaceCursorAtEnd("second, edited")

        vm.interrupt()
        runCurrent()

        assertEquals(key, vm.editing.value)
        assertTrue(vm.attachmentError.value != ComposerNotice.QueuedEditOvertaken)
        assertEquals("second, edited", vm.composer.text.toString())
    }

    @Test
    fun reopeningAChatAfterOverwritingASamePathFileLoadsTheUpdatedBytes() = runTest(dispatcher) {
        val path = "/opt/data/cache/scratch/repro.png"
        var current = byteArrayOf(1, 2, 3, 4)
        var downloads = 0
        val (vm, _) = viewModel(readState = { request ->
            if (request.url.encodedPath == "/api/files/download" && request.url.parameters["path"] == path) {
                downloads++
                respond(current, HttpStatusCode.OK)
            } else null
        })
        vm.open(ChatTarget(gateway, "s1", "First"))
        runCurrent()

        assertEquals(listOf<Byte>(1, 2, 3, 4), vm.loadMedia(path)?.toList())
        assertEquals(1, downloads)
        // Normal repeated read in the same session hits cache without refetching.
        assertEquals(listOf<Byte>(1, 2, 3, 4), vm.cachedMedia(path)?.toList())
        assertEquals(listOf<Byte>(1, 2, 3, 4), vm.loadMedia(path)?.toList())
        assertEquals(1, downloads)

        // Overwrite the file in place with the same size, then switch away and reopen the chat.
        current = byteArrayOf(9, 8, 7, 6)
        vm.open(ChatTarget(gateway, "s2", "Other"))
        runCurrent()
        vm.open(ChatTarget(gateway, "s1", "First"))
        runCurrent()

        assertNull(vm.cachedMedia(path))
        assertEquals(listOf<Byte>(9, 8, 7, 6), vm.loadMedia(path)?.toList())
        assertEquals(2, downloads)
    }

    @Test
    fun overwritingASamePathImageAcrossMessagesAndRevisionsLoadsUpdatedBytesWhilePreservingFirst() = runTest(dispatcher) {
        val path = "/opt/data/cache/scratch/repro.png"
        val red = byteArrayOf(10, 20, 30, 40)
        val blue = byteArrayOf(50, 60, 70, 80)
        val green = byteArrayOf(90, 91, 92, 93)
        var current = red
        var downloads = 0
        val (vm, _) = viewModel(readState = { request ->
            if (request.url.encodedPath == "/api/files/download" && request.url.parameters["path"] == path) {
                downloads++
                respond(current, HttpStatusCode.OK)
            } else null
        })
        vm.open(ChatTarget(gateway, "s1", "Chat"))
        runCurrent()

        // First message loads the initial image and caches it for subsequent scrolls/recompositions.
        assertEquals(red.toList(), vm.loadMedia(path, scope = "live-1#1")?.toList())
        assertEquals(1, downloads)
        assertEquals(red.toList(), vm.cachedMedia(path, scope = "live-1#1")?.toList())
        assertEquals(red.toList(), vm.loadMedia(path, scope = "live-1#1")?.toList())
        assertEquals(1, downloads)

        // Agent overwrites the same path with different bytes of the same length and sends it in a new message.
        current = blue
        assertNull(vm.cachedMedia(path, scope = "live-2#1"))
        assertEquals(blue.toList(), vm.loadMedia(path, scope = "live-2#1")?.toList())
        assertEquals(2, downloads)
        // First message preserves its snapshot while the second message serves the updated bytes from cache.
        assertEquals(red.toList(), vm.cachedMedia(path, scope = "live-1#1")?.toList())
        assertEquals(blue.toList(), vm.cachedMedia(path, scope = "live-2#1")?.toList())
        assertEquals(blue.toList(), vm.loadMedia(path, scope = "live-2#1")?.toList())
        assertEquals(2, downloads)

        // Agent overwrites the file again within the same streaming turn after another tool completes.
        current = green
        assertNull(vm.cachedMedia(path, scope = "live-2#2"))
        assertEquals(green.toList(), vm.loadMedia(path, scope = "live-2#2")?.toList())
        assertEquals(3, downloads)
    }

    @Test
    fun overwritingASamePathNonImageFileAlwaysDownloadsLatestBytes() = runTest(dispatcher) {
        val path = "/opt/data/cache/scratch/report.txt"
        val first = "version-1".encodeToByteArray()
        val second = "version-2".encodeToByteArray()
        var current = first
        var downloads = 0
        val (vm, _) = viewModel(readState = { request ->
            if (request.url.encodedPath == "/api/files/download" && request.url.parameters["path"] == path) {
                downloads++
                respond(current, HttpStatusCode.OK)
            } else null
        })
        vm.open(ChatTarget(gateway, "s1", "Chat"))
        runCurrent()

        assertEquals(first.toList(), vm.downloadMedia(path)?.toList())
        assertEquals(1, downloads)
        assertNull(vm.cachedMedia(path))

        // Overwrite in place with same byte length; explicit Save/Share fetches the updated file.
        current = second
        assertEquals(second.toList(), vm.downloadMedia(path)?.toList())
        assertEquals(2, downloads)
        assertNull(vm.cachedMedia(path))
    }

    @Test
    fun switchingChatsDropsAnInFlightMediaResponseInsteadOfCachingItUnderTheNewChat() = runTest(dispatcher) {
        val path = "/opt/data/cache/scratch/repro.png"
        val firstResponse = CompletableDeferred<ByteArray>()
        var calls = 0
        val (vm, _) = viewModel(readState = { request ->
            if (request.url.encodedPath == "/api/files/download" && request.url.parameters["path"] == path) {
                calls++
                val body = if (calls == 1) firstResponse.await() else byteArrayOf(9, 9, 9, 9)
                respond(body, HttpStatusCode.OK)
            } else null
        })
        vm.open(ChatTarget(gateway, "s1", "First"))
        runCurrent()

        val stale = launch { vm.loadMedia(path, scope = "row-1") }
        runCurrent()
        assertEquals(1, calls)

        // Switch to another chat before the first download finishes.
        vm.open(ChatTarget(gateway, "s2", "Second"))
        runCurrent()
        firstResponse.complete(byteArrayOf(1, 1, 1, 1))
        stale.join()

        assertNull(vm.cachedMedia(path, scope = "row-1"))
        assertEquals(listOf<Byte>(9, 9, 9, 9), vm.loadMedia(path, scope = "row-1")?.toList())
        assertEquals(2, calls)
    }

    @Test
    fun concurrentLoadMediaMissesAtCapacityDoNotEvictAnUnrelatedEntry() = runTest(dispatcher) {
        val gate = CompletableDeferred<ByteArray>()
        val targetPath = "/opt/data/cache/scratch/concurrent.png"
        val (vm, _) = viewModel(readState = { request ->
            if (request.url.encodedPath == "/api/files/download") {
                val p = request.url.parameters["path"]
                val body = if (p == targetPath) gate.await() else p!!.encodeToByteArray()
                respond(body, HttpStatusCode.OK)
            } else null
        })
        vm.open(ChatTarget(gateway, "s1", "Chat"))
        runCurrent()

        val firstPath = "/opt/data/cache/scratch/img-0.png"
        // MAX_CACHED_MEDIA is 24: fill 23 entries so adding one distinct key fills the cache without eviction.
        repeat(23) { index ->
            vm.loadMedia("/opt/data/cache/scratch/img-$index.png", scope = "m-$index")
        }
        assertEquals(firstPath.encodeToByteArray().toList(), vm.cachedMedia(firstPath, scope = "m-0")?.toList())
        // Touch img-0 so img-1 is the oldest entry; total entries = MAX_CACHED_MEDIA - 1.
        val oldestPath = "/opt/data/cache/scratch/img-1.png"

        val first = launch { vm.loadMedia(targetPath, scope = "m-concurrent") }
        val second = launch { vm.loadMedia(targetPath, scope = "m-concurrent") }
        runCurrent()
        gate.complete(byteArrayOf(7, 7, 7))
        first.join()
        second.join()

        // Total distinct entries is MAX_CACHED_MEDIA, so the oldest entry must not have been evicted.
        assertEquals(oldestPath.encodeToByteArray().toList(), vm.cachedMedia(oldestPath, scope = "m-1")?.toList())
        assertEquals(listOf<Byte>(7, 7, 7), vm.cachedMedia(targetPath, scope = "m-concurrent")?.toList())
    }

    @Test
    fun newerRevisionPrunesSupersededSameMessageEntryAndNormalizesDataUrls() = runTest(dispatcher) {
        val path = "/opt/data/cache/scratch/repro.png"
        val dataUrl = "data:image/png;base64,AQID"
        var current = byteArrayOf(1, 2, 3)
        val (vm, _) = viewModel(readState = { request ->
            if (request.url.encodedPath == "/api/files/download" && request.url.parameters["path"] == path) {
                respond(current, HttpStatusCode.OK)
            } else null
        })
        vm.open(ChatTarget(gateway, "s1", "Chat"))
        runCurrent()

        assertEquals(listOf<Byte>(1, 2, 3), vm.loadMedia(path, scope = "live-1#1")?.toList())
        current = byteArrayOf(4, 5, 6)
        assertEquals(listOf<Byte>(4, 5, 6), vm.loadMedia(path, scope = "live-2#1")?.toList())
        current = byteArrayOf(7, 8, 9)
        assertEquals(listOf<Byte>(7, 8, 9), vm.loadMedia(path, scope = "live-2#2")?.toList())

        // Earlier message keeps its snapshot, while superseded live revision of live-2 is pruned.
        assertEquals(listOf<Byte>(1, 2, 3), vm.cachedMedia(path, scope = "live-1#1")?.toList())
        assertNull(vm.cachedMedia(path, scope = "live-2#1"))
        assertEquals(listOf<Byte>(7, 8, 9), vm.cachedMedia(path, scope = "live-2#2")?.toList())

        // Inline data: URLs are immutable and share a single scope-independent cache slot.
        val decoded = assertNotNull(vm.loadMedia(dataUrl, scope = "live-1#1"))
        assertSame(decoded, vm.cachedMedia(dataUrl, scope = "live-1#2"))
        assertSame(decoded, vm.cachedMedia(dataUrl, scope = "live-2#1"))
    }

    @Test
    fun outOfOrderOlderRevisionCompletionDoesNotEvictNewerCachedRevision() = runTest(dispatcher) {
        val path = "/opt/data/cache/scratch/repro.png"
        val olderGate = CompletableDeferred<ByteArray>()
        var calls = 0
        val (vm, _) = viewModel(readState = { request ->
            if (request.url.encodedPath == "/api/files/download" && request.url.parameters["path"] == path) {
                calls++
                val body = if (calls == 1) olderGate.await() else byteArrayOf(9, 9, 9)
                respond(body, HttpStatusCode.OK)
            } else null
        })
        vm.open(ChatTarget(gateway, "s1", "Chat"))
        runCurrent()

        val slowOlder = launch { vm.loadMedia(path, scope = "live-1#1") }
        runCurrent()
        assertEquals(listOf<Byte>(9, 9, 9), vm.loadMedia(path, scope = "live-1#2")?.toList())

        olderGate.complete(byteArrayOf(1, 1, 1))
        slowOlder.join()

        assertEquals(listOf<Byte>(9, 9, 9), vm.cachedMedia(path, scope = "live-1#2")?.toList())
        assertNull(vm.cachedMedia(path, scope = "live-1#1"))
    }

    @Test
    fun replyMediaScopeTrackerIgnoresUnrelatedToolAfterMultipleImagesStreamed() {
        val tracker = ReplyMediaScopeTracker("live-1")
        // First image streams after tool 1.
        assertEquals("live-1#1", tracker.scopeFor(streaming = true, hasGatewayImage = true, mentions = 1, completedTools = 1))
        // Second image streams before any new tool runs: scope stays pinned and liveMentions advances.
        assertEquals("live-1#1", tracker.scopeFor(streaming = true, hasGatewayImage = true, mentions = 2, completedTools = 1))
        // An unrelated tool completes afterwards without a new mention: must NOT bump scope.
        assertEquals("live-1#1", tracker.scopeFor(streaming = true, hasGatewayImage = true, mentions = 2, completedTools = 2))
        // Re-delivering media after tool 3 bumps scope immediately.
        assertEquals("live-1#3", tracker.scopeFor(streaming = true, hasGatewayImage = true, mentions = 3, completedTools = 3))
        // Turn completion settles deterministically on completedTools.
        assertEquals("live-1#3", tracker.scopeFor(streaming = false, hasGatewayImage = true, mentions = 3, completedTools = 3))
    }
}
