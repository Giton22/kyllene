package dev.hermeskotlin.ui.voice

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.runComposeUiTest
import androidx.lifecycle.ViewModelStore
import com.composeunstyled.theme.ColorScheme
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
import dev.hermeskotlin.core.voice.AudioApi
import dev.hermeskotlin.core.voice.NoDeviceDictation
import dev.hermeskotlin.core.voice.Recording
import dev.hermeskotlin.core.voice.SpeechPlayer
import dev.hermeskotlin.core.voice.SpokenAudio
import dev.hermeskotlin.core.voice.VoiceActivity
import dev.hermeskotlin.core.voice.VoiceKeepAlive
import dev.hermeskotlin.core.voice.VoiceRecorder
import dev.hermeskotlin.designsystem.HermesTheme
import dev.hermeskotlin.ui.chat.ChatTarget
import dev.hermeskotlin.ui.chat.ChatViewModel
import dev.hermeskotlin.ui.settings.GatewayInfo
import dev.hermeskotlin.ui.settings.SettingsView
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
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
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
 * The desktop keeps the stock voice chat whatever Phone Live says: it checks for a live call, and without one it's
 * the chained chat, listening with the voice pause and time limit (not Talk's one recording that only Send ends).
 * Talk and Phone Live are the phone's alone, and the desktop's Settings has no Phone Live switch.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class DesktopVoiceStaysStockTest {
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

    private class Socket : RpcTransport {
        private val inbound = Channel<String>(Channel.UNLIMITED).apply {
            trySend("""{"jsonrpc":"2.0","method":"event","params":{"type":"gateway.ready","payload":{}}}""")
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
                "prompt.submit" -> """{"status":"streaming"}""".also { submits.update { it + text } }
                else -> "{}"
            }
            inbound.trySend("""{"jsonrpc":"2.0","id":$id,"result":$result}""")
        }

        override suspend fun close(code: Short, reason: String) = Unit

        fun event(type: String, payload: String = "{}") {
            inbound.trySend("""{"jsonrpc":"2.0","method":"event","params":{"type":"$type","session_id":"rt9","payload":$payload}}""")
        }
    }

    /** Records until the chat ends it; keeps what each recording was asked to listen for. */
    private class Recorder : VoiceRecorder {
        val recordings = MutableStateFlow(0)
        val activities = mutableListOf<VoiceActivity>()

        override suspend fun record(activity: VoiceActivity, onLevel: (Float) -> Unit, onSpeech: () -> Unit): Recording {
            activities += activity
            recordings.update { it + 1 }
            onLevel(0f)
            CompletableDeferred<Unit>().await()
            error("unreachable")
        }

        override fun finish() = Unit
    }

    private object Player : SpeechPlayer {
        override suspend fun play(audio: SpokenAudio) = Unit
    }

    private suspend fun stockVoiceChat(phoneLive: Boolean) {
        val socket = Socket()
        val recorder = Recorder()
        val paths = mutableListOf<String>()
        val spoken = MutableStateFlow<List<String>>(emptyList())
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
                "/api/audio/voice-live/status" -> respond("""{"ok":true,"mode":"chained","available":false}""", HttpStatusCode.OK, json)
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
        val settings = SettingsStore(InMemoryKeyValueStore(), scope)
        settings.settings.filterNotNull().first()
        settings.update { it.copy(phoneLive = phoneLive) }
        val vm = ChatViewModel(
            connection, ChatHost(connection, sessions, scope), LastChatStore(InMemoryKeyValueStore()), DraftStore(InMemoryKeyValueStore()),
            ModelsApi(connection), MediaApi(client), SlashApi(connection), sessions, ProfilesApi(client),
            settings, PetApi(connection), JourneyApi(client), AudioApi(client),
            recorder, Player, scope, BotsApi(connection), { null },
            object : VoiceKeepAlive {
                override fun hold(onEnd: () -> Unit, onLost: () -> Unit) = true
                override fun release() = Unit
            },
            NoDeviceDictation,
            { _, _ -> null },
        )
        viewModels.put("chat-$phoneLive", vm)
        connection.start(saved.gatewayUrl)
        vm.connectionState.first { it is ConnectionState.Connected }
        vm.open(ChatTarget(saved, null, null, nonce = 1))

        vm.startVoiceChat()
        assertNotNull(withTimeoutOrNull(10_000) { recorder.recordings.first { it == 1 } }, "the desktop voice chat didn't listen")
        val chat = vm.voice.chat.value
        assertFalse(chat.manual, "the desktop voice chat became Talk")
        assertFalse(chat.live)
        assertNull(chat.error)
        assertTrue("/api/audio/voice-live/status" in paths, "the desktop voice chat didn't check for a live call")
        // The chained chat's listen: the voice pause and the time limit end it, unlike Talk's.
        val activity = recorder.activities.single()
        assertEquals(AppSettings().voicePause.millis, activity.silenceMs, "the desktop recording lost its pause")
        assertEquals(VoiceActivity().maxMs, activity.maxMs, "the desktop recording lost its limit")
        assertEquals(VoiceActivity().idleMs, activity.idleMs)
        assertTrue(socket.submits.value.isEmpty())
        vm.stopVoiceChat()
        vm.voice.chat.first { it.phase == VoicePhase.Off }
    }

    @Test
    fun theDesktopVoiceChatIsStockWithPhoneLiveOff() = runTest(dispatcher) { stockVoiceChat(phoneLive = false) }

    @Test
    fun theDesktopVoiceChatIsStockWithPhoneLiveOn() = runTest(dispatcher) { stockVoiceChat(phoneLive = true) }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun theDesktopSettingsHaveNoPhoneLiveSwitch() = runComposeUiTest {
        setContent {
            HermesTheme(ColorScheme.Light) {
                SettingsView(AppSettings(phoneLive = true), GatewayInfo(), "https://fixture.example", {}, {}, {}, {})
            }
        }
        onAllNodesWithText("Phone Live").assertCountEquals(0)
    }
}
