package dev.hermeskotlin.ui.voice

import dev.hermeskotlin.core.auth.AuthApi
import dev.hermeskotlin.core.auth.PersistentCookiesStorage
import dev.hermeskotlin.core.chat.ChatMessage
import dev.hermeskotlin.core.chat.ChatSession
import dev.hermeskotlin.core.connection.ConnectionState
import dev.hermeskotlin.core.connection.GatewayConnection
import dev.hermeskotlin.core.gateway.GatewayUrl
import dev.hermeskotlin.core.network.createHttpClient
import dev.hermeskotlin.core.phone.CallReason
import dev.hermeskotlin.core.rpc.RpcTransport
import dev.hermeskotlin.core.sessions.SessionsApi
import dev.hermeskotlin.core.storage.InMemoryKeyValueStore
import dev.hermeskotlin.core.voice.AudioApi
import dev.hermeskotlin.core.voice.LiveAudioOutput
import dev.hermeskotlin.core.voice.LiveAudioRoutes
import dev.hermeskotlin.core.voice.LiveCall
import dev.hermeskotlin.core.voice.DeviceLock
import dev.hermeskotlin.core.voice.Recording
import dev.hermeskotlin.core.voice.SpeechPlayer
import dev.hermeskotlin.core.voice.SpokenAudio
import dev.hermeskotlin.core.voice.VoiceActivity
import dev.hermeskotlin.core.voice.LiveSystemCall
import dev.hermeskotlin.core.voice.VoiceKeepAlive
import dev.hermeskotlin.core.voice.VoiceRecorder
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.test.StandardTestDispatcher
import io.ktor.client.engine.mock.MockEngineConfig
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import dev.hermeskotlin.core.wear.CallChat
import dev.hermeskotlin.ui.JvmOnly
import dev.hermeskotlin.ui.calls.resolveWhileCallIsPresent
import kotlinx.coroutines.async
import kotlin.test.assertNull
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import dev.hermeskotlin.ui.resources.Res
import dev.hermeskotlin.ui.resources.voice_error_live_vendor
import dev.hermeskotlin.ui.resources.voice_muted_by_android
import dev.hermeskotlin.ui.resources.voice_muted_in_kyllene
import org.jetbrains.compose.resources.getString

class LiveConversationTest {

    private val gateway = GatewayUrl.parse("https://hermes.example.ts.net")
    private val json = headersOf(HttpHeaders.ContentType, "application/json")

    /** The gateway's socket: creates the chat and takes prompts; the test plays the turn's events. */
    private class Socket : RpcTransport {
        private val inbound = Channel<String>(Channel.UNLIMITED).apply {
            trySend("""{"jsonrpc":"2.0","method":"event","params":{"type":"gateway.ready","payload":{}}}""")
        }
        val submits = MutableStateFlow<List<JsonObject>>(emptyList())
        override val incoming: Flow<String> = inbound.receiveAsFlow()

        /** What the phone answered the gateway's own requests (an approval, a question) with. */
        val answers = MutableStateFlow<List<JsonObject>>(emptyList())

        override suspend fun send(text: String) {
            val message = Json.parseToJsonElement(text).jsonObject
            if (message["method"] == null && message["result"] != null) return answers.update { it + message }
            val id = message["id"] ?: return
            val result = when (message["method"]?.jsonPrimitive?.contentOrNull) {
                "session.create" -> """{"session_id":"rt9","stored_session_id":"stored-9","message_count":0,"messages":[],"info":{}}"""
                "prompt.submit" -> {
                    val queued = message["params"]?.jsonObject?.get("queued")?.jsonPrimitive?.contentOrNull == "true"
                    """{"status":"${if (queued) "queued" else "streaming"}"}""".also { submits.update { it + message } }
                }
                else -> "{}"
            }
            inbound.trySend("""{"jsonrpc":"2.0","id":$id,"result":$result}""")
        }

        override suspend fun close(code: Short, reason: String) = Unit

        fun push(raw: String) {
            inbound.trySend(raw)
        }

        fun event(type: String, payload: String = "{}") {
            inbound.trySend("""{"jsonrpc":"2.0","method":"event","params":{"type":"$type","session_id":"rt9","payload":$payload}}""")
        }
    }

    /** [calls]: shared by several, each connect and close, in order, by [name]. */
    private class FakeCall(
        private val calls: MutableList<String>? = null,
        private val name: String = "",
        override val audioOutput: LiveAudioOutput? = null,
    ) : LiveCall {
        private val incoming = Channel<String>(Channel.UNLIMITED)
        override val events: ReceiveChannel<String> = incoming
        val sent = MutableStateFlow<List<JsonObject>>(emptyList())
        var answer: String? = null
        var closed = false

        override suspend fun connect(answer: suspend (offerSdp: String) -> String) {
            calls?.add("$name connect")
            this.answer = answer("v=0 offer\r\n")
        }

        /** When the voice says what it's handed, as the real one does; null for one whose transcript has no times. */
        var spokenAt: Long? = 1_000

        /** What the voice says when it's handed a question; null: as a real voice asks it. */
        var asks: String? = null

        override fun send(event: String): Boolean {
            val sent = Json.parseToJsonElement(event).jsonObject
            this.sent.update { it + sent }
            // The voice asks what Hermes asks: its words come back as the call's transcript.
            val content = sent["content"]?.jsonPrimitive?.contentOrNull.orEmpty()
            if (content.startsWith("Hermes needs an answer")) {
                val at = spokenAt?.let { ""","start_ms":$it,"end_ms":${it + 900}""" }.orEmpty()
                val asked = asks ?: if ("approval" in content) "Should I go ahead, yes or no?" else "Which one would you like?"
                receive("""{"type":"session.output_transcript.delta","delta":"$asked"$at}""")
            }
            return true
        }

        override fun speaking() = false
        override fun micLevel() = 0f
        override fun setMuted(muted: Boolean) = Unit

        override fun close() {
            if (!closed) calls?.add("$name close")
            closed = true
            incoming.close()
        }

        fun receive(event: String) {
            incoming.trySend(event)
        }

        fun said(type: String) = sent.value.filter { it["type"]?.jsonPrimitive?.contentOrNull == type }.map { it["content"]!!.jsonPrimitive.content }
    }

    private object NoRecorder : VoiceRecorder {
        var recordings = 0
        override suspend fun record(activity: VoiceActivity, onLevel: (Float) -> Unit, onSpeech: () -> Unit): Recording {
            recordings++
            return Recording(ByteArray(0), "audio/wav", heardSpeech = false)
        }

        override fun finish() = Unit
    }

    private object Silent : SpeechPlayer {
        override suspend fun play(audio: SpokenAudio) = Unit
    }

    private fun http(
        mode: String,
        offers: MutableList<String>,
        testDispatcher: CoroutineDispatcher? = null,
        beforeLiveStatus: suspend () -> Unit = {},
        beforeVoiceConfig: suspend () -> Unit = {},
    ) = createHttpClient(
        MockEngine(MockEngineConfig().apply {
            testDispatcher?.let { dispatcher = it }
            addHandler { request ->
                when (request.url.encodedPath) {
                    "/api/auth/ws-ticket" -> respond("""{"ticket":"T","ttl_seconds":30}""", HttpStatusCode.OK, json)
                    "/api/audio/voice-live/status" -> {
                        beforeLiveStatus()
                        respond("""{"ok":true,"mode":"$mode","available":true,"reason":null,"model":"gpt-live-1","voice":"marin"}""", HttpStatusCode.OK, json)
                    }
                    "/api/config" -> {
                        beforeVoiceConfig()
                        respond("""{"ok":true}""", HttpStatusCode.OK, json)
                    }
                    "/api/audio/voice-live/session" -> {
                        offers += request.body.toByteArray().decodeToString()
                        respond("""{"ok":true,"session":{"id":"live-1"},"transport":{"type":"webrtc","sdp":"v=0 answer\r\n"}}""", HttpStatusCode.OK, json)
                    }
                    else -> respond("""{"ok":true}""", HttpStatusCode.OK, json)
                }
            }
        }),
        PersistentCookiesStorage(InMemoryKeyValueStore()),
    )

    @Test
    fun gptLiveExposesCallOutputWithoutOpeningChainedAudio() = runTest {
        val client = http("gpt-live", mutableListOf())
        val socket = Socket()
        val connection = GatewayConnection(AuthApi(client, PersistentCookiesStorage(InMemoryKeyValueStore())), { _, _ -> socket }, backgroundScope)
        connection.start(gateway)
        connection.state.first { it is ConnectionState.Connected }
        val session = ChatSession(gateway, null, null, connection, SessionsApi(client), backgroundScope)
        session.start()
        val player = object : SpeechPlayer {
            override suspend fun play(audio: SpokenAudio) = Unit
            override fun chainedChatAudio(): () -> Unit = error("GPT Live must not change chained audio")
        }
        val output = object : LiveAudioOutput {
            override val state = MutableStateFlow(LiveAudioRoutes())
            override suspend fun select(id: Int) = false
        }
        val voice = VoiceController(AudioApi(client), NoRecorder, player, backgroundScope, backgroundScope) {
            FakeCall(audioOutput = output)
        }
        voice.startChat(session, gateway, "work")
        assertSame(output, voice.chat.first { it.live && it.phase == VoicePhase.Listening }.audioOutput)
        voice.stopChat()
        assertNull(voice.chat.first { it.phase == VoicePhase.Off }.audioOutput)
    }

    @Test
    fun systemMuteAndHangupUseTheSameLiveSessionAsCaptions() = runTest {
        val client = http("gpt-live", mutableListOf())
        val connection = GatewayConnection(AuthApi(client, PersistentCookiesStorage(InMemoryKeyValueStore())), { _, _ -> Socket() }, backgroundScope)
        connection.start(gateway)
        connection.state.first { it is ConnectionState.Connected }
        val session = ChatSession(gateway, null, null, connection, SessionsApi(client), backgroundScope)
        session.start()
        val appOutput = object : LiveAudioOutput {
            override val state = MutableStateFlow(LiveAudioRoutes())
            override suspend fun select(id: Int) = false
        }
        val telecomOutput = object : LiveAudioOutput {
            override val state = MutableStateFlow(LiveAudioRoutes(listOf(
                dev.hermeskotlin.core.voice.LiveAudioRoute(1, dev.hermeskotlin.core.voice.LiveAudioRouteKind.Earpiece),
                dev.hermeskotlin.core.voice.LiveAudioRoute(2, dev.hermeskotlin.core.voice.LiveAudioRouteKind.Speaker),
            ), selectedId = 1))
            override suspend fun select(id: Int) = id == 2
        }
        val call = FakeCall(audioOutput = appOutput)
        lateinit var mute: (Boolean) -> Unit
        lateinit var end: () -> Unit
        var active = false
        var released = false
        val keeper = object : VoiceKeepAlive {
            override fun hold(onEnd: () -> Unit, onLost: () -> Unit) = true
            override fun release() = Unit
            override suspend fun registerLiveCall(name: String, onMute: (Boolean) -> Unit, onEnd: () -> Unit): LiveSystemCall {
                assertEquals("Fixture", name)
                mute = onMute
                end = onEnd
                return object : LiveSystemCall {
                    override val audioOutput = telecomOutput
                    override suspend fun activate() { active = true }
                    override fun close() { released = true }
                }
            }
        }
        val voice = VoiceController(AudioApi(client), NoRecorder, Silent, backgroundScope, backgroundScope, keepAlive = keeper) { call }
        voice.startChat(session, gateway, "work", callName = "Fixture")
        voice.chat.first { it.live && it.phase == VoicePhase.Listening }
        call.receive("""{"type":"error","error":{"message":"A test error"}}""")
        runCurrent()
        assertFalse(active)
        call.receive("""{"type":"session.started"}""")
        runCurrent()
        assertTrue(active)
        assertSame(telecomOutput, voice.chat.value.audioOutput)
        mute(true)
        voice.toggleMute()
        assertTrue(voice.chat.value.muted)
        call.receive("""{"type":"session.output_transcript.delta","delta":"Still here."}""")
        assertTrue(voice.chat.first { it.caption == "Still here." }.muted)
        mute(false)
        call.receive("""{"type":"session.input_transcript.delta","delta":"I am back."}""")
        assertFalse(voice.chat.first { it.caption == "I am back." }.muted)
        voice.toggleMute()
        assertEquals(Res.string.voice_muted_in_kyllene, muteStatus(voice.chat.value))
        mute(true)
        assertEquals(Res.string.voice_muted_by_android, muteStatus(voice.chat.value))
        mute(false)
        assertTrue(voice.chat.value.muted)
        assertEquals(Res.string.voice_muted_in_kyllene, muteStatus(voice.chat.value))
        voice.toggleMute()
        assertFalse(voice.chat.value.muted)
        end()
        runCurrent()
        assertTrue(call.closed)
        assertTrue(released)
    }

    @Test
    fun endingAnIncomingSystemCallCancelsItsSuspendedChatLookup() = runTest {
        val incoming = MutableStateFlow<String?>("ring")
        val started = CompletableDeferred<Unit>()
        val cancelled = CompletableDeferred<Unit>()
        val result = async {
            resolveWhileCallIsPresent("ring", incoming) {
                try {
                    started.complete(Unit)
                    awaitCancellation()
                } finally {
                    cancelled.complete(Unit)
                }
            }
        }

        started.await()
        incoming.value = "another-call"
        assertNull(result.await())
        assertTrue(cancelled.isCompleted)
        assertNull(resolveWhileCallIsPresent<CallChat>("ring", incoming) { error("Call already gone") })
        assertEquals(CallChat.Failed("Test"), resolveWhileCallIsPresent("another-call", incoming) {
            CallChat.Failed("Test")
        })
    }

    @Test
    @JvmOnly
    fun rejectedOutgoingSystemActivationClosesVoiceAndTelecom() = runTest {
        rejectedSystemActivationClosesVoiceAndTelecom(incoming = false)
    }

    @Test
    @JvmOnly
    fun rejectedIncomingSystemActivationClosesVoiceAndTelecom() = runTest {
        rejectedSystemActivationClosesVoiceAndTelecom(incoming = true)
    }

    private suspend fun TestScope.rejectedSystemActivationClosesVoiceAndTelecom(incoming: Boolean) {
        val client = http("gpt-live", mutableListOf())
        val connection = GatewayConnection(AuthApi(client, PersistentCookiesStorage(InMemoryKeyValueStore())), { _, _ -> Socket() }, backgroundScope)
        connection.start(gateway)
        connection.state.first { it is ConnectionState.Connected }
        val session = ChatSession(gateway, null, null, connection, SessionsApi(client), backgroundScope)
        session.start()
        val call = FakeCall()
        var released = false
        val registration = object : LiveSystemCall {
            override suspend fun activate() = error("Platform rejected activation")
            override fun close() { released = true }
        }
        val keeper = object : VoiceKeepAlive {
            override fun hold(onEnd: () -> Unit, onLost: () -> Unit) = true
            override fun release() = Unit
            override suspend fun registerLiveCall(name: String, onMute: (Boolean) -> Unit, onEnd: () -> Unit) =
                registration.also { assertFalse(incoming) }
            override suspend fun attachIncomingLiveCall(id: String, onMute: (Boolean) -> Unit, onEnd: () -> Unit) =
                registration.also { assertEquals("ring", id); assertTrue(incoming) }
        }
        val voice = VoiceController(AudioApi(client), NoRecorder, Silent, backgroundScope, backgroundScope, keepAlive = keeper) { call }
        var answers = 0
        voice.startChat(session, gateway, "work", incomingSystemCallId = "ring".takeIf { incoming }, onIncomingReady = { answers++ })
        voice.chat.first { it.live && it.phase == VoicePhase.Listening }
        call.receive("""{"type":"session.started"}""")

        val ended = voice.chat.first { it.phase == VoicePhase.Off }
        assertTrue(ended.error?.isNotBlank() == true)
        assertTrue(call.closed)
        assertTrue(released)
        assertEquals(0, answers)
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test
    fun answeredIncomingCallUsesItsExistingSystemConnection() = runTest {
        val client = http("gpt-live", mutableListOf())
        val connection = GatewayConnection(AuthApi(client, PersistentCookiesStorage(InMemoryKeyValueStore())), { _, _ -> Socket() }, backgroundScope)
        connection.start(gateway)
        connection.state.first { it is ConnectionState.Connected }
        val session = ChatSession(gateway, null, null, connection, SessionsApi(client), backgroundScope)
        session.start()
        val call = FakeCall()
        lateinit var disconnect: () -> Unit
        var activated = false
        var closed = false
        val keeper = object : VoiceKeepAlive {
            override fun hold(onEnd: () -> Unit, onLost: () -> Unit) = true
            override fun release() = Unit
            override suspend fun registerLiveCall(name: String, onMute: (Boolean) -> Unit, onEnd: () -> Unit): LiveSystemCall =
                error("Answering an existing call must not place an outgoing call")

            override suspend fun attachIncomingLiveCall(id: String, onMute: (Boolean) -> Unit, onEnd: () -> Unit): LiveSystemCall {
                assertEquals("incoming-1", id)
                disconnect = onEnd
                return object : LiveSystemCall {
                    override suspend fun activate() { activated = true }
                    override fun close() { closed = true }
                }
            }
        }
        val voice = VoiceController(AudioApi(client), NoRecorder, Silent, backgroundScope, backgroundScope, keepAlive = keeper) { call }
        var answers = 0
        voice.startChat(session, gateway, null, opener = CallReason("A question"), incomingSystemCallId = "incoming-1",
            onIncomingReady = { answers++ })
        voice.chat.first { it.live && it.phase == VoicePhase.Listening }
        assertFalse(activated)
        assertEquals(0, answers)
        call.receive("""{"type":"session.started"}""")
        runCurrent()
        assertTrue(activated)
        disconnect()
        runCurrent()
        assertTrue(call.closed)
        assertTrue(closed)
        assertEquals(1, answers)
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test
    fun answeredIncomingCallFallsBackToChainedOnlyIfTheSystemCallStillExists() = runTest {
        val client = http("chained", mutableListOf(), StandardTestDispatcher(testScheduler))
        val connection = GatewayConnection(AuthApi(client, PersistentCookiesStorage(InMemoryKeyValueStore())), { _, _ -> Socket() }, backgroundScope)
        val session = ChatSession(gateway, null, null, connection, SessionsApi(client), backgroundScope)
        val handedOff = mutableListOf<String>()
        val keeper = object : VoiceKeepAlive {
            override fun hold(onEnd: () -> Unit, onLost: () -> Unit) = true
            override fun release() = Unit
            override suspend fun handOffIncomingCallToApp(id: String): Boolean {
                handedOff += id
                return id == "answered"
            }
        }
        var recordings = 0
        val recorder = object : VoiceRecorder {
            override suspend fun record(activity: VoiceActivity, onLevel: (Float) -> Unit, onSpeech: () -> Unit): Recording {
                recordings++
                awaitCancellation()
            }
            override fun finish() = Unit
        }
        val voice = VoiceController(AudioApi(client), recorder, Silent, backgroundScope, backgroundScope, keepAlive = keeper) {
            error("Chained voice must not create a live call")
        }

        var answers = 0
        voice.startChat(session, gateway, null, incomingSystemCallId = "ended", onIncomingReady = { answers++ })
        runCurrent()
        assertEquals(VoicePhase.Off, voice.chat.value.phase)
        assertEquals(0, recordings)
        assertEquals(0, answers)

        voice.startChat(session, gateway, null, incomingSystemCallId = "answered", onIncomingReady = { answers++ })
        runCurrent()
        assertEquals(VoicePhase.Listening, voice.chat.value.phase)
        assertFalse(voice.chat.value.live)
        assertEquals(listOf("ended", "answered"), handedOff)
        assertEquals(1, recordings)
        assertEquals(1, answers)
        voice.stopChat()
    }

    @Test
    fun hangupDuringLiveStatusCancelsTheLookupWithoutAnswering() = runTest {
        hangupDuringVoiceSetupLookup(checkingLiveStatus = true)
    }

    @Test
    fun hangupDuringChainedSettingsCancelsTheLookupWithoutAnswering() = runTest {
        hangupDuringVoiceSetupLookup(checkingLiveStatus = false)
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private suspend fun TestScope.hangupDuringVoiceSetupLookup(checkingLiveStatus: Boolean) {
        val lookupStarted = CompletableDeferred<Unit>()
        val lookupCancelled = CompletableDeferred<Unit>()
        val waitForHangup: suspend () -> Unit = {
            lookupStarted.complete(Unit)
            try {
                awaitCancellation()
            } finally {
                lookupCancelled.complete(Unit)
            }
        }
        val client = http(if (checkingLiveStatus) "gpt-live" else "chained", mutableListOf(), StandardTestDispatcher(testScheduler),
            beforeLiveStatus = { if (checkingLiveStatus) waitForHangup() },
            beforeVoiceConfig = { if (!checkingLiveStatus) waitForHangup() })
        val connection = GatewayConnection(AuthApi(client, PersistentCookiesStorage(InMemoryKeyValueStore())), { _, _ -> Socket() }, backgroundScope)
        val session = ChatSession(gateway, null, null, connection, SessionsApi(client), backgroundScope)
        val incoming = MutableStateFlow<String?>("incoming")
        val keeper = object : VoiceKeepAlive {
            override val incomingLiveCall = incoming
            override fun hold(onEnd: () -> Unit, onLost: () -> Unit) = true
            override fun release() = Unit
            override suspend fun handOffIncomingCallToApp(id: String): Boolean =
                error("An ended call must not hand off to chained audio")
        }
        var answers = 0
        val voice = VoiceController(AudioApi(client), NoRecorder, Silent, backgroundScope, backgroundScope, keepAlive = keeper) {
            error("An ended call must not open a transport")
        }
        voice.startChat(session, gateway, null, incomingSystemCallId = "incoming", onIncomingReady = { answers++ })
        lookupStarted.await()
        runCurrent()
        incoming.value = null
        voice.chat.first { it.phase == VoicePhase.Off }
        assertTrue(lookupCancelled.isCompleted)
        assertEquals(0, answers)
        assertNull(voice.chat.value.error)
    }

    /** One call at a time, app-wide: a live call started on another screen ends this one, and connects after it closed. */
    @Test
    fun aLiveCallOnAnotherScreenEndsThisOneAndConnectsAfterIt() = runTest {
        val client = http("gpt-live", mutableListOf())
        val calls = mutableListOf<String>()
        suspend fun screen(name: String): Pair<ChatSession, VoiceController> {
            val connection = GatewayConnection(AuthApi(client, PersistentCookiesStorage(InMemoryKeyValueStore())), { _, _ -> Socket() }, backgroundScope)
            connection.start(gateway)
            connection.state.first { it is ConnectionState.Connected }
            val session = ChatSession(gateway, null, null, connection, SessionsApi(client), backgroundScope)
            session.start()
            return session to VoiceController(AudioApi(client), NoRecorder, Silent, backgroundScope, backgroundScope) { FakeCall(calls, name) }
        }
        val (oneSession, one) = screen("first")
        val (twoSession, two) = screen("second")

        one.startChat(oneSession, gateway, "work")
        one.chat.first { it.live && it.phase == VoicePhase.Listening }
        two.startChat(twoSession, gateway, "work")
        two.chat.first { it.live && it.phase == VoicePhase.Listening }

        assertEquals(VoicePhase.Off, one.chat.value.phase)
        assertEquals(listOf("first connect", "first close", "second connect"), calls)
        two.stopChat()
    }

    @Test
    fun aCallTheAgentPlacedOpensWithWhyOnceTheVoiceIsUp() = runTest {
        val client = http("gpt-live", mutableListOf())
        val socket = Socket()
        val connection = GatewayConnection(AuthApi(client, PersistentCookiesStorage(InMemoryKeyValueStore())), { _, _ -> socket }, backgroundScope)
        connection.start(gateway)
        connection.state.first { it is ConnectionState.Connected }
        val session = ChatSession(gateway, null, null, connection, SessionsApi(client), backgroundScope)
        session.start()
        val call = FakeCall()
        val voice = VoiceController(AudioApi(client), NoRecorder, Silent, backgroundScope, backgroundScope) { call }

        voice.startChat(session, gateway, "work", opener = CallReason("The deploy failed", "Build 42"))
        voice.chat.first { it.live && it.phase == VoicePhase.Listening }
        // Nothing is said before the voice is up: it would drop it.
        assertTrue(call.said("session.commentary.append").isEmpty())
        call.receive("""{"type":"session.started","session":{"id":"live-1"}}""")
        call.sent.first { sent -> sent.any { it["type"]?.jsonPrimitive?.contentOrNull == "session.commentary.append" } }
        val said = call.said("session.commentary.append").single()
        assertTrue(said.contains("tell them why, briefly: The deploy failed"), said)
        assertTrue(said.contains("Build 42"), said)
        // Said by the voice, not a request: no Hermes turn starts.
        assertTrue(socket.submits.value.isEmpty())
        voice.stopChat()
    }

    @Test
    fun aRequestTheVoiceHandsOverIsAHermesTurnAndItsReplyGoesBackToTheVoice() = runTest {
        val offers = mutableListOf<String>()
        val client = http("gpt-live", offers)
        val socket = Socket()
        val connection = GatewayConnection(AuthApi(client, PersistentCookiesStorage(InMemoryKeyValueStore())), { _, _ -> socket }, backgroundScope)
        connection.start(gateway)
        connection.state.first { it is ConnectionState.Connected }
        val session = ChatSession(gateway, null, null, connection, SessionsApi(client), backgroundScope)
        session.start()
        val call = FakeCall()
        val voice = VoiceController(AudioApi(client), NoRecorder, Silent, backgroundScope, backgroundScope) { call }

        voice.startChat(session, gateway, "work")
        voice.chat.first { it.live && it.phase == VoicePhase.Listening }
        // The gateway traded the phone's offer for the vendor's answer, opening with the chat so far.
        assertEquals("v=0 answer\r\n", call.answer)
        assertTrue(offers.single().contains("v=0 offer\\r\\n"))

        call.receive("""{"type":"session.input_transcript.delta","delta":"What's the weather","start_ms":0,"end_ms":900}""")
        call.receive("""{"type":"session.input_transcript.delta","delta":" in Chicago?","start_ms":900,"end_ms":1500}""")
        call.receive("""{"type":"session.delegation.created","delegation":{"id":"d1","type":"client","target":"backend"}}""")

        val submit = socket.submits.first { it.isNotEmpty() }.single()["params"]!!.jsonObject
        assertEquals("What's the weather in Chicago?", submit["text"]!!.jsonPrimitive.content)
        assertEquals("voice-live", submit["surface"]!!.jsonPrimitive.content)
        assertEquals("User: What's the weather in Chicago?", submit["voice_context"]!!.jsonPrimitive.content)
        voice.chat.first { it.phase == VoicePhase.Thinking }

        socket.event("message.start")
        socket.event("tool.start", """{"tool_id":"t1","name":"web_search","context":"weather Chicago"}""")
        socket.event("message.delta", """{"text":"It's **sunny** and 34 degrees. "}""")
        socket.event("message.delta", """{"text":"Light"}""")
        // A whole sentence goes to the voice while the reply is still streaming.
        call.sent.first { sent -> sent.any { it["type"]?.jsonPrimitive?.contentOrNull == "session.commentary.append" } }
        assertEquals(listOf("It's sunny and 34 degrees."), call.said("session.commentary.append"))
        assertEquals(listOf("Hermes is working: weather Chicago. Not done yet."), call.said("session.thinking.append"))
        assertEquals("weather Chicago", voice.chat.value.working)
        // The chip goes once the tool is done, while the reply still streams.
        socket.event("tool.complete", """{"tool_id":"t1"}""")
        voice.chat.first { it.working == null }

        socket.event("message.delta", """{"text":" wind"}""")
        socket.event("message.complete", """{"text":"It's **sunny** and 34 degrees. Light wind","status":"complete"}""")
        call.sent.first { sent -> sent.count { it["type"]?.jsonPrimitive?.contentOrNull == "session.commentary.append" } == 2 }
        assertEquals(listOf("It's sunny and 34 degrees.", "Light wind"), call.said("session.commentary.append"))
        assertTrue(call.sent.value.filter { it["type"]?.jsonPrimitive?.contentOrNull == "session.commentary.append" }.all { it["delegation_id"]!!.jsonPrimitive.content == "d1" })
        voice.chat.first { it.phase == VoicePhase.Listening }

        voice.stopChat()
        voice.chat.first { it.phase == VoicePhase.Off }
        assertTrue(call.closed)
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test
    fun shortcutRingbackWaitsThreeSecondsBetweenClipsAndStopsWhenLiveAnswers() = runTest {
        val player = RingbackPlayer()
        val (voice, call) = ringingCall(player)
        voice.chat.first { it.live && it.phase == VoicePhase.Listening }
        runCurrent()
        assertTrue(player.playing)
        advanceTimeBy(750); runCurrent()
        assertFalse(player.playing)
        advanceTimeBy(2_999); runCurrent()
        assertEquals(1, player.clips)
        advanceTimeBy(1); runCurrent()
        assertEquals(2, player.clips)
        call.receive("""{"type":"session.started"}""")
        runCurrent()
        assertFalse(player.playing)
        advanceTimeBy(4_000); runCurrent()
        assertEquals(2, player.clips)
        assertTrue(voice.chat.value.live)
        voice.stopChat()
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test
    @JvmOnly
    fun ringbackStopsOnEarlySpeechHangupAndConnectionFailureButManualCallsStayQuiet() = runTest {
        for (ending in listOf("speech", "hangup", "failure", "manual", "playback", "fallback", "error")) {
            val player = RingbackPlayer(fails = ending == "playback")
            val (voice, call) = ringingCall(player, enabled = ending != "manual", mode = if (ending == "fallback") "chained" else "gpt-live")
            voice.chat.first { it.phase == VoicePhase.Listening }
            runCurrent()
            when (ending) {
                "speech" -> call.receive("""{"type":"session.output_transcript.delta","delta":"Hello"}""")
                "hangup" -> voice.stopChat()
                "error" -> call.receive("""{"type":"error","error":{"message":"Provider unavailable"}}""")
                "failure" -> call.receive("""{"type":"session.closed","reason":"failed"}""")
            }
            runCurrent()
            if (ending != "playback") assertFalse(player.playing, ending)
            val count = player.clips
            advanceTimeBy(4_000); runCurrent()
            assertEquals(count, player.clips, ending)
            if (ending == "manual") assertEquals(0, count)
            if (ending == "playback") assertTrue(voice.chat.value.live)
            voice.stopChat(); runCurrent()
        }
    }

    private class RingbackPlayer(val fails: Boolean = false) : SpeechPlayer {
        var clips = 0
        var playing = false
        override suspend fun play(audio: SpokenAudio) = Unit
        override suspend fun playRingback() {
            clips++
            if (fails) error("Speaker unavailable")
            playing = true
            try { delay(750) } finally { playing = false }
        }
    }

    private fun TestScope.ringingCall(player: SpeechPlayer, enabled: Boolean = true, mode: String = "gpt-live"): Pair<VoiceController, FakeCall> {
        val client = http(mode, mutableListOf(), StandardTestDispatcher(testScheduler))
        val connection = GatewayConnection(AuthApi(client, PersistentCookiesStorage(InMemoryKeyValueStore())), { _, _ -> Socket() }, backgroundScope)
        val session = ChatSession(gateway, null, null, connection, SessionsApi(client), backgroundScope)
        val call = FakeCall()
        val recorder = object : VoiceRecorder {
            override suspend fun record(activity: VoiceActivity, onLevel: (Float) -> Unit, onSpeech: () -> Unit): Recording = awaitCancellation()
            override fun finish() = Unit
        }
        val voice = VoiceController(AudioApi(client), recorder, player, backgroundScope, backgroundScope) { call }
        voice.startChat(session, gateway, null, ringback = enabled)
        return voice to call
    }

    /** A live call whose request d1 started a turn that is now running. */
    private suspend fun TestScope.callWithATurn(lock: DeviceLock = DeviceLock.None): Queued {
        val client = http("gpt-live", mutableListOf())
        val socket = Socket()
        val connection = GatewayConnection(AuthApi(client, PersistentCookiesStorage(InMemoryKeyValueStore())), { _, _ -> socket }, backgroundScope)
        connection.start(gateway)
        connection.state.first { it is ConnectionState.Connected }
        val session = ChatSession(gateway, null, null, connection, SessionsApi(client), backgroundScope)
        session.start()
        val call = FakeCall()
        val voice = VoiceController(AudioApi(client), NoRecorder, Silent, backgroundScope, backgroundScope, deviceLock = lock) { call }
        voice.startChat(session, gateway, null)
        voice.chat.first { it.live && it.phase == VoicePhase.Listening }
        call.receive("""{"type":"session.started","session":{"id":"live-1"}}""")
        call.receive("""{"type":"session.input_transcript.delta","delta":"Clean the build","start_ms":0,"end_ms":900}""")
        call.receive("""{"type":"session.delegation.created","delegation":{"id":"d1"}}""")
        socket.submits.first { it.size == 1 }
        socket.event("message.start")
        session.state.first { it.running }
        return Queued(socket, session, call, voice)
    }

    @Test
    fun anApprovalHermesStopsOnIsAskedByTheVoiceAndTheSpokenAnswerGoesBack() = runTest {
        val (socket, session, call, voice) = callWithATurn()

        socket.push("""{"jsonrpc":"2.0","id":"srq-1","method":"approval","params":{"session_id":"rt9","command":"rm -rf build","description":"Delete the build folder","choices":["once","session","deny"]}}""")
        call.sent.first { sent -> sent.any { it["content"]?.jsonPrimitive?.contentOrNull?.contains("Delete the build folder") == true } }
        assertEquals(1, call.said("session.instructions.append").size)
        assertEquals(
            "Hermes needs an answer before it goes on. Hermes needs your approval: Delete the build folder. Say yes, for this chat, or no.",
            call.said("session.commentary.append").last(),
        )

        // The person's own words answer it; the voice's request isn't a new turn and doesn't stop the waiting one.
        call.receive("""{"type":"session.input_transcript.delta","delta":"Yes, for this chat.","start_ms":2000,"end_ms":3000}""")
        call.receive("""{"type":"session.delegation.created","delegation":{"id":"d2"}}""")
        val answer = socket.answers.first { it.isNotEmpty() }.single()
        assertEquals("srq-1", answer["id"]!!.jsonPrimitive.content)
        assertEquals("session", answer["result"]!!.jsonObject["choice"]!!.jsonPrimitive.content)
        assertEquals(1, socket.submits.value.size)
        assertTrue(session.state.value.running)

        // The turn carries on, and its reply still goes to the request that started it.
        socket.event("message.complete", """{"text":"Deleted.","status":"complete"}""")
        call.sent.first { sent -> sent.any { it["delegation_id"]?.jsonPrimitive?.contentOrNull == "d1" && it["content"]?.jsonPrimitive?.contentOrNull == "Deleted." } }
        voice.stopChat()
    }

    @Test
    fun aLoneQuestionSentAsABatchIsAskedAndAnsweredUnderItsId() = runTest {
        val (socket, _, call, voice) = callWithATurn()
        socket.push("""{"jsonrpc":"2.0","id":"srq-3","method":"clarify","params":{"session_id":"rt9","questions":[{"qid":"q1","question":"Which color?","choices":["Red","Blue"]}]}}""")
        call.sent.first { sent -> sent.any { it["content"]?.jsonPrimitive?.contentOrNull?.contains("Which color?") == true } }

        call.receive("""{"type":"session.input_transcript.delta","delta":"Blue please","start_ms":2000,"end_ms":3000}""")
        call.receive("""{"type":"session.delegation.created","delegation":{"id":"d2"}}""")
        val answer = socket.answers.first { it.isNotEmpty() }.single()
        assertEquals("Blue", answer["result"]!!.jsonObject["answers"]!!.jsonObject["q1"]!!.jsonPrimitive.content)
        voice.stopChat()
    }

    @Test
    @JvmOnly // The unlock line comes from the catalogue, which the Android host tests don't have.
    fun anApprovalIsntTakenFromALockedPhone() = runTest {
        var locked = true
        val (socket, session, call, voice) = callWithATurn { locked }
        socket.push("""{"jsonrpc":"2.0","id":"srq-1","method":"approval","params":{"session_id":"rt9","command":"rm -rf build","choices":["once","deny"]}}""")
        call.sent.first { sent -> sent.any { it["content"]?.jsonPrimitive?.contentOrNull?.contains("Unlock the phone") == true } }
        assertTrue(call.said("session.commentary.append").none { it.contains("rm -rf build") })

        // Unlocked, it's asked.
        locked = false
        call.sent.first { sent -> sent.any { it["content"]?.jsonPrimitive?.contentOrNull?.contains("rm -rf build") == true } }
        assertTrue(session.state.value.running)
        voice.stopChat()
    }

    @Test
    fun aHandOverAfterTheAnswerDoesntStopTheTurn() = runTest {
        val (socket, session, call, voice) = callWithATurn()
        socket.push("""{"jsonrpc":"2.0","id":"srq-1","method":"approval","params":{"session_id":"rt9","command":"rm -rf build","choices":["once","deny"]}}""")
        call.sent.first { sent -> sent.any { it["content"]?.jsonPrimitive?.contentOrNull?.contains("rm -rf build") == true } }
        call.receive("""{"type":"session.input_transcript.delta","delta":"Yes.","start_ms":2000,"end_ms":3000}""")
        call.receive("""{"type":"session.delegation.created","delegation":{"id":"d2"}}""")
        socket.answers.first { it.isNotEmpty() }
        // The voice hands the same answer over again: not a new request.
        call.receive("""{"type":"session.delegation.created","delegation":{"id":"d3"}}""")
        call.sent.first { sent -> sent.any { it["delegation_id"]?.jsonPrimitive?.contentOrNull == "d3" } }
        assertEquals(1, socket.submits.value.size)
        assertEquals(1, socket.answers.value.size)
        assertTrue(session.state.value.running)
        voice.stopChat()
    }

    @Test
    fun wordsBeforeTheVoiceAskedBackArentTheAnswer() = runTest {
        val (socket, session, call, voice) = callWithATurn()
        socket.push("""{"jsonrpc":"2.0","id":"srq-1","method":"approval","params":{"session_id":"rt9","command":"rm -rf build","choices":["once","deny"]}}""")
        call.sent.first { sent -> sent.any { it["content"]?.jsonPrimitive?.contentOrNull?.contains("rm -rf build") == true } }
        call.receive("""{"type":"session.input_transcript.delta","delta":"Yes.","start_ms":2000,"end_ms":2500}""")
        call.receive("""{"type":"session.output_transcript.delta","delta":"Are you sure?","start_ms":2600,"end_ms":3000}""")
        call.receive("""{"type":"session.input_transcript.delta","delta":"No, don't.","start_ms":3200,"end_ms":3800}""")
        call.receive("""{"type":"session.delegation.created","delegation":{"id":"d2"}}""")
        val answer = socket.answers.first { it.isNotEmpty() }.single()
        assertEquals("deny", answer["result"]!!.jsonObject["choice"]!!.jsonPrimitive.content)
        assertTrue(session.state.value.running)
        voice.stopChat()
    }

    @Test
    fun theVoiceRespondingDoesntCutTheAnswerShort() = runTest {
        val (socket, _, call, voice) = callWithATurn()
        socket.push("""{"jsonrpc":"2.0","id":"srq-1","method":"approval","params":{"session_id":"rt9","command":"rm -rf build","choices":["once","deny"]}}""")
        call.sent.first { sent -> sent.any { it["content"]?.jsonPrimitive?.contentOrNull?.contains("rm -rf build") == true } }
        // The person's transcript lags: the voice's "Okay" comes in before the rest of what they said before it.
        call.receive("""{"type":"session.input_transcript.delta","delta":"No, don't","start_ms":2000,"end_ms":2400}""")
        call.receive("""{"type":"session.output_transcript.delta","delta":"Okay.","start_ms":3000,"end_ms":3300}""")
        call.receive("""{"type":"session.input_transcript.delta","delta":" do it.","start_ms":2400,"end_ms":2700}""")
        call.receive("""{"type":"session.delegation.created","delegation":{"id":"d2"}}""")
        val answer = socket.answers.first { it.isNotEmpty() }.single()
        assertEquals("deny", answer["result"]!!.jsonObject["choice"]!!.jsonPrimitive.content)
        voice.stopChat()
    }

    @Test
    fun wordsFromBeforeTheQuestionComingInLateArentTheAnswer() = runTest {
        val (socket, _, call, voice) = callWithATurn()
        socket.push("""{"jsonrpc":"2.0","id":"srq-1","method":"approval","params":{"session_id":"rt9","command":"rm -rf build","choices":["once","deny"]}}""")
        call.sent.first { sent -> sent.any { it["content"]?.jsonPrimitive?.contentOrNull?.contains("rm -rf build") == true } }
        // Said before the voice asked (to something else), and only now written down.
        call.receive("""{"type":"session.input_transcript.delta","delta":"Yes, go ahead.","start_ms":400,"end_ms":900}""")
        call.receive("""{"type":"session.delegation.created","delegation":{"id":"d2"}}""")
        call.sent.first { sent -> sent.any { it["delegation_id"]?.jsonPrimitive?.contentOrNull == "d2" } }
        assertTrue(socket.answers.value.isEmpty())
        voice.stopChat()
    }

    @Test
    fun withoutTimesTheAnswerAndANewRequestAreStillTold() = runTest {
        val (socket, _, call, voice) = callWithATurn()
        call.spokenAt = null
        socket.push("""{"jsonrpc":"2.0","id":"srq-1","method":"approval","params":{"session_id":"rt9","command":"rm -rf build","choices":["once","deny"]}}""")
        call.sent.first { sent -> sent.any { it["content"]?.jsonPrimitive?.contentOrNull?.contains("rm -rf build") == true } }
        call.receive("""{"type":"session.input_transcript.delta","delta":"Yes."}""")
        call.receive("""{"type":"session.delegation.created","delegation":{"id":"d2"}}""")
        val answer = socket.answers.first { it.isNotEmpty() }.single()
        assertEquals("once", answer["result"]!!.jsonObject["choice"]!!.jsonPrimitive.content)
        // The same answer handed over again isn't a request; new words after it are.
        call.receive("""{"type":"session.delegation.created","delegation":{"id":"d3"}}""")
        call.sent.first { sent -> sent.any { it["delegation_id"]?.jsonPrimitive?.contentOrNull == "d3" } }
        assertEquals(1, socket.submits.value.size)
        call.receive("""{"type":"session.input_transcript.delta","delta":"Now check the disk space."}""")
        call.receive("""{"type":"session.delegation.created","delegation":{"id":"d4"}}""")
        socket.submits.first { it.size == 2 }
        voice.stopChat()
    }

    @Test
    fun anAnswerIsTakenOnceThePersonStops() = runTest {
        val (socket, _, call, voice) = callWithATurn()
        socket.push("""{"jsonrpc":"2.0","id":"srq-1","method":"approval","params":{"session_id":"rt9","command":"rm -rf build","choices":["once","deny"]}}""")
        call.sent.first { sent -> sent.any { it["content"]?.jsonPrimitive?.contentOrNull?.contains("rm -rf build") == true } }
        call.receive("""{"type":"session.input_transcript.delta","delta":"Yes","start_ms":2000,"end_ms":2300}""")
        call.receive("""{"type":"session.delegation.created","delegation":{"id":"d2"}}""")
        delay(500)
        call.receive("""{"type":"session.input_transcript.delta","delta":", but first tell me what it does.","start_ms":2300,"end_ms":3000}""")
        call.sent.first { sent -> sent.any { it["delegation_id"]?.jsonPrimitive?.contentOrNull == "d2" } }
        assertEquals(
            "That wasn't clear. Hermes needs your approval: rm -rf build. Say yes, or no.",
            call.sent.value.single { it["delegation_id"]?.jsonPrimitive?.contentOrNull == "d2" }["content"]!!.jsonPrimitive.content,
        )
        assertTrue(socket.answers.value.isEmpty())
        voice.stopChat()
    }

    @Test
    fun aSecondHandOverWhileTheAnswerGoesIsntASecondAnswer() = runTest {
        val (socket, _, call, voice) = callWithATurn()
        socket.push("""{"jsonrpc":"2.0","id":"srq-1","method":"approval","params":{"session_id":"rt9","command":"rm -rf build","choices":["once","deny"]}}""")
        call.sent.first { sent -> sent.any { it["content"]?.jsonPrimitive?.contentOrNull?.contains("rm -rf build") == true } }
        call.receive("""{"type":"session.input_transcript.delta","delta":"Yes.","start_ms":2000,"end_ms":2500}""")
        call.receive("""{"type":"session.delegation.created","delegation":{"id":"d2"}}""")
        call.receive("""{"type":"session.delegation.created","delegation":{"id":"d3"}}""")
        call.sent.first { sent -> sent.any { it["delegation_id"]?.jsonPrimitive?.contentOrNull == "d3" } }
        socket.answers.first { it.isNotEmpty() }
        delay(5_000)
        assertEquals(1, socket.answers.value.size)
        assertEquals(1, socket.submits.value.size)
        voice.stopChat()
    }

    @Test
    fun aNewRequestRightAfterTheAnswerIsStillOne() = runTest {
        val (socket, _, call, voice) = callWithATurn()
        socket.push("""{"jsonrpc":"2.0","id":"srq-1","method":"approval","params":{"session_id":"rt9","command":"rm -rf build","choices":["once","deny"]}}""")
        call.sent.first { sent -> sent.any { it["content"]?.jsonPrimitive?.contentOrNull?.contains("rm -rf build") == true } }
        call.receive("""{"type":"session.input_transcript.delta","delta":"Yes.","start_ms":2000,"end_ms":2500}""")
        call.receive("""{"type":"session.delegation.created","delegation":{"id":"d2"}}""")
        socket.answers.first { it.isNotEmpty() }
        // Handed over before the new words' transcript comes in.
        call.receive("""{"type":"session.delegation.created","delegation":{"id":"d3"}}""")
        delay(300)
        call.receive("""{"type":"session.input_transcript.delta","delta":"Now check the disk space.","start_ms":6000,"end_ms":7000}""")
        socket.submits.first { it.size == 2 }
        assertTrue(socket.submits.value.last().toString().contains("check the disk space"))
        voice.stopChat()
    }

    @Test
    fun anUnclearAnswerIsAskedAgainAndNothingIsSent() = runTest {
        val (socket, session, call, voice) = callWithATurn()
        socket.push("""{"jsonrpc":"2.0","id":"srq-1","method":"approval","params":{"session_id":"rt9","command":"rm -rf build","choices":["once","deny"]}}""")
        session.state.first { it.inputRequests.isNotEmpty() }

        call.receive("""{"type":"session.input_transcript.delta","delta":"What does it delete?","start_ms":2000,"end_ms":3000}""")
        call.receive("""{"type":"session.delegation.created","delegation":{"id":"d2"}}""")
        call.sent.first { sent -> sent.any { it["delegation_id"]?.jsonPrimitive?.contentOrNull == "d2" } }
        assertEquals(
            "That wasn't clear. Hermes needs your approval: rm -rf build. Say yes, or no.",
            call.sent.value.single { it["delegation_id"]?.jsonPrimitive?.contentOrNull == "d2" }["content"]!!.jsonPrimitive.content,
        )
        assertTrue(socket.answers.value.isEmpty())
        assertEquals(1, socket.submits.value.size)
        voice.stopChat()
    }

    @Test
    fun anAnswerTheVoiceNeverHandsOverIsTakenOnceThePersonStops() = runTest {
        val (socket, session, call, voice) = callWithATurn()
        socket.push("""{"jsonrpc":"2.0","id":"srq-3","method":"clarify","params":{"session_id":"rt9","questions":[{"qid":"q1","question":"Which color?","choices":["Red","Blue"]}]}}""")
        call.sent.first { sent -> sent.any { it["content"]?.jsonPrimitive?.contentOrNull?.contains("Which color?") == true } }

        // The voice just talks on ("Green, nice!") instead of handing the answer over.
        call.receive("""{"type":"session.input_transcript.delta","delta":"Green.","start_ms":2000,"end_ms":2600}""")
        val answer = socket.answers.first { it.isNotEmpty() }.single()
        assertEquals("Green.", answer["result"]!!.jsonObject["answers"]!!.jsonObject["q1"]!!.jsonPrimitive.content)
        assertEquals(1, socket.submits.value.size)
        assertTrue(session.state.value.running)

        // Handed over late after all: not a second answer, nor a request that stops the turn. Told so while Hermes
        // still works on it, not once its turn is over.
        call.receive("""{"type":"session.delegation.created","delegation":{"id":"d2"}}""")
        val reply = call.sent.first { sent -> sent.any { it["delegation_id"]?.jsonPrimitive?.contentOrNull == "d2" } }
            .first { it["delegation_id"]?.jsonPrimitive?.contentOrNull == "d2" }
        assertTrue(reply.toString().contains("already has that answer"), reply.toString())
        assertTrue(session.state.value.running)
        delay(5_000)
        assertEquals(1, socket.answers.value.size)
        assertEquals(1, socket.submits.value.size)
        voice.stopChat()
    }

    @Test
    fun aQuestionBackIsLeftToTheVoice() = runTest {
        val (socket, _, call, voice) = callWithATurn()
        socket.push("""{"jsonrpc":"2.0","id":"srq-3","method":"clarify","params":{"session_id":"rt9","questions":[{"qid":"q1","question":"Which color?","choices":["Red","Blue"]}]}}""")
        call.sent.first { sent -> sent.any { it["content"]?.jsonPrimitive?.contentOrNull?.contains("Which color?") == true } }
        call.receive("""{"type":"session.input_transcript.delta","delta":"Which one is brighter","start_ms":2000,"end_ms":2600}""")
        delay(10_000)
        assertTrue(socket.answers.value.isEmpty())
        assertEquals(1, socket.submits.value.size)
        voice.stopChat()
    }

    @Test
    fun anApprovalIsTakenWithoutAHandOverOnlyWhenItsClear() = runTest {
        val (socket, _, call, voice) = callWithATurn()
        socket.push("""{"jsonrpc":"2.0","id":"srq-1","method":"approval","params":{"session_id":"rt9","command":"rm -rf build","choices":["once","deny"]}}""")
        call.sent.first { sent -> sent.any { it["content"]?.jsonPrimitive?.contentOrNull?.contains("rm -rf build") == true } }
        call.receive("""{"type":"session.input_transcript.delta","delta":"Okay, let me think","start_ms":2000,"end_ms":2600}""")
        delay(5_000)
        assertTrue(socket.answers.value.isEmpty())
        call.receive("""{"type":"session.input_transcript.delta","delta":"No, don't.","start_ms":9000,"end_ms":9600}""")
        val answer = socket.answers.first { it.isNotEmpty() }.single()
        assertEquals("deny", answer["result"]!!.jsonObject["choice"]!!.jsonPrimitive.content)
        voice.stopChat()
    }

    @Test
    fun aYesBeforeTheVoiceAskedIsLeftToTheVoice() = runTest {
        val (socket, _, call, voice) = callWithATurn()
        // The end of what the voice said before it was given the approval: it hasn't asked yet.
        call.asks = "Sure, I'll clean that up now."
        socket.push("""{"jsonrpc":"2.0","id":"srq-1","method":"approval","params":{"session_id":"rt9","command":"rm -rf build","choices":["once","deny"]}}""")
        call.sent.first { sent -> sent.any { it["content"]?.jsonPrimitive?.contentOrNull?.contains("rm -rf build") == true } }
        call.receive("""{"type":"session.input_transcript.delta","delta":"Yeah.","start_ms":2000,"end_ms":2400}""")
        delay(10_000)
        assertTrue(socket.answers.value.isEmpty())
        // The voice hands it over once it asked: then it's the answer.
        call.receive("""{"type":"session.delegation.created","delegation":{"id":"d2"}}""")
        val answer = socket.answers.first { it.isNotEmpty() }.single()
        assertEquals("once", answer["result"]!!.jsonObject["choice"]!!.jsonPrimitive.content)
        voice.stopChat()
    }

    @Test
    fun aYesToAQuestionLeftOverFromBeforeIsntTheApproval() = runTest {
        val (socket, _, call, voice) = callWithATurn()
        // A question of the voice's own, from before it was given the approval.
        call.asks = "On it. Want me to keep you posted?"
        socket.push("""{"jsonrpc":"2.0","id":"srq-1","method":"approval","params":{"session_id":"rt9","command":"rm -rf build","choices":["once","deny"]}}""")
        call.sent.first { sent -> sent.any { it["content"]?.jsonPrimitive?.contentOrNull?.contains("rm -rf build") == true } }
        call.receive("""{"type":"session.input_transcript.delta","delta":"Yeah.","start_ms":2000,"end_ms":2400}""")
        delay(10_000)
        assertTrue(socket.answers.value.isEmpty())
        voice.stopChat()
    }

    @Test
    fun aLoneOkayToAnApprovalIsLeftToTheVoice() = runTest {
        val (socket, _, call, voice) = callWithATurn()
        socket.push("""{"jsonrpc":"2.0","id":"srq-1","method":"approval","params":{"session_id":"rt9","command":"rm -rf build","choices":["once","deny"]}}""")
        call.sent.first { sent -> sent.any { it["content"]?.jsonPrimitive?.contentOrNull?.contains("rm -rf build") == true } }
        call.receive("""{"type":"session.input_transcript.delta","delta":"Okay.","start_ms":2000,"end_ms":2400}""")
        delay(10_000)
        assertTrue(socket.answers.value.isEmpty())
        voice.stopChat()
    }

    @Test
    fun aYesAfterAnUmIsTakenAsTheYes() = runTest {
        val (socket, _, call, voice) = callWithATurn()
        socket.push("""{"jsonrpc":"2.0","id":"srq-1","method":"approval","params":{"session_id":"rt9","command":"rm -rf build","choices":["once","deny"]}}""")
        call.sent.first { sent -> sent.any { it["content"]?.jsonPrimitive?.contentOrNull?.contains("rm -rf build") == true } }
        call.receive("""{"type":"session.input_transcript.delta","delta":"Um, yes.","start_ms":2000,"end_ms":2600}""")
        val answer = socket.answers.first { it.isNotEmpty() }.single()
        assertEquals("once", answer["result"]!!.jsonObject["choice"]!!.jsonPrimitive.content)
        voice.stopChat()
    }

    /** Hears each of [said] in turn, then nothing more. [onRecord] is told as each starts. */
    private class Saying(vararg said: String, val onRecord: () -> Unit = {}) : VoiceRecorder {
        val left = ArrayDeque(said.toList())

        override suspend fun record(activity: VoiceActivity, onLevel: (Float) -> Unit, onSpeech: () -> Unit): Recording {
            onRecord()
            if (left.isEmpty()) awaitCancellation()
            return Recording(left.first().encodeToByteArray(), "audio/wav", heardSpeech = true)
        }

        override fun finish() = Unit
    }

    @Test
    fun aQuestionInAChainedVoiceChatIsReadAloudAndTheAnswerSaidBackIsSent() = runTest {
        val recorder = Saying("Tidy the repo", "the second one")
        val spoken = mutableListOf<String>()
        val (socket, voice) = chainedTurn(recorder, spoken)
        socket.push("""{"jsonrpc":"2.0","id":"srq-2","method":"clarify","params":{"session_id":"rt9","question":"Which folder?","choices":["src","build"]}}""")

        val answer = socket.answers.first { it.isNotEmpty() }.single()
        assertEquals(listOf("Which folder? Say one. 1: src. 2: build. Or say something else."), spoken)
        assertEquals("srq-2", answer["id"]!!.jsonPrimitive.content)
        assertEquals("build", answer["result"]!!.jsonObject["answer"]!!.jsonPrimitive.content)
        // Answering isn't a new prompt.
        assertEquals(1, socket.submits.value.size)

        socket.event("message.complete", """{"text":"Tidied build.","status":"complete"}""")
        voice.chat.first { it.phase == VoicePhase.Listening && spoken.size == 2 }
        assertEquals("Tidied build.", spoken.last())
        voice.stopChat()
    }

    @Test
    @JvmOnly
    fun aYesSaidOnceThePhoneLockedIsntTaken() = runTest {
        var locked = false
        lateinit var recorder: Saying
        // The phone locks while the answer is said.
        recorder = Saying("Tidy the repo", "yes", onRecord = { if (recorder.left.size == 1) locked = true })
        val spoken = mutableListOf<String>()
        val (socket, voice) = chainedTurn(recorder, spoken) { locked }
        socket.push("""{"jsonrpc":"2.0","id":"srq-1","method":"approval","params":{"session_id":"rt9","command":"rm -rf build","choices":["once","deny"]}}""")

        voice.chat.first { spoken.any { it.contains("Unlock the phone") } }
        assertTrue(socket.answers.value.isEmpty())
        voice.stopChat()
    }

    /** A chained voice chat whose first request, said aloud, is a turn now running. */
    private suspend fun TestScope.chainedTurn(
        recorder: Saying,
        spoken: MutableList<String>,
        lock: DeviceLock = DeviceLock.None,
    ): Pair<Socket, VoiceController> {
        val client = createHttpClient(
            MockEngine { request ->
                when (request.url.encodedPath) {
                    "/api/auth/ws-ticket" -> respond("""{"ticket":"T","ttl_seconds":30}""", HttpStatusCode.OK, json)
                    "/api/audio/voice-live/status" -> respond("""{"ok":true,"mode":"chained","available":false}""", HttpStatusCode.OK, json)
                    "/api/audio/transcribe" -> respond("""{"transcript":"${recorder.left.removeFirst()}"}""", HttpStatusCode.OK, json)
                    "/api/audio/speak" -> {
                        spoken += Json.parseToJsonElement(request.body.toByteArray().decodeToString()).jsonObject["text"]!!.jsonPrimitive.content
                        respond("""{"data_url":"data:audio/mpeg;base64,AAAA"}""", HttpStatusCode.OK, json)
                    }
                    else -> respond("""{"ok":true}""", HttpStatusCode.OK, json)
                }
            },
            PersistentCookiesStorage(InMemoryKeyValueStore()),
        )
        val socket = Socket()
        val connection = GatewayConnection(AuthApi(client, PersistentCookiesStorage(InMemoryKeyValueStore())), { _, _ -> socket }, backgroundScope)
        connection.start(gateway)
        connection.state.first { it is ConnectionState.Connected }
        val session = ChatSession(gateway, null, null, connection, SessionsApi(client), backgroundScope)
        session.start()
        val voice = VoiceController(AudioApi(client), recorder, Silent, backgroundScope, backgroundScope, deviceLock = lock) { FakeCall() }
        voice.startChat(session, gateway, null)

        socket.submits.first { it.size == 1 }
        socket.event("message.start")
        session.state.first { it.running }
        return socket to voice
    }

    private data class Queued(val socket: Socket, val session: ChatSession, val call: FakeCall, val voice: VoiceController) {
        fun toD2() = call.sent.value.filter { it["delegation_id"]?.jsonPrimitive?.contentOrNull == "d2" }
    }

    /** A call where request d2 is queued behind d1's turn, which ignored the stop. */
    private suspend fun TestScope.queuedBehindATurn(): Queued {
        val client = http("gpt-live", mutableListOf())
        val socket = Socket()
        val connection = GatewayConnection(AuthApi(client, PersistentCookiesStorage(InMemoryKeyValueStore())), { _, _ -> socket }, backgroundScope)
        connection.start(gateway)
        connection.state.first { it is ConnectionState.Connected }
        val session = ChatSession(gateway, null, null, connection, SessionsApi(client), backgroundScope)
        session.start()
        val call = FakeCall()
        val voice = VoiceController(AudioApi(client), NoRecorder, Silent, backgroundScope, backgroundScope) { call }
        voice.startChat(session, gateway, null)
        voice.chat.first { it.live && it.phase == VoicePhase.Listening }

        call.receive("""{"type":"session.input_transcript.delta","delta":"Check the logs","start_ms":0,"end_ms":900}""")
        call.receive("""{"type":"session.delegation.created","delegation":{"id":"d1"}}""")
        socket.submits.first { it.size == 1 }
        socket.event("message.start")
        socket.event("message.delta", """{"text":"Reading the old logs"}""")
        session.state.first { it.running }

        call.receive("""{"type":"session.input_transcript.delta","delta":"Actually check disk space","start_ms":2000,"end_ms":3000}""")
        call.receive("""{"type":"session.delegation.created","delegation":{"id":"d2"}}""")
        socket.submits.first { it.size == 2 }
        session.state.first { state -> state.messages.any { it is ChatMessage.User && it.queued } }
        return Queued(socket, session, call, voice)
    }

    @Test
    fun aRequestQueuedBehindATurnThatWontStopIsAnsweredByItsOwnTurn() = runTest {
        val queued = queuedBehindATurn()
        val (socket, session, call, voice) = queued

        // The old turn ends; it isn't d2's answer, and d2 doesn't give up on it.
        socket.event("message.complete", """{"text":"Reading the old logs. Nothing new.","status":"complete"}""")
        session.state.first { !it.running }
        assertTrue(queued.toD2().isEmpty())

        socket.event("message.start")
        socket.event("message.complete", """{"text":"The disk is 40% full.","status":"complete"}""")
        call.sent.first { queued.toD2().isNotEmpty() }
        assertEquals(listOf("session.commentary.append"), queued.toD2().map { it["type"]!!.jsonPrimitive.content })
        assertEquals("The disk is 40% full.", queued.toD2().single()["content"]!!.jsonPrimitive.content)
        voice.stopChat()
    }

    @Test
    fun aQueuedRequestDroppedByAStopSaysSoInsteadOfFinished() = runTest {
        val queued = queuedBehindATurn()
        // Stop in the chat drops the queue, then the old turn ends.
        queued.session.interrupt()
        queued.socket.event("message.complete", """{"text":"Reading the old logs.","status":"interrupted"}""")
        queued.call.sent.first { queued.toD2().isNotEmpty() }
        assertEquals(listOf("That request was dropped before Hermes ran it."), queued.toD2().map { it["content"]!!.jsonPrimitive.content })
        queued.voice.stopChat()
    }

    @Test
    fun saying_stop_hangsUpWithoutAskingHermes() = runTest {
        val client = http("gpt-live", mutableListOf())
        val connection = GatewayConnection(AuthApi(client, PersistentCookiesStorage(InMemoryKeyValueStore())), { _, _ -> Socket() }, backgroundScope)
        val session = ChatSession(gateway, null, null, connection, SessionsApi(client), backgroundScope)
        val call = FakeCall()
        val voice = VoiceController(AudioApi(client), NoRecorder, Silent, backgroundScope, backgroundScope) { call }

        voice.startChat(session, gateway, null)
        voice.chat.first { it.live && it.phase == VoicePhase.Listening }
        call.receive("""{"type":"session.input_transcript.delta","delta":"Okay, stop.","start_ms":0,"end_ms":700}""")

        // Ended by the person: no error.
        assertEquals(VoiceChatState(), voice.chat.first { it.phase == VoicePhase.Off })
        assertTrue(call.closed)
        assertEquals("session.close", call.sent.value.last()["type"]!!.jsonPrimitive.content)
        assertTrue(session.state.value.messages.isEmpty())
    }

    @Test
    @JvmOnly
    fun incomingCallEndsEvenIfTheVoiceNeverStarted() = runTest {
        val client = http("gpt-live", mutableListOf())
        val connection = GatewayConnection(AuthApi(client, PersistentCookiesStorage(InMemoryKeyValueStore())), { _, _ -> Socket() }, backgroundScope)
        val session = ChatSession(gateway, null, null, connection, SessionsApi(client), backgroundScope)
        val call = FakeCall()
        val conversation = LiveConversation(call, session, MutableStateFlow(VoiceChatState()), opener = "Build failed")
        call.receive("""{"type":"session.closed","reason":"failed"}""")

        val reason = withTimeoutOrNull(5_000) { conversation.run {} }
        assertTrue("failed" in reason.orEmpty(), "The incoming call did not finish with the close reason")
        assertTrue(call.said("session.commentary.append").isEmpty())
    }

    @Test
    @JvmOnly
    fun theVendorEndingTheCallSaysWhy() = runTest {
        val client = http("gpt-live", mutableListOf())
        val connection = GatewayConnection(AuthApi(client, PersistentCookiesStorage(InMemoryKeyValueStore())), { _, _ -> Socket() }, backgroundScope)
        val session = ChatSession(gateway, null, null, connection, SessionsApi(client), backgroundScope)
        val call = FakeCall()
        val voice = VoiceController(AudioApi(client), NoRecorder, Silent, backgroundScope, backgroundScope) { call }

        voice.startChat(session, gateway, null)
        voice.chat.first { it.live && it.phase == VoicePhase.Listening }
        call.receive("""{"type":"session.closed","reason":"idle_timeout","usage":{"seconds":61}}""")

        // The gateway's reason is passed on, in whatever words the app's language wraps it.
        val ended = voice.chat.first { it.phase == VoicePhase.Off }.error.orEmpty()
        assertTrue("idle_timeout" in ended, ended)
    }

    @Test
    @JvmOnly
    fun aRefusedCallSaysWhatTheVendorSaid() = runTest {
        // The gateway's 502 when OpenAI turns the session down, as a phone saw it.
        val body = """{"detail":"GPT-Live session creation failed (429): {\n    \"error\": {\n        \"message\": \"You have no credits remaining.\",\n        \"code\": \"credit_balance_exhausted\"\n    }\n}"}"""
        val client = createHttpClient(
            MockEngine { request ->
                when (request.url.encodedPath) {
                    "/api/audio/voice-live/status" -> respond("""{"ok":true,"mode":"gpt-live","available":true}""", HttpStatusCode.OK, json)
                    "/api/audio/voice-live/session" -> respond(body, HttpStatusCode.BadGateway, json)
                    else -> respond("""{"ok":true}""", HttpStatusCode.OK, json)
                }
            },
            PersistentCookiesStorage(InMemoryKeyValueStore()),
        )
        val connection = GatewayConnection(AuthApi(client, PersistentCookiesStorage(InMemoryKeyValueStore())), { _, _ -> Socket() }, backgroundScope)
        val session = ChatSession(gateway, null, null, connection, SessionsApi(client), backgroundScope)
        val call = FakeCall()
        val voice = VoiceController(AudioApi(client), NoRecorder, Silent, backgroundScope, backgroundScope) { call }

        voice.startChat(session, gateway, null)

        assertEquals(
            getString(Res.string.voice_error_live_vendor, "You have no credits remaining."),
            voice.chat.first { it.phase == VoicePhase.Off && it.error != null }.error,
        )
        assertTrue(call.closed)
    }

    @Test
    fun aProfileOnTheChainedModeKeepsDesktopsVoiceChat() = runTest {
        val client = http("chained", mutableListOf())
        val connection = GatewayConnection(AuthApi(client, PersistentCookiesStorage(InMemoryKeyValueStore())), { _, _ -> Socket() }, backgroundScope)
        val session = ChatSession(gateway, null, null, connection, SessionsApi(client), backgroundScope)
        var calls = 0
        val voice = VoiceController(AudioApi(client), NoRecorder, Silent, backgroundScope, backgroundScope) { calls++; FakeCall() }
        NoRecorder.recordings = 0

        voice.startChat(session, gateway, null)
        voice.chat.first { it.phase == VoicePhase.Listening && !it.live }
        voice.stopChat()

        assertEquals(0, calls)
    }

    private class Keeper(private val grants: Boolean) : VoiceKeepAlive {
        var holding = false
        var onEnd: (() -> Unit)? = null
        var onLost: (() -> Unit)? = null
        override fun hold(onEnd: () -> Unit, onLost: () -> Unit): Boolean {
            holding = grants
            this.onEnd = onEnd
            this.onLost = onLost
            return grants
        }

        override fun release() {
            holding = false
        }
    }

    @Test
    fun aHeldCallGoesOnOutOfSightAndItsNotificationEndsIt() = runTest {
        val client = http("gpt-live", mutableListOf())
        val connection = GatewayConnection(AuthApi(client, PersistentCookiesStorage(InMemoryKeyValueStore())), { _, _ -> Socket() }, backgroundScope)
        val session = ChatSession(gateway, null, null, connection, SessionsApi(client), backgroundScope)
        val call = FakeCall()
        val keeper = Keeper(grants = true)
        val voice = VoiceController(AudioApi(client), NoRecorder, Silent, backgroundScope, backgroundScope, keeper) { call }

        voice.startChat(session, gateway, null)
        voice.chat.first { it.live && it.phase == VoicePhase.Listening }
        assertTrue(keeper.holding)
        voice.onBackground()
        assertTrue(voice.chat.value.live && !call.closed)

        keeper.onEnd!!()
        assertEquals(VoiceChatState(), voice.chat.first { it.phase == VoicePhase.Off })
        assertTrue(call.closed)
        assertFalse(keeper.holding)
    }

    @Test
    fun endingWhileTheModeIsStillBeingCheckedClosesThePanel() = runTest {
        val statusAsked = CompletableDeferred<Unit>()
        val client = createHttpClient(
            MockEngine { request ->
                if (request.url.encodedPath == "/api/audio/voice-live/status") {
                    statusAsked.complete(Unit)
                    awaitCancellation()
                }
                respond("""{"ok":true}""", HttpStatusCode.OK, json)
            },
            PersistentCookiesStorage(InMemoryKeyValueStore()),
        )
        val connection = GatewayConnection(AuthApi(client, PersistentCookiesStorage(InMemoryKeyValueStore())), { _, _ -> Socket() }, backgroundScope)
        val session = ChatSession(gateway, null, null, connection, SessionsApi(client), backgroundScope)
        val keeper = Keeper(grants = true)
        val voice = VoiceController(AudioApi(client), NoRecorder, Silent, backgroundScope, backgroundScope, keeper) { FakeCall() }

        voice.startChat(session, gateway, null)
        statusAsked.await()
        voice.stopChat()
        assertEquals(VoiceChatState(), voice.chat.first { it.phase == VoicePhase.Off })
        assertFalse(keeper.holding)
    }

    @Test
    fun aHoldRefusedAfterTheAppWentAwayEndsTheCall() = runTest {
        val client = http("gpt-live", mutableListOf())
        val connection = GatewayConnection(AuthApi(client, PersistentCookiesStorage(InMemoryKeyValueStore())), { _, _ -> Socket() }, backgroundScope)
        val session = ChatSession(gateway, null, null, connection, SessionsApi(client), backgroundScope)
        val call = FakeCall()
        val keeper = Keeper(grants = true)
        val voice = VoiceController(AudioApi(client), NoRecorder, Silent, backgroundScope, backgroundScope, keeper) { call }

        voice.startChat(session, gateway, null)
        voice.chat.first { it.live && it.phase == VoicePhase.Listening }
        voice.onBackground()
        assertTrue(voice.chat.value.live)
        // Android refused the service only once it started.
        keeper.onLost!!()
        voice.chat.first { it.phase == VoicePhase.Off }
        assertTrue(call.closed)
    }

    @Test
    fun aCallThatCouldntBeHeldEndsWhenTheAppGoesAway() = runTest {
        val client = http("gpt-live", mutableListOf())
        val connection = GatewayConnection(AuthApi(client, PersistentCookiesStorage(InMemoryKeyValueStore())), { _, _ -> Socket() }, backgroundScope)
        val session = ChatSession(gateway, null, null, connection, SessionsApi(client), backgroundScope)
        val call = FakeCall()
        val voice = VoiceController(AudioApi(client), NoRecorder, Silent, backgroundScope, backgroundScope, Keeper(grants = false)) { call }

        voice.startChat(session, gateway, null)
        voice.chat.first { it.live && it.phase == VoicePhase.Listening }
        voice.onBackground()
        voice.chat.first { it.phase == VoicePhase.Off }
        assertTrue(call.closed)
    }
}
