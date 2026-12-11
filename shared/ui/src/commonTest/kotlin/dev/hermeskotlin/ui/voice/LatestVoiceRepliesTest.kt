package dev.hermeskotlin.ui.voice

import dev.hermeskotlin.core.auth.AuthApi
import dev.hermeskotlin.core.auth.AuthUser
import dev.hermeskotlin.core.auth.NativeSession
import dev.hermeskotlin.core.auth.NativeTokens
import dev.hermeskotlin.core.auth.PersistentCookiesStorage
import dev.hermeskotlin.core.bots.BotChats
import dev.hermeskotlin.core.bots.BotsApi
import dev.hermeskotlin.core.chat.ChatHost
import dev.hermeskotlin.core.chat.ChatSession
import dev.hermeskotlin.core.connection.ConnectionState
import dev.hermeskotlin.core.connection.GatewayConnection
import dev.hermeskotlin.core.gateway.GatewayRepository
import dev.hermeskotlin.core.gateway.GatewayUrl
import dev.hermeskotlin.core.gateway.SavedGateway
import dev.hermeskotlin.core.network.createHttpClient
import dev.hermeskotlin.core.profiles.ProfileStore
import dev.hermeskotlin.core.profiles.ProfilesApi
import dev.hermeskotlin.core.rpc.RpcTransport
import dev.hermeskotlin.core.sessions.SessionsApi
import dev.hermeskotlin.core.settings.SettingsStore
import dev.hermeskotlin.core.storage.InMemoryKeyValueStore
import dev.hermeskotlin.core.voice.AudioApi
import dev.hermeskotlin.core.voice.LiveCall
import dev.hermeskotlin.core.voice.ReadAloudControls
import dev.hermeskotlin.core.voice.ReadAloudKeepAlive
import dev.hermeskotlin.core.voice.Recording
import dev.hermeskotlin.core.voice.SpeechPlayer
import dev.hermeskotlin.core.voice.SpokenAudio
import dev.hermeskotlin.core.voice.VoiceActivity
import dev.hermeskotlin.core.voice.VoiceRecorder
import dev.hermeskotlin.core.wear.WatchLater
import dev.hermeskotlin.core.wear.WatchOutbox
import dev.hermeskotlin.core.wear.WatchRelay
import dev.hermeskotlin.wearlink.WatchAsk
import dev.hermeskotlin.wearlink.WearPaths
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockEngineConfig
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlin.coroutines.ContinuationInterceptor
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * The replies of the latest spoken request's chat read aloud, end to end on the real parts: the app's open chat
 * ([ChatHost], [ChatSession]'s own event intake on a gateway socket), the chat screen's voice ([VoiceController], its
 * voice chat and its live call), [LatestVoiceReplies], and the [VoiceController] it reads and calls with (Read aloud's
 * own path, [LiveConversation]). Only the edges are stand-ins: the socket and REST replies, the microphone, the player,
 * the platform's hold on Read aloud, the live call's transport, and the watch's side ([WatchLater]).
 *
 * "Remind me in 15 minutes" is answered "Set."; a later reply in that chat, sharing no request, job or tool identity
 * with it, is read once: a turn the gateway starts itself, or a scheduled job's result written into the chat as a note.
 * The reader's own voice is never told the app is out of sight: a reading or call it starts goes on as the platform
 * lets the process run, which is what out of view or the screen off comes to here.
 */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class, ExperimentalEncodingApi::class)
class LatestVoiceRepliesTest {
    private val url = GatewayUrl.parse("https://hermes.example.ts.net")

    /** The gateway's socket: attaches the chat, takes prompts, and sends what a test tells it to. */
    private class Socket(private val authority: Boolean) : RpcTransport {
        private val inbound = Channel<String>(Channel.UNLIMITED).apply {
            trySend("""{"jsonrpc":"2.0","method":"event","params":{"type":"gateway.ready","payload":${if (authority) """{"session_authority":true}""" else "{}"}}}""")
        }
        val submits = MutableStateFlow(0)
        var submitReplyGate: CompletableDeferred<Unit>? = null
        override val incoming: Flow<String> = inbound.receiveAsFlow()

        override suspend fun send(text: String) {
            val message = Json.parseToJsonElement(text).jsonObject
            val id = message["id"] ?: return
            val result = when (message["method"]?.jsonPrimitive?.contentOrNull ?: return) {
                "session.resume" -> {
                    val stored = message["params"]?.jsonObject?.get("session_id")?.jsonPrimitive?.contentOrNull
                    """{"session_id":"${if (stored == "stored-b") "rtb" else "rt9"}","running":false,"execution_generation":1}"""
                }
                "prompt.submit" -> {
                    submits.update { it + 1 }
                    submitReplyGate?.await()
                    if (authority) """{"admission_id":"own${submits.value}","status":"queued","authority_epoch":1}""" else """{"status":"streaming"}"""
                }
                else -> "{}"
            }
            inbound.trySend("""{"jsonrpc":"2.0","id":$id,"result":$result}""")
        }

        override suspend fun close(code: Short, reason: String) = Unit

        /** A frame of the chat's turn; [admission] stamps it as the session authority does. */
        fun event(type: String, payload: String = "{}", admission: String? = null, session: String = "rt9") {
            val stamp = admission?.let { ""","admission_id":"$it","authority_epoch":1,"execution_generation":2""" }.orEmpty()
            inbound.trySend("""{"jsonrpc":"2.0","method":"event","params":{"type":"$type","session_id":"$session"$stamp,"payload":$payload}}""")
        }

        fun clarify(admission: String? = null) {
            if (admission == null) {
                inbound.trySend("""{"jsonrpc":"2.0","id":"srq-1","method":"clarify","params":{"session_id":"rt9","question":"When should I remind you?"}}""")
            } else {
                event("clarify.request", """{"prompt_id":"srq-1","question":"When should I remind you?","execution_generation":2}""", admission)
            }
        }

        /** A turn the gateway starts in the chat on its own (a background process finishing), ending in [text]. */
        fun gatewayTurn(text: String, admission: String? = null, session: String = "rt9") {
            event("message.start", """{"display_kind":"process_complete","display_text":"Process finished","text":"(internal)"}""", admission, session)
            event("message.complete", """{"text":${JsonPrimitive(text)},"status":"complete"}""", admission, session)
        }

        /** A turn that ends without a word, as the one a scheduled job's note is written under does. */
        fun wordlessTurn(admission: String? = null) {
            event("message.start", admission = admission)
            event("message.complete", """{"text":"","status":"complete"}""", admission)
        }

        /** This app's own prompt's turn, or another device's (there is no own prompt waiting), answered [text]. */
        fun turn(text: String) {
            event("message.start")
            event("message.complete", """{"text":${JsonPrimitive(text)},"status":"complete"}""")
        }
    }

    /** The gateway over REST, answering on the test's own dispatcher; [said] is every text its voice was asked for. */
    private class Rest(scope: TestScope) {
        var history = rows()
        /** The profile's voice chat mode, as `/api/audio/voice-live/status` says. */
        var liveMode = "chained"
        /** While set, the gateway's voice waits for it before it answers. */
        var speakGate: CompletableDeferred<Unit>? = null
        val said = mutableListOf<String>()
        private val json = headersOf(HttpHeaders.ContentType, "application/json")
        val client = createHttpClient(
            MockEngine(
                MockEngineConfig().apply {
                    dispatcher = scope.coroutineContext[ContinuationInterceptor] as CoroutineDispatcher
                    addHandler { request ->
                        val path = request.url.encodedPath
                        when {
                            path == "/api/auth/ws-ticket" -> respond("""{"ticket":"T","ttl_seconds":30}""", HttpStatusCode.OK, json)
                            // No talking over the voice: the chat's microphone opens only for its requests.
                            path == "/api/config" -> respond("""{"voice":{"barge_in":false}}""", HttpStatusCode.OK, json)
                            path == "/api/audio/transcribe" -> respond("""{"ok":true,"transcript":"Remind me in 15 minutes"}""", HttpStatusCode.OK, json)
                            path == "/api/audio/voice-live/status" -> respond("""{"ok":true,"mode":"$liveMode","available":true}""", HttpStatusCode.OK, json)
                            path == "/api/audio/voice-live/session" ->
                                respond("""{"ok":true,"session":{"id":"live-1"},"transport":{"type":"webrtc","sdp":"v=0 answer\r\n"}}""", HttpStatusCode.OK, json)
                            path == "/api/audio/speak" -> {
                                speakGate?.await()
                                val text = Json.parseToJsonElement(request.body.toByteArray().decodeToString()).jsonObject.getValue("text").jsonPrimitive.content
                                said += text
                                respond("""{"data_url":"data:audio/mpeg;base64,${Base64.encode(text.encodeToByteArray())}","mime_type":"audio/mpeg"}""", HttpStatusCode.OK, json)
                            }
                            path.startsWith("/api/sessions/") -> respond(history, HttpStatusCode.OK, json)
                            else -> respond("""{"ok":true}""", HttpStatusCode.OK, json)
                        }
                    }
                },
            ),
            PersistentCookiesStorage(InMemoryKeyValueStore()),
        )
    }

    /** Hears one request each time it's told [say], and listens on in silence otherwise. */
    private class Microphone : VoiceRecorder {
        private val said = Channel<Unit>(Channel.UNLIMITED)

        fun say() {
            said.trySend(Unit)
        }

        override suspend fun record(activity: VoiceActivity, onLevel: (Float) -> Unit, onSpeech: () -> Unit): Recording {
            said.receive()
            onLevel(0.5f)
            onSpeech()
            return Recording(byteArrayOf(1, 2, 3), "audio/wav", heardSpeech = true)
        }

        override fun finish() = Unit
    }

    /** Plays each clip at once, or until [letGo] while [holds]; [started] is what began to sound, [cut] what was stopped. */
    private class Player(var holds: Boolean = false) : SpeechPlayer {
        val started = MutableStateFlow<List<String>>(emptyList())
        var cut = 0
        private var gate = CompletableDeferred<Unit>()

        fun letGo() {
            gate.complete(Unit)
            gate = CompletableDeferred()
        }

        override suspend fun play(audio: SpokenAudio) {
            started.update { it + audio.bytes.decodeToString() }
            try {
                if (holds) gate.await()
            } catch (e: CancellationException) {
                cut++
                throw e
            }
        }
    }

    /** The platform's hold on Read aloud (Android's media playback service): [grants] says whether it takes it. */
    private class Keeper(var grants: Boolean = true) : ReadAloudKeepAlive {
        var held = false
        var asked = 0
        var onLost: (() -> Unit)? = null

        override fun hold(controls: ReadAloudControls, onLost: () -> Unit): Boolean {
            asked++
            this.onLost = onLost
            held = grants
            return grants
        }

        override fun paused(paused: Boolean) = Unit

        override fun release() {
            held = false
        }
    }

    /** A GPT-Live call's transport: what the app sends the voice, and what the test has the voice send back. */
    private class Call : LiveCall {
        private val incoming = Channel<String>(Channel.UNLIMITED)
        override val events: ReceiveChannel<String> = incoming
        val sent = MutableStateFlow<List<JsonObject>>(emptyList())
        var closed = false
        /** Its channel closed under it: nothing sent goes. */
        var refuses = false
        /** How much more it takes to say aside before its channel closes under it. */
        var asides = Int.MAX_VALUE

        override suspend fun connect(answer: suspend (offerSdp: String) -> String) {
            answer("v=0 offer\r\n")
        }

        override fun send(event: String): Boolean {
            if (refuses) return false
            val sending = Json.parseToJsonElement(event).jsonObject
            if (sending["type"]?.jsonPrimitive?.contentOrNull == "session.commentary.append" && asides-- <= 0) {
                refuses = true
                return false
            }
            sent.update { it + sending }
            return true
        }

        override fun speaking() = false
        override fun micLevel() = 0f
        override fun setMuted(muted: Boolean) = Unit

        override fun close() {
            closed = true
            incoming.close()
        }

        fun receive(event: String) {
            incoming.trySend(event)
        }

        /** What the voice was told to say aside from any request. */
        fun told(): List<String> = sent.value.filter { it["type"]?.jsonPrimitive?.contentOrNull == "session.commentary.append" }
            .map { it["content"]!!.jsonPrimitive.content }
    }

    /** The watch's side: its chat, whether its own ask or call goes on, and what was told to it. */
    private class Watch : WatchLater {
        override val session = MutableStateFlow<ChatSession?>(null)
        override val busy = MutableStateFlow(false)
        val told = MutableStateFlow<List<String>>(emptyList())
        /** The calls asked of the watch, as "node chat". */
        val calls = MutableStateFlow<List<String>>(emptyList())

        /** How many times what the watches were told and haven't begun to say was hushed. */
        val hushes = MutableStateFlow(0)
        /** Text that comes while a reply is on its way to the watch: checked before it goes, as the relay does. */
        var beforeSend: () -> Unit = {}

        override suspend fun tellLater(node: String, chatId: String?, text: String, gateway: GatewayUrl, profile: String?, wanted: () -> Boolean): Boolean {
            beforeSend()
            if (!wanted()) return false
            told.update { it + "$node $chatId $text" }
            return true
        }

        override fun hushLater() {
            hushes.update { it + 1 }
        }

        override suspend fun callForLater(node: String, chatId: String, title: String?, gateway: GatewayUrl, profile: String?): Boolean {
            calls.update { it + "$node $chatId" }
            return true
        }
    }

    private class Rig(
        val host: ChatHost,
        val chat: ChatSession,
        val socket: Socket,
        val rest: Rest,
        /** The chat screen's voice: its voice chat or live call sends the spoken requests. */
        val chatVoice: VoiceController,
        val microphone: Microphone,
        val chatPlayer: Player,
        val screenCalls: MutableStateFlow<List<Call>>,
        val reader: LatestVoiceReplies,
        /** The reader's own voice, to see what it's reading or calling. */
        val readerVoice: VoiceController,
        val readerPlayer: Player,
        val readerCalls: MutableStateFlow<List<Call>>,
        val keeper: Keeper,
        val connection: GatewayConnection,
        val watch: Watch,
        val relay: WatchRelay?,
        val watchPlayer: Player,
        /** Sessions the reader opened itself to follow its chat. */
        val reopened: MutableList<ChatSession>,
    )

    /** The gateway's account; null: it can't say. */
    private var account: String? = "basic\u0000user-a"
    /** While set, the gateway's answer to who is signed in waits for it. */
    private var accountGate: CompletableDeferred<Unit>? = null

    /** The gateway can't tell the account just now (out of reach). */
    private var accountUnknown = false
    private val enabled = MutableStateFlow(true)
    private val outcomes = MutableStateFlow<List<LatestVoiceReplies.Outcome>>(emptyList())

    private suspend fun TestScope.rig(
        authority: Boolean = false, history: String = rows(), live: Boolean = false, watchAsk: Boolean = false,
    ): Rig {
        val rest = Rest(this).also {
            it.history = history
            if (live) it.liveMode = "gpt-live"
        }
        val socket = Socket(authority)
        val store = InMemoryKeyValueStore()
        val tokens = NativeTokens(store)
        if (watchAsk) tokens.set(url, NativeSession("test-access", "test-refresh"))
        val auth = AuthApi(rest.client, PersistentCookiesStorage(store), tokens)
        val connection = GatewayConnection(auth, { _, _ -> socket }, backgroundScope)
        connection.start(url)
        connection.state.first { it is ConnectionState.Connected }
        val sessions = SessionsApi(rest.client)
        val host = ChatHost(connection, sessions, backgroundScope)
        val chat = host.open(url, "stored-9", "Chat")
        chat.state.first { it.runtimeSessionId == "rt9" && it.historyLoaded }
        val audio = AudioApi(rest.client)
        val keeper = Keeper()
        val readerPlayer = Player()
        val readerCalls = MutableStateFlow<List<Call>>(emptyList())
        val readerVoice = VoiceController(audio, Microphone(), readerPlayer, backgroundScope, backgroundScope, readAloudKeepAlive = keeper) {
            Call().also { call -> readerCalls.update { it + call } }
        }
        val watch = Watch()
        val watchPlayer = Player()
        var relay: WatchRelay? = null
        val reopened = mutableListOf<ChatSession>()
        val reader = LatestVoiceReplies(
            readerVoice, backgroundScope, enabled,
            account = { accountGate?.await(); if (accountUnknown) error("The gateway is out of reach"); account },
            talksLive = { _, _ -> rest.liveMode == "gpt-live" },
            watch = { relay?.laterReplies ?: watch },
            host = host,
            reopen = { gateway, storedId, profile ->
                if (gateway != url) {
                    null
                } else {
                    val own = ChatSession(gateway, storedId, null, connection, sessions, backgroundScope, profile, ownerVersion = host.ownerVersion.value)
                    own.start()
                    reopened += own
                    LatestVoiceReplies.OwnChat(own) { own.stop() }
                }
            },
            onOutcome = { outcomes.update { all -> all + it } },
        )
        if (watchAsk) {
            val gateways = GatewayRepository(store).apply { save(SavedGateway(url.value)) }
            val bots = BotsApi(connection)
            val outbox = object : WatchOutbox {
                override suspend fun send(node: String, path: String, data: ByteArray) = true

                override suspend fun stream(node: String, path: String, data: ByteArray): Boolean {
                    val clip = WearPaths.parseSpeech(path) ?: return false
                    watchPlayer.play(SpokenAudio(data, clip.mimeType))
                    return true
                }
            }
            relay = WatchRelay(
                gateways, auth, ProfileStore(store), connection, sessions, audio, host, backgroundScope,
                outbox, bots, BotChats(bots), SettingsStore(store, backgroundScope), ProfilesApi(rest.client),
                latestInput = reader,
            )
        }
        val microphone = Microphone()
        val chatPlayer = Player()
        val screenCalls = MutableStateFlow<List<Call>>(emptyList())
        val chatVoice = VoiceController(audio, microphone, chatPlayer, backgroundScope, backgroundScope, latestInput = reader) {
            Call().also { call -> screenCalls.update { it + call } }
        }
        return Rig(host, chat, socket, rest, chatVoice, microphone, chatPlayer, screenCalls, reader, readerVoice, readerPlayer,
            readerCalls, keeper, connection, watch, relay, watchPlayer, reopened)
    }

    private suspend fun TestScope.openChat(connection: GatewayConnection, rest: Rest, stored: String, runtime: String): ChatSession {
        val chat = ChatSession(url, stored, "Chat", connection, SessionsApi(rest.client), backgroundScope)
        chat.start()
        chat.state.first { it.runtimeSessionId == runtime && it.historyLoaded }
        return chat
    }

    /** One request spoken in the chat's voice chat (started if it isn't on) and answered [reply] aloud; the chat listens on. */
    private suspend fun TestScope.ask(r: Rig, reply: String = "Set.") {
        val before = r.socket.submits.value
        val heard = r.chatPlayer.started.value.size
        if (r.chatVoice.chat.value.phase == VoicePhase.Off) r.chatVoice.startChat(r.chat, url, null)
        r.microphone.say()
        r.socket.submits.first { it == before + 1 }
        r.socket.turn(reply)
        r.chatPlayer.started.first { it.size == heard + 1 }
        assertEquals(reply, r.chatPlayer.started.value.last())
        r.chatVoice.chat.first { it.phase == VoicePhase.Listening }
        runCurrent()
    }

    /** [ask], then the voice chat is ended: nothing has the microphone or the speaker. */
    private suspend fun TestScope.askAndHangUp(r: Rig, reply: String = "Set.") {
        ask(r, reply)
        r.chatVoice.stopChat()
        r.chatVoice.chat.first { it.phase == VoicePhase.Off }
        runCurrent()
        assertSame(r.chat, r.reader.armedChat)
    }

    private suspend fun TestScope.askAndHangUpUnarmed(r: Rig) {
        ask(r, "Noted.")
        r.chatVoice.stopChat()
        r.chatVoice.chat.first { it.phase == VoicePhase.Off }
        runCurrent()
        assertNull(r.reader.armedChat)
    }

    private suspend fun outcome(n: Int): List<LatestVoiceReplies.Outcome> = outcomes.first { it.size >= n }

    private suspend fun TestScope.settled(chat: ChatSession) {
        chat.state.first { !it.running }
        runCurrent()
    }

    @Test
    fun aLaterReplyAndAScheduledNoticeEachStartOneReadingOfTheirOwn() = runTest {
        val r = rig()
        askAndHangUp(r)
        r.readerPlayer.holds = true

        r.socket.gatewayTurn("15 minutes have passed.")
        r.readerPlayer.started.first { it == listOf("15 minutes have passed.") }
        // Its own reading, by its own identity, held up the way Read aloud is.
        assertEquals("legacy:rt9:1", r.readerVoice.reading.value.key)
        assertTrue(r.keeper.held)
        r.readerPlayer.letGo()
        assertEquals(listOf(LatestVoiceReplies.Outcome.Read), outcome(1))
        assertFalse(r.keeper.held)

        // A scheduled job's result, written into the chat as a note under a turn that says nothing.
        r.rest.history = rows(note(9, "The backup finished."))
        r.socket.wordlessTurn()
        r.readerPlayer.started.first { it.size == 2 }
        assertEquals("note:stored-9:9", r.readerVoice.reading.value.key)
        r.readerPlayer.letGo()
        assertEquals(listOf(LatestVoiceReplies.Outcome.Read, LatestVoiceReplies.Outcome.Read), outcome(2))

        // Each once, each asked of the gateway's voice (the chat's own "Set." was the voice chat's), and nothing else spoke.
        assertEquals(listOf("15 minutes have passed.", "The backup finished."), r.readerPlayer.started.value)
        assertEquals(listOf("Set.", "15 minutes have passed.", "The backup finished."), r.rest.said)
        assertEquals(listOf("Set."), r.chatPlayer.started.value)
        assertEquals(2, r.keeper.asked)
        assertSame(r.chat, r.reader.armedChat)
    }

    @Test
    fun withTheMediaServiceRefusedOrLostTheReadingStillStartsAndPlaysOn() = runTest {
        // Out of sight or with the screen off, Android may refuse to start the media playback service, or take it back:
        // the reading starts and plays on all the same, while the process runs (the connection's service keeps it up).
        val r = rig()
        askAndHangUp(r)
        r.keeper.grants = false
        r.readerPlayer.holds = true
        r.socket.gatewayTurn("15 minutes have passed.")
        r.readerPlayer.started.first { it == listOf("15 minutes have passed.") }
        assertFalse(r.keeper.held)
        r.readerPlayer.letGo()
        assertEquals(listOf(LatestVoiceReplies.Outcome.Read), outcome(1))

        // Taken at first and refused a moment later, as a service that can't go into the foreground is: it plays on.
        r.keeper.grants = true
        r.socket.gatewayTurn("The build finished.")
        r.readerPlayer.started.first { it.size == 2 }
        r.keeper.onLost!!.invoke()
        runCurrent()
        assertEquals(0, r.readerPlayer.cut)
        assertEquals("legacy:rt9:2", r.readerVoice.reading.value.key)
        r.readerPlayer.letGo()
        assertEquals(listOf(LatestVoiceReplies.Outcome.Read, LatestVoiceReplies.Outcome.Read), outcome(2))
    }

    @Test
    fun aFrameSentAgainARowAlreadyThereOrAnEndWithoutItsStartStartsNothing() = runTest {
        // The chat already holds an earlier job's note when it's opened: history, never read.
        val r = rig(authority = true, history = rows(note(5, "An earlier reminder.")))
        r.reader.voiceSent(r.reader.voiceInput(), r.chat, url, null)
        runCurrent()
        assertSame(r.chat, r.reader.armedChat)

        r.socket.gatewayTurn("15 minutes have passed.", admission = "bg1")
        assertEquals(listOf(LatestVoiceReplies.Outcome.Read), outcome(1))
        // The same turn's frames again, start and end: its identity was read already.
        r.socket.gatewayTurn("15 minutes have passed.", admission = "bg1")
        settled(r.chat)
        assertEquals(listOf("15 minutes have passed."), r.readerPlayer.started.value)
        assertEquals(listOf(LatestVoiceReplies.Outcome.Read), outcomes.value)

        // The new note is read by its own row; the one that was there, and the same one seen again, are not.
        r.rest.history = rows(note(5, "An earlier reminder."), note(9, "The backup finished."))
        r.socket.wordlessTurn(admission = "cron1")
        assertEquals(listOf(LatestVoiceReplies.Outcome.Read, LatestVoiceReplies.Outcome.Read), outcome(2))
        assertEquals(listOf("15 minutes have passed.", "The backup finished."), r.readerPlayer.started.value)

        // Only an end, of a turn whose start this socket never saw: nothing is read for it.
        r.socket.event("message.complete", """{"text":"An old reply.","status":"complete"}""", admission = "earlier")
        settled(r.chat)
        assertEquals(listOf("15 minutes have passed.", "The backup finished."), r.rest.said)
        assertEquals(2, outcomes.value.size)
    }

    @Test
    fun theReplyToTheSpokenRequestIsTheVoiceChatsOwnAndIsReadOnceWhenTheChatEndedBeforeIt() = runTest {
        val r = rig()
        // The voice chat reads its own reply: nothing more of it here.
        ask(r)
        assertSame(r.chat, r.reader.armedChat)
        assertTrue(outcomes.value.isEmpty())
        assertTrue(r.readerPlayer.started.value.isEmpty())

        // Another request, and the voice chat is ended before its reply comes: the reply is read once, here.
        val before = r.socket.submits.value
        r.microphone.say()
        r.socket.submits.first { it == before + 1 }
        runCurrent()
        r.chatVoice.stopChat()
        r.chatVoice.chat.first { it.phase == VoicePhase.Off }
        runCurrent()
        // The watch joined the same chat without taking the phone's request.
        r.watch.session.value = r.chat
        r.watch.busy.value = true
        val held = Any()
        val call = LiveConversation(Call(), r.chat, MutableStateFlow(VoiceChatState(VoicePhase.Listening, live = true)))
        VoicedChats.on(held, r.chat, call, watch = "node-1")
        try {
            r.socket.turn("Done, it's set for 3 pm.")
            r.readerPlayer.started.first { it == listOf("Done, it's set for 3 pm.") }
            assertEquals(listOf(LatestVoiceReplies.Outcome.Read), outcome(1))
            assertEquals(listOf("Set."), r.chatPlayer.started.value)
            assertEquals(listOf("Set.", "Done, it's set for 3 pm."), r.rest.said)
            assertTrue(r.watch.told.value.isEmpty())
        } finally {
            VoicedChats.off(held)
        }
    }

    @Test
    fun thePhoneReadsItsOwnFinalOnceAfterHangupWhileTheWatchListsChats() = runTest {
        val r = rig()
        r.chatVoice.startChat(r.chat, url, null)
        r.microphone.say()
        r.socket.submits.first { it == 1 }
        runCurrent()
        assertSame(r.chat, r.reader.armedChat)

        r.chatVoice.stopChat()
        r.chatVoice.chat.first { it.phase == VoicePhase.Off }
        runCurrent()
        r.watch.session.value = r.chat
        r.watch.busy.value = true

        r.socket.turn("Done, it's set for 3 pm.")
        settled(r.chat)
        assertEquals(listOf(LatestVoiceReplies.Outcome.Read), outcomes.value)
        assertEquals(listOf("Done, it's set for 3 pm."), r.readerPlayer.started.value)
        assertEquals(listOf("Done, it's set for 3 pm."), r.rest.said)
    }

    @Test
    fun thePhoneVoiceReadsItsOwnFinalEvenWhenItArrivesBeforeTheSubmitReceipt() = runTest {
        val r = rig(authority = true)
        r.reader.voiceSent(r.reader.voiceInput(), r.chat, url, null)
        val receipt = CompletableDeferred<Unit>()
        r.socket.submitReplyGate = receipt
        r.chatVoice.startChat(r.chat, url, null)
        r.microphone.say()
        r.socket.submits.first { it == 1 }
        r.socket.event("message.start", admission = "own1")
        r.chat.state.first { it.running }
        r.socket.event("message.complete", """{"text":"Set.","status":"complete"}""", admission = "own1")
        settled(r.chat)
        assertEquals(VoicePhase.Thinking, r.chatVoice.chat.value.phase)

        receipt.complete(Unit)
        r.chatPlayer.started.first { it == listOf("Set.") }
        r.chatVoice.chat.first { it.phase == VoicePhase.Listening }
        r.chatVoice.stopChat()
        r.chatVoice.chat.first { it.phase == VoicePhase.Off }
        advanceTimeBy(1_000)
        runCurrent()
        assertEquals(listOf("Set."), r.rest.said)
        assertTrue(r.readerPlayer.started.value.isEmpty())
        assertTrue(outcomes.value.isEmpty())
    }

    @Test
    fun aSpokenClarificationArmsTheForeignTurnAndItsFinalIsReadOnceAfterHangup() = runTest {
        val r = rig()
        r.socket.event("message.start")
        r.chat.state.first { it.running }
        r.socket.clarify()
        r.chat.state.first { it.inputRequests.isNotEmpty() }
        r.chatVoice.startChat(r.chat, url, null)
        r.chatPlayer.started.first { it == listOf("When should I remind you?") }
        r.microphone.say()
        r.chat.state.first { it.inputRequests.isEmpty() }
        runCurrent()
        assertSame(r.chat, r.reader.armedChat)
        assertEquals(0, r.socket.submits.value)

        r.chatVoice.stopChat()
        r.chatVoice.chat.first { it.phase == VoicePhase.Off }
        runCurrent()
        r.socket.event("message.complete", """{"text":"Set for 3:15.","status":"complete"}""")
        r.readerPlayer.started.first { it.isNotEmpty() }
        assertEquals(listOf(LatestVoiceReplies.Outcome.Read), outcome(1))
        assertEquals(listOf("Set for 3:15."), r.readerPlayer.started.value)
        assertSame(r.chat, r.reader.armedChat)
    }

    @Test
    fun aWatchAskKeepsItsFinalWhileThePhoneVoiceChatStaysOpenAfterClarifying() = runTest {
        val r = rig(watchAsk = true)
        answerWatchAskInPhoneVoiceChat(r)

        r.socket.event("message.complete", """{"text":"$CLARIFIED_FINAL","status":"complete"}""")
        r.watchPlayer.started.first { it.isNotEmpty() }
        runCurrent()
        assertEquals(listOf(CLARIFIED_FINAL), r.watchPlayer.started.value)
        assertEquals(listOf("When should I remind you?"), r.chatPlayer.started.value)
        assertTrue(r.readerPlayer.started.value.isEmpty())
        assertEquals(VoicePhase.Listening, r.chatVoice.chat.value.phase)
        r.chatVoice.stopChat()
    }

    @Test
    fun aWatchAskKeepsItsFinalWhenThePhoneVoiceChatEndsAfterClarifying() = runTest {
        val r = rig(watchAsk = true)
        answerWatchAskInPhoneVoiceChat(r)
        r.chatVoice.stopChat()
        r.chatVoice.chat.first { it.phase == VoicePhase.Off }
        runCurrent()

        val phoneFinal = async(start = CoroutineStart.UNDISPATCHED) {
            r.chat.laterTurns.filterIsInstance<ChatSession.LaterTurn.Final>().first()
        }
        val outcomesBeforeFinal = outcomes.value
        assertEquals(listOf(LatestVoiceReplies.Outcome.Off), outcomesBeforeFinal)
        r.socket.event("message.complete", """{"text":"$CLARIFIED_FINAL","status":"complete"}""")
        r.watchPlayer.started.first { it.isNotEmpty() }
        runCurrent()
        assertEquals(listOf(CLARIFIED_FINAL), r.watchPlayer.started.value)
        assertEquals(listOf("When should I remind you?"), r.chatPlayer.started.value)
        assertTrue(r.readerPlayer.started.value.isEmpty())
        assertTrue(r.readerCalls.value.isEmpty())
        assertTrue(phoneFinal.await().voiceClaimed)
        assertEquals(outcomesBeforeFinal, outcomes.value)
        assertSame(r.chat, r.reader.armedChat)

        // The next request is spoken on the phone, and its final arrives after hanging up again.
        r.chatVoice.startChat(r.chat, url, null)
        r.microphone.say()
        r.socket.submits.first { it == 2 }
        runCurrent()
        r.chatVoice.stopChat()
        r.chatVoice.chat.first { it.phase == VoicePhase.Off }
        runCurrent()

        r.socket.turn("Tomorrow at 9.")
        outcome(2)
        runCurrent()
        assertEquals(listOf(LatestVoiceReplies.Outcome.Off, LatestVoiceReplies.Outcome.Read), outcomes.value)
        assertEquals(listOf("Tomorrow at 9."), r.readerPlayer.started.value)
    }

    private suspend fun TestScope.answerWatchAskInPhoneVoiceChat(r: Rig) {
        r.relay!!.ask("node-1", WatchAsk("ask-1", "Remind me in 15 minutes", "stored-9", speak = true))
        r.socket.submits.first { it == 1 }
        r.socket.event("message.start")
        r.socket.clarify()
        r.chat.state.first { it.inputRequests.isNotEmpty() }
        r.chatVoice.startChat(r.chat, url, null)
        r.chatPlayer.started.first { it == listOf("When should I remind you?") }
        r.microphone.say()
        r.chat.state.first { it.inputRequests.isEmpty() }
        runCurrent()
        assertSame(r.chat, r.reader.armedChat)
        assertEquals(1, r.socket.submits.value)
    }

    @Test
    fun aWatchCallKeepsItsFinalAfterThePhoneAnswersAndHangsUp() = runTest {
        val r = rig(live = true)
        withWatchCall(r) { watchCall, _ ->
            startWatchTurn(r, watchCall)
            val phoneCall = answerInPhoneCall(r)
            r.chatVoice.stopChat()
            r.chatVoice.chat.first { it.phase == VoicePhase.Off }
            runCurrent()

            r.socket.event("message.complete", """{"text":"$CLARIFIED_FINAL","status":"complete"}""")
            watchCall.sent.first { sent -> sent.any { it["content"]?.jsonPrimitive?.contentOrNull == CLARIFIED_FINAL } }
            runCurrent()
            // If the automatic reader opened a second call, let its voice receive the result as well.
            r.readerCalls.value.forEach { it.receive(LIVE_STARTED) }
            runCurrent()
            assertEquals(1, watchCall.told().count { it == CLARIFIED_FINAL })
            assertEquals(0, phoneCall.told().count { it.endsWith(CLARIFIED_FINAL) })
            assertEquals(0, r.readerCalls.value.sumOf { call -> call.told().count { it.endsWith(CLARIFIED_FINAL) } })
            assertTrue(r.readerCalls.value.isEmpty())
            assertTrue(r.readerPlayer.started.value.isEmpty())
            assertTrue(r.rest.said.isEmpty())
        }
    }

    @Test
    fun aPhoneCallThatOnlyAnswersTheClarificationLeavesTheFinalToTheWatchCall() = runTest {
        val r = rig(authority = true, live = true, history = rows("""{"id":1,"role":"user","content":"Remind me in 15 minutes"}"""))
        withWatchCall(r) { watchCall, _ ->
            startWatchTurn(r, watchCall, admission = "own1")
            val phoneCall = answerInPhoneCall(r, admission = "own1")

            r.socket.event("message.complete", """{"text":"$CLARIFIED_FINAL","status":"complete"}""", admission = "own1")
            watchCall.sent.first { sent -> sent.any { it["content"]?.jsonPrimitive?.contentOrNull == CLARIFIED_FINAL } }
            runCurrent()
            assertEquals(1, watchCall.told().count { it == CLARIFIED_FINAL })
            assertEquals(0, phoneCall.told().count { it.endsWith(CLARIFIED_FINAL) })
            assertTrue(r.readerCalls.value.isEmpty())
            assertTrue(r.readerPlayer.started.value.isEmpty())
            r.chatVoice.stopChat()
        }
    }

    @Test
    fun aWatchCallThatHangsUpLeavesTheClarifiedFinalToThePhoneCall() = runTest {
        val r = rig(live = true, history = rows("""{"id":1,"role":"user","content":"Remind me in 15 minutes"}"""))
        withWatchCall(r) { watchCall, hangUp ->
            startWatchTurn(r, watchCall)
            val phoneCall = answerInPhoneCall(r)
            hangUp()

            r.socket.event("message.complete", """{"text":"$CLARIFIED_FINAL","status":"complete"}""")
            phoneCall.sent.first { sent -> sent.any { it["content"]?.jsonPrimitive?.contentOrNull == CLARIFIED_FINAL } }
            runCurrent()
            assertEquals(1, phoneCall.told().count { it == CLARIFIED_FINAL })
            assertEquals(0, watchCall.told().count { it.endsWith(CLARIFIED_FINAL) })
            assertTrue(r.readerCalls.value.isEmpty())
            assertTrue(r.readerPlayer.started.value.isEmpty())
            assertTrue(r.rest.said.isEmpty())
            r.chatVoice.stopChat()
        }
    }

    @Test
    fun anIdleWatchCallLeavesTheClarifiedFinalForTheAutomaticPhoneCall() = runTest {
        val r = rig(live = true)
        withWatchCall(r) { watchCall, _ ->
            r.socket.event("message.start")
            r.chat.state.first { it.running }
            val phoneCall = answerInPhoneCall(r)
            r.chatVoice.stopChat()
            r.chatVoice.chat.first { it.phase == VoicePhase.Off }
            runCurrent()

            r.socket.event("message.complete", """{"text":"$CLARIFIED_FINAL","status":"complete"}""")
            val readerCall = r.readerCalls.first { it.isNotEmpty() }.single()
            readerCall.receive(LIVE_STARTED)
            assertEquals(listOf(LatestVoiceReplies.Outcome.Called), outcome(1))
            assertEquals(1, readerCall.told().count { it.endsWith(CLARIFIED_FINAL) })
            assertEquals(0, watchCall.told().count { it.endsWith(CLARIFIED_FINAL) })
            assertEquals(0, phoneCall.told().count { it.endsWith(CLARIFIED_FINAL) })
            assertTrue(r.rest.said.isEmpty())
        }
    }

    private suspend fun TestScope.withWatchCall(r: Rig, test: suspend (Call, suspend () -> Unit) -> Unit) {
        val watchChat = openChat(r.connection, r.rest, "stored-9", "rt9")
        val call = Call()
        val conversation = LiveConversation(call, watchChat, MutableStateFlow(VoiceChatState(VoicePhase.Connecting, live = true)))
        conversation.follow(SpokenInputs(r.reader, url, null, watch = "node-1"))
        r.watch.session.value = watchChat
        r.watch.busy.value = true
        VoicedChats.on(call, watchChat, conversation, watch = "node-1")
        val running = backgroundScope.launch { conversation.run { } }
        call.receive(LIVE_STARTED)
        val hangUp: suspend () -> Unit = {
            running.cancelAndJoin()
            VoicedChats.off(call)
            r.watch.busy.value = false
        }
        try {
            test(call, hangUp)
        } finally {
            hangUp()
        }
    }

    private suspend fun TestScope.startWatchTurn(r: Rig, call: Call, admission: String? = null) {
        call.receive("""{"type":"session.input_transcript.delta","delta":"Remind me in 15 minutes","start_ms":0,"end_ms":900}""")
        call.receive("""{"type":"session.delegation.created","delegation":{"id":"watch-turn"}}""")
        r.socket.submits.first { it == 1 }
        r.socket.event("message.start", admission = admission)
        r.chat.state.first { it.running }
        runCurrent()
    }

    private suspend fun TestScope.answerInPhoneCall(r: Rig, admission: String? = null): Call {
        r.socket.clarify(admission)
        r.chat.state.first { it.inputRequests.isNotEmpty() }
        r.chatVoice.startChat(r.chat, url, null)
        val call = r.screenCalls.first { it.isNotEmpty() }.single()
        call.receive(LIVE_STARTED)
        call.sent.first { sent -> sent.any { it["content"]?.jsonPrimitive?.contentOrNull?.contains("When should I remind you?") == true } }
        call.receive("""{"type":"session.output_transcript.delta","delta":"When should I remind you?","start_ms":1000,"end_ms":1700}""")
        call.receive("""{"type":"session.input_transcript.delta","delta":"At 3:15.","start_ms":2000,"end_ms":2600}""")
        call.receive("""{"type":"session.delegation.created","delegation":{"id":"phone-answer"}}""")
        r.chat.state.first { it.inputRequests.isEmpty() }
        runCurrent()
        assertSame(r.chat, r.reader.armedChat)
        return call
    }

    @Test
    fun textAnywhereKeepsNewRepliesQuietUntilTheNextSpokenRequestAndLeavesAReadingGoing() = runTest {
        val r = rig()
        askAndHangUp(r)
        r.readerPlayer.holds = true
        r.socket.gatewayTurn("15 minutes have passed.")
        r.readerPlayer.started.first { it.size == 1 }

        // Text sent (here, in another chat, or on the watch): what's going on plays on, with its own controls.
        r.reader.textInput()
        runCurrent()
        assertNull(r.reader.armedChat)
        assertEquals(0, r.readerPlayer.cut)
        assertEquals("legacy:rt9:1", r.readerVoice.reading.value.key)

        // What comes after the text is shown in the chat, never read.
        r.socket.gatewayTurn("The build finished.")
        settled(r.chat)
        r.readerPlayer.letGo()
        r.readerVoice.reading.first { it.key == null }
        runCurrent()
        assertEquals(listOf("15 minutes have passed."), r.readerPlayer.started.value)
        r.readerPlayer.holds = false

        // A request spoken again arms it again, for what comes after it.
        askAndHangUp(r, "Noted.")
        r.socket.gatewayTurn("Tests passed.")
        r.readerPlayer.started.first { it.size == 2 }
        assertEquals(listOf("15 minutes have passed.", "Tests passed."), r.readerPlayer.started.value)
    }

    @Test
    fun itWaitsForAReadingByHandAndStopsForTheMicrophone() = runTest {
        val r = rig()
        askAndHangUp(r)
        // A reply being read by hand has the speaker: the result waits, and doesn't cut it.
        r.chatPlayer.holds = true
        r.chatVoice.readAloud("r1", "By hand.", url, null)
        r.chatPlayer.started.first { it.last() == "By hand." }
        r.socket.gatewayTurn("15 minutes have passed.")
        settled(r.chat)
        assertTrue(r.readerPlayer.started.value.isEmpty())
        assertEquals(0, r.chatPlayer.cut)
        r.readerPlayer.holds = true
        r.chatPlayer.letGo()
        r.readerPlayer.started.first { it == listOf("15 minutes have passed.") }

        // Read aloud by hand takes the speaker from it, as from any other reading.
        r.chatPlayer.holds = false
        r.chatVoice.readAloud("r2", "By hand again.", url, null)
        outcome(1)
        assertEquals(1, r.readerPlayer.cut)
        r.chatVoice.reading.first { it.key == null }
        runCurrent()

        // Dictation takes the microphone, which would hear it.
        r.socket.gatewayTurn("The build finished.")
        r.readerPlayer.started.first { it.size == 2 }
        r.chatVoice.startDictation(url, null) { }
        outcome(2)
        assertEquals(2, r.readerPlayer.cut)
        r.chatVoice.cancelDictation()
    }

    @Test
    fun aResultThatCameDuringTheVoiceChatIsReadOnceItEndsEvenAfterAnotherRequestThere() = runTest {
        val r = rig()
        ask(r)
        // The voice chat is still on, listening: the result waits for it.
        r.socket.gatewayTurn("15 minutes have passed.")
        settled(r.chat)
        assertTrue(r.readerPlayer.started.value.isEmpty())
        // Another request in the same chat leaves it armed, and the result still due; its reply is the chat's.
        ask(r, "Noted.")
        assertTrue(r.readerPlayer.started.value.isEmpty())

        r.chatVoice.stopChat()
        r.readerPlayer.started.first { it == listOf("15 minutes have passed.") }
        assertEquals(listOf(LatestVoiceReplies.Outcome.Read), outcome(1))
    }

    @Test
    fun anotherAccountOrOneTheGatewayCantNameReadsNothingAndTheFirstComingBackDoesntResume() = runTest {
        val r = rig()
        askAndHangUp(r)
        // Signed in as someone else by the time the result comes.
        account = "basic\u0000user-b"
        r.socket.gatewayTurn("15 minutes have passed.")
        assertEquals(listOf(LatestVoiceReplies.Outcome.Off, LatestVoiceReplies.Outcome.Silenced), outcome(2))
        assertNull(r.reader.armedChat)
        // The first account again: that request's results are over all the same.
        account = "basic\u0000user-a"
        r.socket.gatewayTurn("The build finished.")
        settled(r.chat)
        assertTrue(r.readerPlayer.started.value.isEmpty())
        assertEquals(listOf("Set."), r.rest.said)

        // An account the gateway can't name is never the one that asked: nothing is armed.
        account = null
        askAndHangUpUnarmed(r)
        account = "basic\u0000user-a"
        r.socket.gatewayTurn("Tests passed.")
        settled(r.chat)
        assertTrue(r.readerPlayer.started.value.isEmpty())
    }

    @Test
    fun anAccountTheGatewayCantTellForAMomentKeepsTheChat() = runTest {
        val r = rig()
        // Out of reach as the request is armed: asked again until it says, and the chat stays armed.
        accountUnknown = true
        askAndHangUp(r)
        advanceTimeBy(20_000)
        runCurrent()
        assertSame(r.chat, r.reader.armedChat)
        assertTrue(outcomes.value.isEmpty())
        accountUnknown = false
        advanceTimeBy(5_001)
        runCurrent()
        r.socket.gatewayTurn("15 minutes have passed.")
        assertEquals(listOf(LatestVoiceReplies.Outcome.Read), outcome(1))

        // Out of reach as a reply comes: that one isn't read, and the chat stays armed.
        accountUnknown = true
        r.socket.gatewayTurn("The build finished.")
        assertEquals(LatestVoiceReplies.Outcome.Silenced, outcome(2)[1])
        assertSame(r.chat, r.reader.armedChat)
        // Told again: the next reply is read.
        accountUnknown = false
        r.socket.gatewayTurn("Tests passed.")
        assertEquals(LatestVoiceReplies.Outcome.Read, outcome(3)[2])
        assertEquals(listOf("15 minutes have passed.", "Tests passed."), r.readerPlayer.started.value)
    }

    @Test
    fun offNothingIsArmedAndTurnedOffNothingNewStarts() = runTest {
        enabled.value = false
        val r = rig()
        askAndHangUpUnarmed(r)
        r.socket.gatewayTurn("15 minutes have passed.")
        settled(r.chat)
        assertTrue(r.readerPlayer.started.value.isEmpty())
        assertTrue(outcomes.value.isEmpty())

        enabled.value = true
        runCurrent()
        askAndHangUp(r)
        r.readerPlayer.holds = true
        r.socket.gatewayTurn("The build finished.")
        r.readerPlayer.started.first { it == listOf("The build finished.") }
        enabled.value = false
        assertEquals(listOf(LatestVoiceReplies.Outcome.Off), outcome(1))
        runCurrent()
        assertNull(r.reader.armedChat)
        // The reading going on keeps its own controls.
        assertEquals(0, r.readerPlayer.cut)
        r.readerPlayer.letGo()
        r.socket.gatewayTurn("Tests passed.")
        settled(r.chat)
        assertEquals(listOf("The build finished."), r.readerPlayer.started.value)
    }

    @Test
    fun aReadingByHandThatStartsJustAsAResultIsAboutToBeReadIsNotCutAndTheResultFollowsIt() = runTest {
        val r = rig()
        askAndHangUp(r)
        accountGate = CompletableDeferred()
        r.socket.gatewayTurn("15 minutes have passed.")
        settled(r.chat)
        // The gateway answers who is signed in, and before the reader goes on a reply is tapped to be read.
        r.chatPlayer.holds = true
        accountGate!!.complete(Unit)
        accountGate = null
        r.chatVoice.readAloud("r1", "By hand.", url, null)
        r.chatPlayer.started.first { it.last() == "By hand." }
        runCurrent()
        assertEquals(0, r.chatPlayer.cut)
        assertTrue(r.readerPlayer.started.value.isEmpty())
        r.chatPlayer.letGo()
        r.readerPlayer.started.first { it == listOf("15 minutes have passed.") }
        assertEquals(listOf(LatestVoiceReplies.Outcome.Read), outcome(1))
    }

    @Test
    fun aResultBehindAnotherReadingWaitsItsTurnHoweverLongItTakes() = runTest {
        val r = rig()
        askAndHangUp(r)
        r.readerPlayer.holds = true
        r.socket.gatewayTurn("15 minutes have passed.")
        r.readerPlayer.started.first { it.size == 1 }
        // Paused from the notification and left that way, say: the next result waits behind it, and isn't let go.
        r.socket.gatewayTurn("The build finished.")
        settled(r.chat)
        advanceTimeBy(LatestVoiceReplies.BUSY_WAIT_MS + 1)
        runCurrent()
        assertTrue(outcomes.value.isEmpty())
        assertEquals(0, r.readerPlayer.cut)
        r.readerPlayer.letGo()
        r.readerPlayer.started.first { it.size == 2 }
        r.readerPlayer.letGo()
        assertEquals(listOf(LatestVoiceReplies.Outcome.Read, LatestVoiceReplies.Outcome.Read), outcome(2))
        assertEquals(listOf("15 minutes have passed.", "The build finished."), r.readerPlayer.started.value)
    }

    @Test
    fun repliesThatComeWhileTheAccountCantBeToldAreAllReadOnceItCan() = runTest {
        val r = rig()
        // Out of reach from the request on: the first reply waits for it, and the next waits behind the first.
        accountUnknown = true
        askAndHangUp(r)
        r.socket.gatewayTurn("15 minutes have passed.")
        r.socket.gatewayTurn("The build finished.")
        settled(r.chat)
        advanceTimeBy(LatestVoiceReplies.BUSY_WAIT_MS + 60_000)
        runCurrent()
        assertTrue(outcomes.value.isEmpty())
        assertSame(r.chat, r.reader.armedChat)
        // Told at last: both are read, one after the other.
        accountUnknown = false
        assertEquals(listOf(LatestVoiceReplies.Outcome.Read, LatestVoiceReplies.Outcome.Read), outcome(2))
        assertEquals(listOf("15 minutes have passed.", "The build finished."), r.readerPlayer.started.value)
    }

    @Test
    fun textTheGatewayTurnsDownLeavesTheSpokenRequestsChatArmed() = runTest {
        val r = rig()
        askAndHangUp(r)
        // Taken as it goes; turned down, it's as if it wasn't sent, and what comes next is read.
        val text = r.reader.textInput()
        runCurrent()
        assertNull(r.reader.armedChat)
        r.reader.textRefused(text)
        runCurrent()
        assertSame(r.chat, r.reader.armedChat)
        r.socket.gatewayTurn("15 minutes have passed.")
        r.readerPlayer.started.first { it == listOf("15 minutes have passed.") }

        // Turned down after other text went: nothing comes back.
        val first = r.reader.textInput()
        r.reader.textInput()
        r.reader.textRefused(first)
        runCurrent()
        assertNull(r.reader.armedChat)
        // Nor after a request spoken since, which is the latest input then.
        r.reader.voiceSent(r.reader.voiceInput(), r.chat, url, null)
        val later = r.reader.textInput()
        val watchChat = openChat(r.connection, r.rest, "stored-b", "rtb")
        r.reader.voiceSent(r.reader.voiceInput(), watchChat, url, null, watch = "node-1")
        runCurrent()
        r.reader.textRefused(later)
        runCurrent()
        assertSame(watchChat, r.reader.armedChat)
    }

    @Test
    fun aReplyTheArmedChatFinishesAsAnOlderRequestIsTakenOnAnotherThreadIsRead() = runTest {
        val r = rig()
        askAndHangUp(r)
        val watchChat = openChat(r.connection, r.rest, "stored-b", "rtb")
        repeat(SWAPS) { i ->
            val before = outcomes.value
            // An older input (the watch's acknowledgement, in its chat) and a newer request spoken to the armed chat on
            // the phone, taken on two threads at once while a reply finishes in the armed chat.
            val older = r.reader.voiceInput()
            val newer = r.reader.voiceInput()
            r.socket.gatewayTurn("Reply $i.")
            withContext(Dispatchers.Default) {
                launch { r.reader.voiceSent(older, watchChat, url, null, watch = "node-1") }
                launch { r.reader.voiceSent(newer, r.chat, url, null) }
            }
            settled(r.chat)
            advanceTimeBy(5_000)
            runCurrent()
            assertSame(r.chat, r.reader.armedChat)
            // Unless the older one held the slot for a moment (the chat was let go and armed again), the reply is read.
            val now = outcomes.value.drop(before.size)
            if (LatestVoiceReplies.Outcome.Off !in now) assertEquals(listOf(LatestVoiceReplies.Outcome.Read), now, "reply $i")
        }
    }

    @Test
    fun aCallThatTookOnlyTheStartOfAReplyLeavesTheRestToBeRead() = runTest {
        val r = rig(live = true)
        r.chatVoice.startChat(r.chat, url, null)
        r.chatVoice.chat.first { it.live && it.phase == VoicePhase.Listening }
        val call = r.screenCalls.first { it.isNotEmpty() }.single()
        call.receive("""{"type":"session.started","session":{"id":"live-1"}}""")
        r.reader.voiceSent(r.reader.voiceInput(), r.chat, url, null)
        runCurrent()
        // A reply long enough to go in two parts; the call's channel closes once it took the first.
        val firstPart = List(87) { "The first part." }.joinToString(" ")
        val secondPart = List(10) { "The second part." }.joinToString(" ")
        call.asides = 1
        r.socket.gatewayTurn("$firstPart $secondPart")
        call.sent.first { sent -> sent.any { it["content"]?.jsonPrimitive?.contentOrNull?.endsWith(firstPart) == true } }
        runCurrent()
        assertEquals(1, call.told().size)
        assertTrue(call.told().single().let { it.startsWith("Hermes has a new result in this chat.") && it.endsWith(firstPart) && "second" !in it })
        // The call ends: only what it didn't take is read, in the gateway's voice, once.
        r.chatVoice.stopChat()
        assertEquals(listOf(LatestVoiceReplies.Outcome.Read), outcome(1))
        val read = r.readerPlayer.started.value.joinToString(" ")
        assertTrue("The second part." in read && "The first part." !in read, read)
    }

    @Test
    fun anotherDevicesPromptInTheChatEndsIt() = runTest {
        val r = rig()
        askAndHangUp(r)
        r.socket.turn("Someone else's answer.")
        assertEquals(listOf(LatestVoiceReplies.Outcome.Off), outcome(1))
        assertNull(r.reader.armedChat)
        r.socket.gatewayTurn("15 minutes have passed.")
        settled(r.chat)
        assertTrue(r.readerPlayer.started.value.isEmpty())
    }

    @Test
    fun openingAnotherChatIsNotInputTheChatIsFollowedOnItsOwnUntilItIsOpenAgain() = runTest {
        val r = rig()
        askAndHangUp(r)
        // Another chat opened on the screen, nothing sent: the first is no longer the app's open chat.
        val other = r.host.open(url, "stored-b", "Other")
        other.state.first { it.runtimeSessionId == "rtb" && it.historyLoaded }
        runCurrent()
        assertTrue(r.chat.stopped)
        val own = r.reopened.single()
        own.state.first { it.runtimeSessionId == "rt9" && it.historyLoaded }
        runCurrent()
        assertSame(own, r.reader.armedChat)

        r.socket.gatewayTurn("15 minutes have passed.")
        r.readerPlayer.started.first { it == listOf("15 minutes have passed.") }
        // The open chat's replies aren't the armed chat's.
        r.socket.gatewayTurn("Not this one.", session = "rtb")
        settled(other)

        // Opened again on the screen: followed there, and its own session goes.
        val again = r.host.open(url, "stored-9", "Chat")
        again.state.first { it.runtimeSessionId == "rt9" && it.historyLoaded }
        runCurrent()
        assertTrue(own.stopped)
        assertSame(again, r.reader.armedChat)
        r.socket.gatewayTurn("The build finished.")
        r.readerPlayer.started.first { it.size == 2 }
        runCurrent()
        assertEquals(listOf("15 minutes have passed.", "The build finished."), r.readerPlayer.started.value)
        assertEquals(listOf(LatestVoiceReplies.Outcome.Read, LatestVoiceReplies.Outcome.Read), outcomes.value)
        assertEquals(1, r.reopened.size)
    }

    @Test
    fun aTurnGoingOnWhenTheChatIsSwitchedAwayIsReadWhenItEnds() = runTest {
        val r = rig(authority = true)
        r.reader.voiceSent(r.reader.voiceInput(), r.chat, url, null)
        runCurrent()
        // A turn the gateway started is going on in the armed chat when another chat is opened on the screen.
        r.socket.event("message.start", """{"display_kind":"process_complete","display_text":"Process finished","text":"(internal)"}""", "bg1")
        r.chat.state.first { it.running }
        val other = r.host.open(url, "stored-b", "Other")
        other.state.first { it.runtimeSessionId == "rtb" && it.historyLoaded }
        runCurrent()
        val own = r.reopened.single()
        own.state.first { it.runtimeSessionId == "rt9" && it.historyLoaded }
        runCurrent()
        // It ends there: told, as it would have been where it started.
        r.socket.event("message.complete", """{"text":"15 minutes have passed.","status":"complete"}""", "bg1")
        r.readerPlayer.started.first { it == listOf("15 minutes have passed.") }
        assertEquals(listOf(LatestVoiceReplies.Outcome.Read), outcome(1))
    }

    @Test
    fun signingOutEndsIt() = runTest {
        val r = rig()
        askAndHangUp(r)
        r.host.close()
        assertEquals(listOf(LatestVoiceReplies.Outcome.Off), outcome(1))
        assertNull(r.reader.armedChat)
        assertTrue(r.reopened.isEmpty())
    }

    @Test
    fun aRequestSpokenInAnotherChatMovesItThere() = runTest {
        val r = rig()
        askAndHangUp(r)
        val other = openChat(r.connection, r.rest, "stored-b", "rtb")
        r.reader.voiceSent(r.reader.voiceInput(), other, url, null)
        runCurrent()
        assertSame(other, r.reader.armedChat)

        // The first chat's results are only shown now; the other's are read.
        r.socket.gatewayTurn("15 minutes have passed.")
        settled(r.chat)
        assertTrue(r.readerPlayer.started.value.isEmpty())
        r.socket.gatewayTurn("The build finished.", session = "rtb")
        r.readerPlayer.started.first { it == listOf("The build finished.") }
    }

    @Test
    fun textSentWhileAReplyIsOnItsWayToTheWatchKeepsItThere() = runTest {
        val r = rig()
        val watchChat = openChat(r.connection, r.rest, "stored-b", "rtb")
        r.watch.session.value = watchChat
        r.reader.voiceSent(r.reader.voiceInput(), watchChat, url, null, watch = "node-1")
        runCurrent()
        // Text sent anywhere just as the reply is about to go to the watch: it doesn't go.
        r.watch.beforeSend = { r.reader.textInput() }
        r.socket.gatewayTurn("15 minutes have passed.", session = "rtb")
        settled(watchChat)
        runCurrent()
        assertTrue(r.watch.told.value.isEmpty())
        assertTrue(outcomes.value.none { it == LatestVoiceReplies.Outcome.Told })
        assertTrue(r.watch.hushes.value >= 1)
    }

    @Test
    fun aRequestSpokenOnTheWatchIsReadThereAndTextFromEitherDeviceQuietsIt() = runTest {
        val r = rig()
        val watchChat = openChat(r.connection, r.rest, "stored-b", "rtb")
        r.watch.session.value = watchChat
        // The watch's spoken ask went to its chat, and its own ask is still being answered there.
        r.watch.busy.value = true
        r.reader.voiceSent(r.reader.voiceInput(), watchChat, url, null, watch = "node-1")
        runCurrent()
        assertSame(watchChat, r.reader.armedChat)
        r.socket.gatewayTurn("15 minutes have passed.", session = "rtb")
        settled(watchChat)
        assertTrue(r.watch.told.value.isEmpty())
        // Once the watch's ask is over, it's told there; nothing is read on the phone.
        r.watch.busy.value = false
        r.watch.told.first { it == listOf("node-1 stored-b 15 minutes have passed.") }
        assertEquals(listOf(LatestVoiceReplies.Outcome.Told), outcome(1))
        // The reply to the watch's own ask is the watch's: it's never told again from here.
        assertTrue(watchChat.send("And tomorrow?"))
        r.socket.event("message.start", session = "rtb")
        r.socket.event("message.complete", """{"text":"Tomorrow at 9.","status":"complete"}""", session = "rtb")
        settled(watchChat)
        assertEquals(1, r.watch.told.value.size)
        assertEquals(1, outcomes.value.size)
        assertTrue(r.readerPlayer.started.value.isEmpty())
        assertTrue(r.rest.said.isEmpty())

        // Text sent on the phone, in any chat: the watch's chat goes quiet too, and what it was told and hasn't begun to
        // say there doesn't.
        val hushesBefore = r.watch.hushes.value
        r.reader.textInput()
        runCurrent()
        assertNull(r.reader.armedChat)
        assertTrue(r.watch.hushes.value > hushesBefore)
        r.socket.gatewayTurn("The build finished.", session = "rtb")
        settled(watchChat)
        assertEquals(1, r.watch.told.value.size)

        // Spoken on the watch again, then a typed ask there (the relay tells it as text): quiet again.
        r.reader.voiceSent(r.reader.voiceInput(), watchChat, url, null, watch = "node-1")
        runCurrent()
        assertSame(watchChat, r.reader.armedChat)
        r.reader.textInput()
        runCurrent()
        assertNull(r.reader.armedChat)

        // Spoken on the watch, then on the phone in another chat: the phone's chat is the one read, on the phone.
        r.reader.voiceSent(r.reader.voiceInput(), watchChat, url, null, watch = "node-1")
        runCurrent()
        askAndHangUp(r)
        r.socket.gatewayTurn("Tests passed.", session = "rtb")
        settled(watchChat)
        r.socket.gatewayTurn("Deployed.")
        r.readerPlayer.started.first { it == listOf("Deployed.") }
        assertEquals(1, r.watch.told.value.size)
    }

    @Test
    fun withLiveVoiceARequestSaidInACallArmsItAndALaterReplyIsToldInThatCall() = runTest {
        val r = rig(live = true)
        r.chatVoice.startChat(r.chat, url, null)
        r.chatVoice.chat.first { it.live && it.phase == VoicePhase.Listening }
        val call = r.screenCalls.first { it.isNotEmpty() }.single()
        call.receive("""{"type":"session.started","session":{"id":"live-1"}}""")
        // A request said in the call is the latest input, spoken.
        call.receive("""{"type":"session.input_transcript.delta","delta":"Remind me in 15 minutes","start_ms":0,"end_ms":900}""")
        call.receive("""{"type":"session.delegation.created","delegation":{"id":"d1"}}""")
        r.socket.submits.first { it == 1 }
        r.socket.turn("Set.")
        call.sent.first { sent -> sent.any { it["content"]?.jsonPrimitive?.contentOrNull == "Set." } }
        runCurrent()
        assertSame(r.chat, r.reader.armedChat)
        // The call's own reply is the call's: nothing more of it here.
        assertTrue(outcomes.value.isEmpty())

        // A reply that comes later in the chat is told in the call going on, in the voice's own words.
        r.socket.gatewayTurn("15 minutes have passed.")
        assertEquals(listOf(LatestVoiceReplies.Outcome.Told), outcome(1))
        call.sent.first { sent -> sent.any { it["content"]?.jsonPrimitive?.contentOrNull?.endsWith("15 minutes have passed.") == true } }
        assertTrue(call.told().any { it.startsWith("Hermes has a new result in this chat.") })
        // No text-to-speech and no second call.
        assertTrue(r.rest.said.isEmpty())
        assertTrue(r.readerCalls.value.isEmpty())
        r.chatVoice.stopChat()
    }

    @Test
    fun withLiveVoiceAndNoCallACallIsOpenedToTellItAndHangsUpAfterTenQuietSeconds() = runTest {
        val r = rig(live = true)
        // Armed by a request spoken in a call that has ended since.
        r.reader.voiceSent(r.reader.voiceInput(), r.chat, url, null)
        runCurrent()
        r.socket.gatewayTurn("15 minutes have passed.")
        val call = r.readerCalls.first { it.isNotEmpty() }.single()
        // The voice is told once it's up, which drops what comes earlier; no quiet time is counted before.
        advanceTimeBy(12_000)
        runCurrent()
        assertFalse(call.closed)
        call.receive("""{"type":"session.started","session":{"id":"live-1"}}""")
        call.sent.first { sent -> sent.any { it["content"]?.jsonPrimitive?.contentOrNull?.endsWith("15 minutes have passed.") == true } }
        assertEquals(listOf(LatestVoiceReplies.Outcome.Called), outcome(1))
        assertTrue(r.readerVoice.chat.value.live)

        // Another reply while it's up: told in the same call.
        r.socket.gatewayTurn("The build finished.")
        call.sent.first { sent -> sent.any { it["content"]?.jsonPrimitive?.contentOrNull?.endsWith("The build finished.") == true } }
        assertEquals(listOf(LatestVoiceReplies.Outcome.Called, LatestVoiceReplies.Outcome.Told), outcome(2))
        assertEquals(1, r.readerCalls.value.size)

        // Nobody speaks: it hangs up ten seconds after the voice last had something to say.
        advanceTimeBy(9_000)
        runCurrent()
        assertFalse(call.closed)
        advanceTimeBy(1_500)
        runCurrent()
        assertTrue(call.closed)
        r.readerVoice.chat.first { it.phase == VoicePhase.Off }
        // Live voice, not the gateway's text-to-speech.
        assertTrue(r.rest.said.isEmpty())
        assertTrue(r.readerPlayer.started.value.isEmpty())
    }

    @Test
    fun withLiveVoiceOnTheWatchTheWatchIsAskedToCallAndItsCallTellsItNeverThePhones() = runTest {
        val r = rig(live = true)
        val watchChat = openChat(r.connection, r.rest, "stored-b", "rtb")
        r.watch.session.value = watchChat
        r.reader.voiceSent(r.reader.voiceInput(), watchChat, url, null, watch = "node-1")
        runCurrent()
        // A call on the phone in that chat, nothing said in it: the watch's reply isn't the phone's to tell.
        r.chatVoice.startChat(watchChat, url, null)
        r.chatVoice.chat.first { it.live && it.phase == VoicePhase.Listening }
        val phoneCall = r.screenCalls.first { it.isNotEmpty() }.single()
        phoneCall.receive("""{"type":"session.started","session":{"id":"live-1"}}""")
        // No call on the watch: the watch is asked to open one in that chat.
        r.socket.gatewayTurn("15 minutes have passed.", session = "rtb")
        r.watch.calls.first { it == listOf("node-1 stored-b") }
        assertTrue(phoneCall.told().isEmpty())

        // The watch's call comes up in that chat, held by the phone as WatchCalls holds it: the reply is told there.
        val watchCall = Call()
        val conversation = LiveConversation(watchCall, watchChat, MutableStateFlow(VoiceChatState(VoicePhase.Connecting, live = true)))
        val held = Any()
        VoicedChats.on(held, watchChat, conversation, watch = "node-1")
        val running = backgroundScope.launch { conversation.run { } }
        try {
            // Told once its voice is up, not before.
            runCurrent()
            assertTrue(outcomes.value.isEmpty())
            watchCall.receive("""{"type":"session.started","session":{"id":"live-2"}}""")
            watchCall.sent.first { sent -> sent.any { it["content"]?.jsonPrimitive?.contentOrNull?.endsWith("15 minutes have passed.") == true } }
            assertEquals(listOf(LatestVoiceReplies.Outcome.Called), outcome(1))
            // Another reply while it's up: told in the same call, nothing more asked of the watch.
            r.socket.gatewayTurn("The build finished.", session = "rtb")
            assertEquals(listOf(LatestVoiceReplies.Outcome.Called, LatestVoiceReplies.Outcome.Told), outcome(2))
            watchCall.sent.first { sent -> sent.any { it["content"]?.jsonPrimitive?.contentOrNull?.endsWith("The build finished.") == true } }
            assertEquals(1, r.watch.calls.value.size)
            assertTrue(phoneCall.told().isEmpty())
            // Live voice, not the gateway's text-to-speech, and nothing shown as a reply on the watch.
            assertTrue(r.rest.said.isEmpty())
            assertTrue(r.watch.told.value.isEmpty())
        } finally {
            VoicedChats.off(held)
            running.cancel()
            r.chatVoice.stopChat()
        }
    }

    @Test
    fun withLiveVoiceAWatchThatNeverCallsIsToldItAsWithoutLiveVoice() = runTest {
        val r = rig(live = true)
        val watchChat = openChat(r.connection, r.rest, "stored-b", "rtb")
        r.watch.session.value = watchChat
        r.reader.voiceSent(r.reader.voiceInput(), watchChat, url, null, watch = "node-1")
        runCurrent()
        r.socket.gatewayTurn("15 minutes have passed.", session = "rtb")
        r.watch.calls.first { it.size == 1 }
        // A locked watch, no microphone permission or notifications, its call screen never opened: no call comes.
        advanceTimeBy(59_000)
        runCurrent()
        assertTrue(r.watch.told.value.isEmpty())
        advanceTimeBy(1_001)
        runCurrent()
        // Shown there and voiced by the gateway, as without live voice; nothing on the phone.
        assertEquals(listOf(LatestVoiceReplies.Outcome.Told), outcome(1))
        assertEquals(1, r.watch.told.value.size)
        assertTrue(r.watch.told.value.single().let { it.startsWith("node-1 ") && it.endsWith(" 15 minutes have passed.") }, r.watch.told.value.single())
        assertTrue(r.readerCalls.value.isEmpty())
        assertTrue(r.rest.said.isEmpty())
    }

    @Test
    fun textSentWhileTheWatchsCallIsAwaitedLeavesItUntold() = runTest {
        val r = rig(live = true)
        val watchChat = openChat(r.connection, r.rest, "stored-b", "rtb")
        r.watch.session.value = watchChat
        r.reader.voiceSent(r.reader.voiceInput(), watchChat, url, null, watch = "node-1")
        runCurrent()
        r.socket.gatewayTurn("15 minutes have passed.", session = "rtb")
        r.watch.calls.first { it.size == 1 }
        r.reader.textInput()
        advanceTimeBy(60_001)
        runCurrent()
        assertTrue(r.watch.told.value.isEmpty())
        assertTrue(outcomes.value.none { it == LatestVoiceReplies.Outcome.Told || it == LatestVoiceReplies.Outcome.Called })
    }

    @Test
    fun textSentWhileTheFirstWordsAreBeingMadeKeepsThemFromSounding() = runTest {
        val r = rig()
        askAndHangUp(r)
        r.rest.speakGate = CompletableDeferred()
        r.socket.gatewayTurn("15 minutes have passed.")
        // The reading has begun; its voice is still being made.
        r.readerVoice.reading.first { it.key != null }
        r.reader.textInput()
        runCurrent()
        r.rest.speakGate!!.complete(Unit)
        r.rest.speakGate = null
        runCurrent()
        assertNull(r.readerVoice.reading.value.key)
        assertTrue(r.readerPlayer.started.value.isEmpty())
    }

    @Test
    fun withLiveVoiceAReplyLetGoBeforeTheCallIsUpIsntSaidAndTheCallHangsUpQuietly() = runTest {
        val r = rig(live = true)
        r.reader.voiceSent(r.reader.voiceInput(), r.chat, url, null)
        runCurrent()
        r.socket.gatewayTurn("15 minutes have passed.")
        val call = r.readerCalls.first { it.isNotEmpty() }.single()
        // The voice takes its time to come up: no quiet time is counted before it is.
        advanceTimeBy(15_000)
        runCurrent()
        assertFalse(call.closed)
        // Text sent meanwhile: the reply isn't said once the voice is up, and the call goes once all is quiet.
        r.reader.textInput()
        call.receive("""{"type":"session.started","session":{"id":"live-1"}}""")
        runCurrent()
        assertTrue(call.told().isEmpty())
        advanceTimeBy(10_500)
        runCurrent()
        assertTrue(call.closed)
        assertTrue(call.told().isEmpty())
    }

    @Test
    fun aReplyThatComesWhileTheGatewayIsAskedWhoIsSignedInIsStillRead() = runTest {
        val r = rig(authority = true)
        accountGate = CompletableDeferred()
        r.reader.voiceSent(r.reader.voiceInput(), r.chat, url, null)
        runCurrent()
        r.socket.gatewayTurn("15 minutes have passed.", admission = "bg1")
        settled(r.chat)
        assertTrue(r.readerPlayer.started.value.isEmpty())
        accountGate!!.complete(Unit)
        accountGate = null
        r.readerPlayer.started.first { it == listOf("15 minutes have passed.") }
        assertEquals(listOf(LatestVoiceReplies.Outcome.Read), outcome(1))
    }

    @Test
    fun anotherProfileWhileTheChatIsBeingArmedEndsIt() = runTest {
        val r = rig()
        accountGate = CompletableDeferred()
        r.reader.voiceSent(r.reader.voiceInput(), r.chat, url, null)
        runCurrent()
        r.host.invalidateOwner()
        runCurrent()
        accountGate!!.complete(Unit)
        accountGate = null
        runCurrent()
        assertNull(r.reader.armedChat)
        r.socket.gatewayTurn("15 minutes have passed.")
        settled(r.chat)
        assertTrue(r.readerPlayer.started.value.isEmpty())
    }

    @Test
    fun aCallOpenedToTellAReplyWhoseVoiceNeverComesUpGoesAfterThirtySecondsAndTheReplyIsReadInstead() = runTest {
        val r = rig(live = true)
        r.reader.voiceSent(r.reader.voiceInput(), r.chat, url, null)
        runCurrent()
        r.socket.gatewayTurn("15 minutes have passed.")
        val call = r.readerCalls.first { it.isNotEmpty() }.single()
        advanceTimeBy(29_000)
        runCurrent()
        assertFalse(call.closed)
        assertTrue(outcomes.value.isEmpty())
        advanceTimeBy(1_500)
        runCurrent()
        assertTrue(call.closed)
        assertTrue(call.told().isEmpty())
        r.readerVoice.chat.first { it.phase == VoicePhase.Off }
        // The call never had it: read in the gateway's voice instead, once.
        r.readerPlayer.started.first { it == listOf("15 minutes have passed.") }
        assertEquals(listOf(LatestVoiceReplies.Outcome.Read), outcome(1))
        assertEquals(1, r.readerCalls.value.size)
    }

    @Test
    fun aCallWhoseChannelDoesntTakeTheReplyLeavesItToBeRead() = runTest {
        val r = rig(live = true)
        r.chatVoice.startChat(r.chat, url, null)
        r.chatVoice.chat.first { it.live && it.phase == VoicePhase.Listening }
        val call = r.screenCalls.first { it.isNotEmpty() }.single()
        call.receive("""{"type":"session.started","session":{"id":"live-1"}}""")
        r.reader.voiceSent(r.reader.voiceInput(), r.chat, url, null)
        runCurrent()
        // Up, but its channel has closed under it: what's handed to it doesn't go.
        call.refuses = true
        r.socket.gatewayTurn("15 minutes have passed.")
        runCurrent()
        assertTrue(call.told().isEmpty())
        // The call ends: read in the gateway's voice instead, once.
        r.chatVoice.stopChat()
        r.readerPlayer.started.first { it == listOf("15 minutes have passed.") }
        assertEquals(listOf(LatestVoiceReplies.Outcome.Read), outcome(1))
    }

    @Test
    fun theReplyToARequestSaidInAWatchCallThatEndedIsToldOnTheWatch() = runTest {
        val r = rig()
        val watchChat = openChat(r.connection, r.rest, "stored-b", "rtb")
        r.watch.session.value = watchChat
        // Said in the watch's call: the watch's ask voice won't read its reply.
        val held = Any()
        VoicedChats.on(held, watchChat, LiveConversation(Call(), watchChat, MutableStateFlow(VoiceChatState(VoicePhase.Listening, live = true))), watch = "node-1")
        r.reader.voiceSent(r.reader.voiceInput(), watchChat, url, null, watch = "node-1")
        runCurrent()
        assertTrue(watchChat.send("Remind me in 15 minutes"))
        // Hung up before Hermes answered.
        VoicedChats.off(held)
        r.socket.event("message.start", session = "rtb")
        r.socket.event("message.complete", """{"text":"Set for 3:15.","status":"complete"}""", session = "rtb")
        r.watch.told.first { it.size == 1 }
        assertTrue(r.watch.told.value.single().endsWith("Set for 3:15."))
        assertEquals(listOf(LatestVoiceReplies.Outcome.Told), outcome(1))
    }

    @Test
    fun aWatchCallWhoseSetupFailsLeavesTheReplyToBeShownAndVoicedThere() = runTest {
        val r = rig(live = true)
        val watchChat = openChat(r.connection, r.rest, "stored-b", "rtb")
        r.watch.session.value = watchChat
        r.reader.voiceSent(r.reader.voiceInput(), watchChat, url, null, watch = "node-1")
        runCurrent()
        r.socket.gatewayTurn("15 minutes have passed.", session = "rtb")
        r.watch.calls.first { it == listOf("node-1 stored-b") }
        // The watch's call is held on the phone, then its setup fails before its voice is up.
        val watchCall = Call()
        val conversation = LiveConversation(watchCall, watchChat, MutableStateFlow(VoiceChatState(VoicePhase.Connecting, live = true)))
        val held = Any()
        VoicedChats.on(held, watchChat, conversation, watch = "node-1")
        try {
            runCurrent()
            assertTrue(outcomes.value.isEmpty())
            conversation.run { error("No answer from the voice") }
            r.watch.told.first { it.size == 1 }
            assertEquals(listOf(LatestVoiceReplies.Outcome.Told), outcome(1))
            assertTrue(watchCall.told().isEmpty())
            assertEquals(1, r.watch.calls.value.size)
        } finally {
            VoicedChats.off(held)
        }
    }

    @Test
    fun anotherProfileEndsTheChatFollowedOnItsOwn() = runTest {
        val r = rig()
        askAndHangUp(r)
        val other = r.host.open(url, "stored-b", "Other")
        other.state.first { it.runtimeSessionId == "rtb" && it.historyLoaded }
        runCurrent()
        val own = r.reopened.single()
        assertSame(own, r.reader.armedChat)
        // Another profile on the same gateway and account.
        r.host.invalidateOwner()
        runCurrent()
        assertNull(r.reader.armedChat)
        assertTrue(own.stopped)
        r.socket.gatewayTurn("15 minutes have passed.")
        settled(other)
        runCurrent()
        assertTrue(r.readerPlayer.started.value.isEmpty())
    }

    @Test
    fun anAccountIsTheGatewaysProviderAndUserIdTogether() {
        assertEquals("basic\u0000u1", LatestVoiceReplies.accountOf(AuthUser(userId = "u1", provider = "basic")))
        assertNull(LatestVoiceReplies.accountOf(AuthUser(userId = "u1")))
        assertNull(LatestVoiceReplies.accountOf(AuthUser(provider = "basic")))
        assertNull(LatestVoiceReplies.accountOf(AuthUser(userId = " ", provider = "basic")))
        assertNull(LatestVoiceReplies.accountOf(null))
    }

    private companion object {
        const val LIVE_STARTED = """{"type":"session.started","session":{"id":"live-1"}}"""
        const val CLARIFIED_FINAL = "Set for 3:15."

        /** A cron result as the gateway stores it in a local chat: an `internal_notification` note whose producer is `cron`. */
        fun note(id: Long, body: String): String {
            val text = "Cronjob Response: reminder\n(job_id: 0a1b2c3d4e5f)\n-------------\n\n$body"
            val metadata = """{"completion_note":[${JsonPrimitive("""["cron","local:chat","u$id"]""")}]}"""
            return """{"id":$id,"role":"user","content":${JsonPrimitive(text)},"display_kind":"internal_notification","display_metadata":$metadata}"""
        }

        fun rows(vararg row: String) = """{"session_id":"stored-9","messages":[${row.joinToString(",")}]}"""

        /** Inputs taken on two threads at once, in [aReplyTheArmedChatFinishesAsAnOlderRequestIsTakenOnAnotherThreadIsRead]. */
        const val SWAPS = 100
    }
}
