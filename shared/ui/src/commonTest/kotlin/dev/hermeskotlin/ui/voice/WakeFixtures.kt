package dev.hermeskotlin.ui.voice

import dev.hermeskotlin.core.auth.AuthApi
import dev.hermeskotlin.core.auth.PersistentCookiesStorage
import dev.hermeskotlin.core.chat.ChatSession
import dev.hermeskotlin.core.connection.ConnectionState
import dev.hermeskotlin.core.connection.GatewayConnection
import dev.hermeskotlin.core.gateway.GatewayUrl
import dev.hermeskotlin.core.network.createHttpClient
import dev.hermeskotlin.core.rpc.RpcTransport
import dev.hermeskotlin.core.sessions.SessionsApi
import dev.hermeskotlin.core.storage.InMemoryKeyValueStore
import dev.hermeskotlin.core.voice.AudioApi
import dev.hermeskotlin.core.voice.BargeIn
import dev.hermeskotlin.core.voice.Recording
import dev.hermeskotlin.core.voice.SpeechPlayer
import dev.hermeskotlin.core.voice.SpokenAudio
import dev.hermeskotlin.core.voice.VoiceActivity
import dev.hermeskotlin.core.voice.VoiceKeepAlive
import dev.hermeskotlin.core.voice.VoiceRecorder
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockEngineConfig
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.test.TestScope
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.coroutines.ContinuationInterceptor

/** Test fixtures for the wake phrase on the real [VoiceController]: a connected chat, a legacy gateway socket, a recorder and a player. */
internal object WakeFixtures {
    val gateway = GatewayUrl.parse("https://hermes.example.ts.net")
    private val json = headersOf(HttpHeaders.ContentType, "application/json")

    /**
     * The gateway's socket: creates the chat, takes prompts, and records every method asked of it. On the session
     * [authority] each prompt is admitted as `adm-<n>` (the n-th prompt), which its turn's events name.
     */
    class Socket(private val authority: Boolean = false) : RpcTransport {
        private val inbound = Channel<String>(Channel.UNLIMITED).apply {
            val ready = if (authority) """{"session_authority":true}""" else "{}"
            trySend("""{"jsonrpc":"2.0","method":"event","params":{"type":"gateway.ready","payload":$ready}}""")
        }
        val submits = MutableStateFlow<List<String>>(emptyList())
        val methods = mutableListOf<String>()
        /** Turns the next prompt down, as a gateway that can't take it does. */
        var refusePrompts = false
        /** Turns opening the chat down as the gateway does for one deleted elsewhere. */
        var refuseResume = false
        /** Takes opening the chat without answering, as a gateway slow to: the chat stays attaching. */
        var holdResume = false
        /** Takes prompts without answering them, as a gateway slow to does; [answerHeld] answers them. */
        var holdPrompts = false
        private val held = mutableListOf<String>()
        override val incoming: Flow<String> = inbound.receiveAsFlow()
        override suspend fun send(text: String) {
            val message = Json.parseToJsonElement(text).jsonObject
            val method = message["method"]?.jsonPrimitive?.contentOrNull
            method?.let(methods::add)
            val id = message["id"] ?: return
            if (method == "prompt.submit" && holdPrompts) {
                submits.update { it + text }
                held += id.toString()
                return
            }
            if (method == "session.resume" && holdResume) return
            if (method == "session.resume" && refuseResume) {
                inbound.trySend("""{"jsonrpc":"2.0","id":$id,"error":{"code":4007,"message":"session not found"}}""")
                return
            }
            if (method == "prompt.submit" && refusePrompts) {
                inbound.trySend("""{"jsonrpc":"2.0","id":$id,"error":{"code":-32000,"message":"The gateway can't take it now."}}""")
                return
            }
            val result = when (method) {
                "session.create" -> """{"session_id":"rt9","stored_session_id":"stored-9","message_count":0,"messages":[],"info":{}}"""
                "session.resume" -> """{"session_id":"rt9","running":false}"""
                "prompt.submit" -> {
                    submits.update { it + text }
                    if (authority) """{"status":"queued","admission_id":"adm-${submits.value.size}"}""" else """{"status":"streaming"}"""
                }
                else -> "{}"
            }
            inbound.trySend("""{"jsonrpc":"2.0","id":$id,"result":$result}""")
        }

        fun answerHeld() {
            held.forEach { inbound.trySend("""{"jsonrpc":"2.0","id":$it,"result":{"status":"streaming"}}""") }
            held.clear()
        }

        /** A frame from the gateway as it is, for what isn't an event (a request it makes of the client). */
        fun push(frame: String) {
            inbound.trySend(frame)
        }

        override suspend fun close(code: Short, reason: String) = Unit

        /** An event of the chat's; [admission] names the turn it belongs to, as the session authority does. */
        fun event(type: String, payload: String = "{}", admission: String? = null) {
            val turn = admission?.let { ",\"admission_id\":${JsonPrimitive(it)}" }.orEmpty()
            inbound.trySend("""{"jsonrpc":"2.0","method":"event","params":{"type":"$type","session_id":"rt9"$turn,"payload":$payload}}""")
        }

        fun complete(text: String?, status: String? = "complete", admission: String? = null) {
            val fields = listOfNotNull(text?.let { "\"text\":${JsonPrimitive(it)}" }, status?.let { "\"status\":${JsonPrimitive(it)}" })
            event("message.complete", fields.joinToString(",", "{", "}"), admission)
        }

        /** Hermes answers the prompt in full; on the session authority, the turn of [admission]. */
        fun reply(text: String, admission: String? = null) {
            event("message.start", admission = admission)
            event("message.delta", """{"text":"$text"}""", admission)
            complete(text, admission = admission)
        }
    }

    /**
     * Records until it's told to finish, as the quiet spell the [VoiceActivity] asks for would end it; [activities]
     * says what each recording was asked for. [hears] says whether recording n hears you.
     */
    class Recorder(
        private val hears: (Int) -> Boolean = { true },
        /** Whether a finished recording has speech in it; false is one that ended with nothing said. */
        private val keeps: Boolean = true,
    ) : VoiceRecorder {
        val finishes = MutableStateFlow(0)
        val activities = mutableListOf<VoiceActivity>()
        val recordings = MutableStateFlow(0)
        val dropped = MutableStateFlow(0)
        /** How often the microphone was opened over the voice, for talk-over. */
        val listensOver = MutableStateFlow(0)
        private var finished: CompletableDeferred<Unit>? = null

        override suspend fun record(activity: VoiceActivity, onLevel: (Float) -> Unit, onSpeech: () -> Unit): Recording {
            activities += activity
            val done = CompletableDeferred<Unit>()
            finished = done
            val n = recordings.value + 1
            recordings.value = n
            if (hears(n)) onSpeech()
            // As the real recorders do from their first frame on.
            onLevel(0f)
            try {
                done.await()
            } catch (e: CancellationException) {
                dropped.update { it + 1 }
                throw e
            }
            return Recording(byteArrayOf(1, 2, 3), "audio/wav", heardSpeech = keeps)
        }

        override fun finish() {
            finishes.update { it + 1 }
            finished?.complete(Unit)
        }

        /** Nobody cuts in; counted, so a chat that listens over its reply shows. */
        override suspend fun listenOver(
            bargeIn: BargeIn,
            playing: () -> Boolean,
            onTrip: () -> Unit,
            onLevel: (Float) -> Unit,
            onListening: () -> Unit,
        ): Recording? {
            listensOver.update { it + 1 }
            awaitCancellation()
        }
    }

    /** Plays at once; counts what it played, and how often call audio (talk-over's) was asked for and let go. */
    class Player : SpeechPlayer {
        val played = MutableStateFlow(0)
        /** Plays that ran to their end, not cut off. */
        val completed = MutableStateFlow(0)
        /** Holds each play open until completed, as a long reply plays on. */
        var hold: CompletableDeferred<Unit>? = null
        val routes = mutableListOf<Boolean>()
        var closed = 0
        override suspend fun play(audio: SpokenAudio) {
            played.update { it + 1 }
            hold?.await()
            completed.update { it + 1 }
        }

        override fun chainedChatAudio(): () -> Unit {
            routes += true
            return { closed++ }
        }
    }

    /** Holds the chat up, as the call service does once it's started from the screen. */
    class KeepAlive : VoiceKeepAlive {
        var holds = 0
        var releases = 0
        override fun hold(onEnd: () -> Unit, onLost: () -> Unit): Boolean {
            holds++
            return true
        }

        override fun release() {
            releases++
        }
    }

    /**
     * What the gateway was asked over REST, by path. Answers on [scope]'s own dispatcher, the test's, as
     * `FakeGateway` does: an answer coming on a real thread could land after its test was over.
     */
    class Gateway(
        scope: CoroutineScope,
        /** The profile's voice is a live call ([dev.hermeskotlin.core.voice.AudioApi.voiceLiveStatus]). */
        live: Boolean = false,
        /** The gateway can't write a recording down. */
        transcribes: Boolean = true,
    ) {
        val paths = mutableListOf<String>()
        val speakBodies = MutableStateFlow<List<String>>(emptyList())
        val client = createHttpClient(
            MockEngine(
                MockEngineConfig().apply {
                    (scope.coroutineContext[ContinuationInterceptor] as? CoroutineDispatcher)?.let { dispatcher = it }
                    addHandler { request ->
                        val path = request.url.encodedPath
                        paths += path
                        when (path) {
                            "/api/auth/ws-ticket" -> respond("""{"ticket":"T","ttl_seconds":30}""", HttpStatusCode.OK, json)
                            // Listening over the reply is on, as a gateway has it unless told otherwise.
                            "/api/config" -> respond("""{"voice":{"barge_in":true}}""", HttpStatusCode.OK, json)
                            "/api/audio/transcribe" ->
                                if (transcribes) respond("""{"ok":true,"transcript":"Turn the lights down"}""", HttpStatusCode.OK, json)
                                else respond("""{"ok":false,"error":"no speech provider"}""", HttpStatusCode.InternalServerError, json)
                            "/api/audio/voice-live/status" ->
                                respond(if (live) """{"mode":"gpt-live","available":true}""" else """{"mode":"chained","available":false}""", HttpStatusCode.OK, json)
                            "/api/audio/speak" -> {
                                val body = Json.parseToJsonElement(request.body.toByteArray().decodeToString()).jsonObject
                                speakBodies.update { it + body.getValue("text").jsonPrimitive.content }
                                respond("""{"data_url":"data:audio/mpeg;base64,AAAA","mime_type":"audio/mpeg"}""", HttpStatusCode.OK, json)
                            }
                            else ->
                                if (path.startsWith("/api/sessions")) respond("""{"session_id":"stored-9","messages":[]}""", HttpStatusCode.OK, json)
                                else respond("""{"ok":true}""", HttpStatusCode.OK, json)
                        }
                    }
                },
            ),
            PersistentCookiesStorage(InMemoryKeyValueStore()),
        )
        val audio = AudioApi(client)
    }
}

/** A chat connected to [socket] through [gateway]'s client; [onConnection] gets the link, for a test that drops it. */
internal suspend fun TestScope.wakeSession(
    gateway: WakeFixtures.Gateway,
    socket: WakeFixtures.Socket,
    onConnection: (GatewayConnection) -> Unit = {},
): ChatSession {
    val connection = GatewayConnection(AuthApi(gateway.client, PersistentCookiesStorage(InMemoryKeyValueStore())), { _, _ -> socket }, backgroundScope)
    onConnection(connection)
    connection.start(WakeFixtures.gateway)
    connection.state.first { it is ConnectionState.Connected }
    val session = ChatSession(WakeFixtures.gateway, null, null, connection, SessionsApi(gateway.client), backgroundScope)
    session.start()
    return session
}
