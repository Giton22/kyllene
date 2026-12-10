package dev.hermeskotlin.ui.voice

import androidx.lifecycle.ViewModelStore
import dev.hermeskotlin.core.auth.AuthApi
import dev.hermeskotlin.core.auth.PersistentCookiesStorage
import dev.hermeskotlin.core.bots.BotsApi
import dev.hermeskotlin.core.chat.ChatHost
import dev.hermeskotlin.core.chat.DraftStore
import dev.hermeskotlin.core.chat.LastChatStore
import dev.hermeskotlin.core.connection.ConnectionState
import dev.hermeskotlin.core.connection.GatewayConnection
import dev.hermeskotlin.core.gateway.SavedGateway
import dev.hermeskotlin.core.journey.JourneyApi
import dev.hermeskotlin.core.media.MediaApi
import dev.hermeskotlin.core.models.ModelsApi
import dev.hermeskotlin.core.network.createHttpClient
import dev.hermeskotlin.core.pet.PetApi
import dev.hermeskotlin.core.profiles.ProfilesApi
import dev.hermeskotlin.core.rpc.RpcTransport
import dev.hermeskotlin.core.sessions.SessionsApi
import dev.hermeskotlin.core.settings.AppSettings
import dev.hermeskotlin.core.settings.SettingsStore
import dev.hermeskotlin.core.slash.SlashApi
import dev.hermeskotlin.core.storage.InMemoryKeyValueStore
import dev.hermeskotlin.core.storage.KeyValueStore
import dev.hermeskotlin.core.voice.AudioApi
import dev.hermeskotlin.core.voice.LiveCall
import dev.hermeskotlin.core.voice.LiveCalls
import dev.hermeskotlin.core.voice.NoDeviceDictation
import dev.hermeskotlin.core.voice.Recording
import dev.hermeskotlin.core.voice.SpeechPlayer
import dev.hermeskotlin.core.voice.SpokenAudio
import dev.hermeskotlin.core.voice.VoiceActivity
import dev.hermeskotlin.core.voice.VoiceKeepAlive
import dev.hermeskotlin.core.voice.VoiceRecorder
import dev.hermeskotlin.ui.chat.ChatTarget
import dev.hermeskotlin.ui.chat.ChatViewModel
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockEngineConfig
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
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

/**
 * Settings › Voice › Phone Live, through [ChatViewModel] as the phone's voice button uses it. The switch starts off and
 * is kept across restarts. Off, the voice button is Talk: one request, sent on Send, its own final read once, then
 * Ready until the next press, with no live call checked for and nothing listening on its own. On, it's a live call,
 * or the reason it can't be one: never Talk, and never the chained chat in its place. Changing the switch starts
 * nothing; the next voice chat takes it. The Call Hermes shortcut is not the voice button: it keeps the stock voice chat
 * (a live call when the gateway has one, the chained chat otherwise) whichever way the switch is set.
 *
 * Android host only: the desktop keeps the stock voice chat (DesktopVoiceStaysStockTest).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PhoneLiveSwitchContractTest {
    private val dispatcher = UnconfinedTestDispatcher()
    private val scope = CoroutineScope(dispatcher)
    private val viewModels = ViewModelStore()
    private val saved = SavedGateway("https://hermes.example.ts.net")
    private val json = headersOf(HttpHeaders.ContentType, "application/json")

    @BeforeTest fun setUp() = Dispatchers.setMain(dispatcher)

    @AfterTest fun tearDown() {
        viewModels.clear()
        scope.cancel()
        Dispatchers.resetMain()
    }

    /**
     * The gateway socket. [authority]: the gateway is a session authority, so each prompt is admitted with its own id
     * ([admission]) and every final names the admission it ends.
     */
    private class Socket(private val authority: Boolean = false, private val admission: String = "mine") : RpcTransport {
        private val inbound = Channel<String>(Channel.UNLIMITED).apply {
            trySend("""{"jsonrpc":"2.0","method":"event","params":{"type":"gateway.ready","payload":{"session_authority":$authority}}}""")
        }
        val submits = MutableStateFlow<List<String>>(emptyList())
        override val incoming: Flow<String> = inbound.receiveAsFlow()

        override suspend fun send(text: String) {
            val message = Json.parseToJsonElement(text).jsonObject
            val method = message["method"]?.jsonPrimitive?.contentOrNull
            val id = message["id"] ?: return
            val result = when (method) {
                "session.create", "session.resume" ->
                    """{"session_id":"rt9","stored_session_id":"stored-9","message_count":0,"messages":[],"info":{}}"""
                "prompt.submit" -> (
                    if (authority) """{"admission_id":"$admission","status":"queued","sequence":2,"authority_epoch":1}"""
                    else """{"status":"streaming"}"""
                ).also { submits.update { it + text } }
                else -> "{}"
            }
            inbound.trySend("""{"jsonrpc":"2.0","id":$id,"result":$result}""")
        }

        override suspend fun close(code: Short, reason: String) = Unit

        fun event(type: String, payload: String = "{}") {
            inbound.trySend("""{"jsonrpc":"2.0","method":"event","params":{"type":"$type","session_id":"rt9","payload":$payload}}""")
        }

        fun complete(text: String) = event("message.complete", """{"text":${JsonPrimitive(text)},"status":"complete"}""")

        /** The end of one admitted request, on a session-authority gateway. */
        fun terminal(admission: String, text: String) = event(
            "message.complete",
            """{"admission_id":"$admission","text":${JsonPrimitive(text)},"content":${JsonPrimitive(text)},"status":"complete","outcome":"completed"}""",
        )

        fun reply(text: String) {
            event("message.start")
            event("message.delta", """{"text":${JsonPrimitive(text)}}""")
            complete(text)
        }
    }

    /** Records until Send finishes it, whatever its [VoiceActivity] says; hears you from the start. */
    private class Recorder : VoiceRecorder {
        val recordings = MutableStateFlow(0)
        val activities = mutableListOf<VoiceActivity>()
        private var finished: CompletableDeferred<Unit>? = null

        override suspend fun record(activity: VoiceActivity, onLevel: (Float) -> Unit, onSpeech: () -> Unit): Recording {
            activities += activity
            val done = CompletableDeferred<Unit>()
            finished = done
            recordings.update { it + 1 }
            onSpeech()
            onLevel(0f)
            done.await()
            return Recording(byteArrayOf(1, 2, 3), "audio/wav", heardSpeech = true)
        }

        override fun finish() {
            finished?.complete(Unit)
        }
    }

    private object Player : SpeechPlayer {
        override suspend fun play(audio: SpokenAudio) = Unit
    }

    /** A live call that connects and stays up until it's hung up. */
    private class FakeCall : LiveCall {
        val connected = MutableStateFlow(false)
        val closed = MutableStateFlow(false)
        override val events: ReceiveChannel<String> = Channel()
        override suspend fun connect(answer: suspend (offerSdp: String) -> String) {
            answer("v=0")
            connected.value = true
            awaitCancellation()
        }
        override fun send(event: String) = false
        override fun speaking() = false
        override fun micLevel() = 0f
        override fun setMuted(muted: Boolean) = Unit
        override fun close() {
            closed.value = true
        }
    }

    private class Phone(
        val vm: ChatViewModel,
        val settings: SettingsStore,
        val socket: Socket,
        val recorder: Recorder,
        val paths: List<String>,
        val spoken: MutableStateFlow<List<String>>,
        val calls: List<FakeCall>,
    ) {
        fun asked(path: String) = path in paths
    }

    /** [liveAvailable]: whether the gateway's profile is on GPT-Live. [store]: where the settings are kept. */
    private suspend fun phone(
        liveAvailable: Boolean = false,
        store: KeyValueStore = InMemoryKeyValueStore(),
        socket: Socket = Socket(),
        configure: (AppSettings) -> AppSettings = { it },
    ): Phone {
        val recorder = Recorder()
        val paths = mutableListOf<String>()
        val spoken = MutableStateFlow<List<String>>(emptyList())
        val calls = mutableListOf<FakeCall>()
        val cookies = PersistentCookiesStorage(InMemoryKeyValueStore())
        val engine = MockEngineConfig()
        engine.dispatcher = dispatcher
        engine.addHandler { request ->
            val path = request.url.encodedPath
            paths += path
            when (path) {
                "/api/auth/ws-ticket" -> respond("""{"ticket":"T","ttl_seconds":30}""", HttpStatusCode.OK, json)
                "/api/config" -> respond("""{"voice":{"barge_in":false}}""", HttpStatusCode.OK, json)
                "/api/audio/transcribe" -> respond("""{"ok":true,"transcript":"Turn the lights down"}""", HttpStatusCode.OK, json)
                "/api/audio/voice-live/status" -> respond(
                    if (liveAvailable) """{"ok":true,"mode":"gpt-live","available":true}""" else """{"ok":true,"mode":"chained","available":false}""",
                    HttpStatusCode.OK, json,
                )
                "/api/audio/voice-live/session" -> respond("""{"ok":true,"session":{"id":"live-1"},"transport":{"type":"webrtc","sdp":"v=0 answer\r\n"}}""", HttpStatusCode.OK, json)
                "/api/audio/speak" -> {
                    val body = Json.parseToJsonElement(request.body.toByteArray().decodeToString()).jsonObject
                    spoken.update { it + body.getValue("text").jsonPrimitive.content }
                    respond("""{"data_url":"data:audio/mpeg;base64,AAAA","mime_type":"audio/mpeg"}""", HttpStatusCode.OK, json)
                }
                else -> respond("{}", HttpStatusCode.OK, json)
            }
        }
        val client = createHttpClient(MockEngine(engine), cookies)
        val connection = GatewayConnection(AuthApi(client, cookies), { _, _ -> socket }, scope)
        val sessions = SessionsApi(client)
        val settings = SettingsStore(store, scope)
        settings.settings.filterNotNull().first()
        settings.update(configure)
        val vm = ChatViewModel(
            connection, ChatHost(connection, sessions, scope), LastChatStore(InMemoryKeyValueStore()), DraftStore(InMemoryKeyValueStore()),
            ModelsApi(connection), MediaApi(client), SlashApi(connection), sessions, ProfilesApi(client),
            settings, PetApi(connection), JourneyApi(client), AudioApi(client),
            recorder, Player, scope, BotsApi(connection), LiveCalls { FakeCall().also { calls += it } },
            object : VoiceKeepAlive {
                override fun hold(onEnd: () -> Unit, onLost: () -> Unit) = true
                override fun release() = Unit
            },
            NoDeviceDictation,
            { _, _ -> null },
        )
        viewModels.put("chat", vm)
        connection.start(saved.gatewayUrl)
        vm.connectionState.first { it is ConnectionState.Connected }
        vm.open(ChatTarget(saved, null, null, nonce = 1))
        return Phone(vm, settings, socket, recorder, paths, spoken, calls)
    }

    @Test
    fun phoneLiveStartsOffAndTheSwitchIsKeptAcrossRestarts() = runTest(dispatcher) {
        val store = InMemoryKeyValueStore()
        val first = SettingsStore(store, scope)
        assertFalse(first.settings.filterNotNull().first().phoneLive, "Phone Live starts on")
        first.update { it.copy(phoneLive = true) }
        testScheduler.runCurrent()
        // The app starts again on the same storage: the switch is as it was left.
        assertTrue(SettingsStore(store, scope).settings.filterNotNull().first().phoneLive, "Phone Live on wasn't kept")
        first.update { it.copy(phoneLive = false) }
        testScheduler.runCurrent()
        assertFalse(SettingsStore(store, scope).settings.filterNotNull().first().phoneLive, "Phone Live off wasn't kept")
        // Settings written before the switch existed read as off.
        val old = InMemoryKeyValueStore()
        old.put("settings.v1", """{"dictation":true}""")
        assertFalse(SettingsStore(old, scope).settings.filterNotNull().first().phoneLive)
    }

    @Test
    fun phoneLiveOffTheVoiceButtonIsTalkAndTheMicButtonRecordsTheNextRequest() = runTest(dispatcher) {
        val phone = phone()
        phone.vm.startVoiceChat()
        assertNotNull(withTimeoutOrNull(5_000) { phone.recorder.recordings.first { it == 1 } }, "the voice button didn't record")
        assertTrue(phone.vm.voice.chat.value.manual, "Phone Live off isn't Talk")
        assertFalse(phone.vm.voice.chat.value.live)
        phone.vm.voice.chat.first { canSendNow(it) }
        phone.vm.sendVoiceNow()
        assertNotNull(withTimeoutOrNull(5_000) { phone.socket.submits.first { it.size == 1 } })
        phone.socket.reply("Dimming.")
        phone.vm.voice.chat.first { it.phase == VoicePhase.Ready }
        advanceTimeBy(10 * 60_000L)
        testScheduler.runCurrent()
        assertEquals(1, phone.recorder.recordings.value, "listened again on its own after the reply")
        assertEquals(listOf("Dimming."), phone.spoken.value)

        // The panel's Mic: the next request, and only its own final.
        phone.vm.talkVoice()
        assertNotNull(withTimeoutOrNull(5_000) { phone.recorder.recordings.first { it == 2 } }, "the Mic didn't record")
        phone.vm.voice.chat.first { canSendNow(it) }
        phone.vm.sendVoiceNow()
        assertNotNull(withTimeoutOrNull(5_000) { phone.socket.submits.first { it.size == 2 } })
        phone.socket.reply("Done.")
        phone.vm.voice.chat.first { it.phase == VoicePhase.Ready }
        testScheduler.runCurrent()
        assertEquals(listOf("Dimming.", "Done."), phone.spoken.value)
        assertEquals(2, phone.recorder.recordings.value)
        assertFalse(phone.asked("/api/audio/voice-live/status"), "Phone Live off asked about a live call")
        assertTrue(phone.calls.isEmpty())

        // End at Ready closes the chat.
        phone.vm.endVoiceChat()
        phone.vm.voice.chat.first { it.phase == VoicePhase.Off }
    }

    @Test
    fun phoneLiveOnTheVoiceButtonIsALiveCallNeverTalk() = runTest(dispatcher) {
        val phone = phone(liveAvailable = true) { it.copy(phoneLive = true) }
        phone.vm.startVoiceChat()
        assertNotNull(withTimeoutOrNull(5_000) { phone.vm.voice.chat.first { it.live } }, "Phone Live on didn't start a live call")
        assertNotNull(withTimeoutOrNull(5_000) { phone.calls.single().connected.first { it } })
        assertFalse(phone.vm.voice.chat.value.manual)
        advanceTimeBy(10 * 60_000L)
        testScheduler.runCurrent()
        assertEquals(0, phone.recorder.recordings.value, "a live call recorded a request")
        assertTrue(phone.socket.submits.value.isEmpty())
        assertFalse(phone.asked("/api/audio/transcribe"))
        assertTrue(phone.vm.voice.chat.value.live)
        phone.vm.stopVoiceChat()
        phone.vm.voice.chat.first { it.phase == VoicePhase.Off }
        assertTrue(phone.calls.single().closed.value)
    }

    @Test
    fun phoneLiveOnWithoutLiveVoiceSaysWhyAndNeverFallsBackToTheChainedChat() = runTest(dispatcher) {
        val phone = phone(liveAvailable = false) { it.copy(phoneLive = true) }
        phone.vm.startVoiceChat()
        val ended = withTimeoutOrNull(5_000) { phone.vm.voice.chat.first { it.phase == VoicePhase.Off && it.error != null } }
        assertNotNull(ended, "Phone Live on without live voice didn't say why")
        assertTrue("Phone Live" in ended.error.orEmpty(), "the reason doesn't point at Phone Live: ${ended.error}")
        assertTrue(phone.asked("/api/audio/voice-live/status"))
        advanceTimeBy(10 * 60_000L)
        testScheduler.runCurrent()
        assertEquals(0, phone.recorder.recordings.value, "fell back to listening")
        assertTrue(phone.socket.submits.value.isEmpty())
        assertTrue(phone.calls.isEmpty())
        assertFalse(phone.vm.voice.chat.value.manual)
    }

    @Test
    fun changingTheSwitchStartsNothingAndTheNextVoiceChatTakesIt() = runTest(dispatcher) {
        val phone = phone(liveAvailable = true)
        phone.vm.startVoiceChat()
        assertNotNull(withTimeoutOrNull(5_000) { phone.recorder.recordings.first { it == 1 } })
        // Turned on mid-Talk: the chat under way stays Talk.
        phone.settings.update { it.copy(phoneLive = true) }
        advanceTimeBy(60_000L)
        testScheduler.runCurrent()
        assertTrue(phone.vm.voice.chat.value.manual)
        assertTrue(phone.calls.isEmpty())
        assertFalse(phone.asked("/api/audio/voice-live/status"))
        phone.vm.stopVoiceChat()
        phone.vm.voice.chat.first { it.phase == VoicePhase.Off }

        phone.vm.startVoiceChat()
        assertNotNull(withTimeoutOrNull(5_000) { phone.vm.voice.chat.first { it.live } }, "the next voice chat wasn't live")
        // Turned off mid-call: the call goes on.
        phone.settings.update { it.copy(phoneLive = false) }
        advanceTimeBy(60_000L)
        testScheduler.runCurrent()
        assertTrue(phone.vm.voice.chat.value.live)
        assertEquals(1, phone.recorder.recordings.value)
        phone.vm.stopVoiceChat()
        phone.vm.voice.chat.first { it.phase == VoicePhase.Off }

        phone.vm.startVoiceChat()
        assertNotNull(withTimeoutOrNull(5_000) { phone.recorder.recordings.first { it == 2 } }, "off again, the voice chat isn't Talk")
        assertTrue(phone.vm.voice.chat.value.manual)
        assertEquals(1, phone.calls.size)
        phone.vm.stopVoiceChat()
    }

    @Test
    fun theCallHermesShortcutKeepsTheStockVoiceChatWhicheverTheSwitch() = runTest(dispatcher) {
        for (phoneLive in listOf(false, true)) {
            // No live voice on the gateway: the stock chat checks for a live call, then listens on its own.
            val chained = phone(liveAvailable = false) { it.copy(phoneLive = phoneLive) }
            chained.vm.startVoiceChat(ringback = true)
            assertNotNull(
                withTimeoutOrNull(5_000) { chained.recorder.recordings.first { it == 1 } },
                "Call Hermes with Phone Live $phoneLive didn't listen: ${chained.vm.voice.chat.value}",
            )
            assertFalse(chained.vm.voice.chat.value.manual, "Call Hermes with Phone Live $phoneLive became Talk")
            assertNull(chained.vm.voice.chat.value.error)
            assertTrue(chained.asked("/api/audio/voice-live/status"), "Call Hermes with Phone Live $phoneLive didn't check for a live call")
            assertTrue(chained.calls.isEmpty())
            chained.vm.stopVoiceChat()
            chained.vm.voice.chat.first { it.phase == VoicePhase.Off }
            viewModels.clear()

            // Live voice on the gateway: the stock live call.
            val live = phone(liveAvailable = true) { it.copy(phoneLive = phoneLive) }
            live.vm.startVoiceChat(ringback = true)
            assertNotNull(
                withTimeoutOrNull(5_000) { live.vm.voice.chat.first { it.live } },
                "Call Hermes with Phone Live $phoneLive isn't a live call: ${live.vm.voice.chat.value}",
            )
            assertFalse(live.vm.voice.chat.value.manual)
            assertEquals(0, live.recorder.recordings.value)
            live.vm.stopVoiceChat()
            live.vm.voice.chat.first { it.phase == VoicePhase.Off }
            viewModels.clear()
        }
    }

    @Test
    fun talkReadsOnlyItsOwnFinalPastAnUnrelatedCompletion() = runTest(dispatcher) {
        // A session-authority gateway: the Talk prompt is admitted as "mine" and queued behind another request.
        val phone = phone(socket = Socket(authority = true, admission = "mine"))
        phone.vm.startVoiceChat()
        assertNotNull(withTimeoutOrNull(5_000) { phone.recorder.recordings.first { it == 1 } })
        phone.vm.voice.chat.first { canSendNow(it) }
        phone.vm.sendVoiceNow()
        assertNotNull(withTimeoutOrNull(5_000) { phone.socket.submits.first { it.size == 1 } })
        phone.socket.event("message.start")
        phone.vm.voice.chat.first { it.phase == VoicePhase.Thinking }

        // Another request ends first, and the chat goes idle: not Talk's, so not read, and Talk keeps waiting.
        phone.socket.event("message.delta", """{"text":"Someone else's reply"}""")
        phone.socket.terminal("other", "Someone else's reply.")
        advanceTimeBy(60_000L)
        testScheduler.runCurrent()
        assertTrue(phone.spoken.value.isEmpty(), "an unrelated completion was read: ${phone.spoken.value}")
        assertEquals(VoicePhase.Thinking, phone.vm.voice.chat.value.phase, "an unrelated completion settled Talk")

        // Talk's own request runs and ends, told twice: read once.
        phone.socket.event("message.start")
        phone.socket.terminal("mine", "Own final.")
        phone.socket.terminal("mine", "Own final.")
        assertNotNull(withTimeoutOrNull(5_000) { phone.vm.voice.chat.first { it.phase == VoicePhase.Ready } })
        advanceTimeBy(60_000L)
        testScheduler.runCurrent()
        assertEquals(listOf("Own final."), phone.spoken.value)
        assertEquals(1, phone.recorder.recordings.value)
        phone.vm.stopVoiceChat()
    }
}
