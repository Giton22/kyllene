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
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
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
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The phone's voice button, as the person uses it: a chat open in [ChatViewModel], the voice chat started with
 * [ChatViewModel.startVoiceChat] under the default settings, sent with [ChatViewModel.sendVoiceNow]. With Phone Live
 * off (the default) the phone's voice chat is Talk: one recording that only Send ends, sent once, only that request's
 * own final read aloud, once, and then nothing listens on its own. No live call is checked for.
 *
 * Android host only: the desktop keeps the stock voice chat, which listens again after every reply.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PhoneTalkContractTest {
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

    /** The gateway socket: creates the chat, takes prompts, and keeps every prompt it was sent. */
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

        fun complete(text: String) = event("message.complete", """{"text":${JsonPrimitive(text)},"status":"complete"}""")

        /** Hermes answers the prompt in full. */
        fun reply(text: String) {
            event("message.start")
            event("message.delta", """{"text":${JsonPrimitive(text)}}""")
            complete(text)
        }
    }

    /** Records until it's told to finish (Send), whatever its [VoiceActivity] says; hears you from the start. */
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

    private class Talk(val vm: ChatViewModel, val socket: Socket, val recorder: Recorder, val paths: List<String>, val spoken: MutableStateFlow<List<String>>)

    private suspend fun talk(): Talk {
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
                "/api/audio/voice-live/status" -> respond("""{"mode":"chained","available":false}""", HttpStatusCode.OK, json)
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
        val vm = ChatViewModel(
            connection, ChatHost(connection, sessions, scope), LastChatStore(InMemoryKeyValueStore()), DraftStore(InMemoryKeyValueStore()),
            ModelsApi(connection), MediaApi(client), SlashApi(connection), sessions, ProfilesApi(client),
            // The default settings: Phone Live off.
            SettingsStore(InMemoryKeyValueStore(), scope), PetApi(connection), JourneyApi(client), AudioApi(client),
            recorder, Player, scope, BotsApi(connection), { null },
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
        return Talk(vm, socket, recorder, paths, spoken)
    }

    @Test
    fun thePhonesVoiceButtonRecordsOneRequestReadsItsOwnFinalOnceAndNeverListensOnItsOwn() = runTest(dispatcher) {
        val talk = talk()
        talk.vm.startVoiceChat()
        assertNotNull(withTimeoutOrNull(5_000) { talk.recorder.recordings.first { it == 1 } }, "the voice button didn't record")
        // Ten minutes on, the one recording is still under way: no pause or limit sent it.
        advanceTimeBy(10 * 60_000L)
        testScheduler.runCurrent()
        assertEquals(1, talk.recorder.recordings.value)
        assertTrue(talk.socket.submits.value.isEmpty(), "sent before Send")
        assertEquals(VoicePhase.Listening, talk.vm.voice.chat.value.phase)

        // Send: sent once, and the reply to it read once, a replay of the same end included.
        talk.vm.voice.chat.first { canSendNow(it) }
        talk.vm.sendVoiceNow()
        assertNotNull(withTimeoutOrNull(5_000) { talk.socket.submits.first { it.size == 1 } }, "Send didn't send the request")
        assertTrue("Turn the lights down" in talk.socket.submits.value.single())
        talk.socket.reply("Dimming.")
        talk.socket.complete("Dimming.")
        assertNotNull(withTimeoutOrNull(5_000) { talk.spoken.first { "Dimming." in it } }, "the reply wasn't read")

        // Afterwards nothing records on its own, however long it waits; the chat stays open for the next press.
        advanceTimeBy(10 * 60_000L)
        testScheduler.runCurrent()
        assertEquals(1, talk.recorder.recordings.value, "listened again on its own after the reply")
        assertEquals(listOf("Dimming."), talk.spoken.value, "read other than its own final, once")
        assertEquals(1, talk.socket.submits.value.size)
        val phase = talk.vm.voice.chat.value.phase
        assertNotEquals(VoicePhase.Listening, phase)
        assertNotEquals(VoicePhase.Off, phase)
        assertEquals("Ready", phase.name)
        talk.vm.stopVoiceChat()
    }

    @Test
    fun thePhonesTalkRecordingHasNoPauseSilenceOrLimitAndChecksForNoLiveCall() = runTest(dispatcher) {
        val talk = talk()
        talk.vm.startVoiceChat()
        assertNotNull(withTimeoutOrNull(5_000) { talk.recorder.recordings.first { it == 1 } }, "the voice button didn't record")
        assertFalse("/api/audio/voice-live/status" in talk.paths, "Phone Live off asked about a live call")
        val activity = talk.recorder.activities.single()
        assertEquals(Long.MAX_VALUE, activity.silenceMs, "a pause ends the recording")
        assertEquals(0L, activity.idleMs, "silence ends the recording")
        assertEquals(Long.MAX_VALUE, activity.maxMs, "a time limit ends the recording")
        talk.vm.stopVoiceChat()
    }
}
