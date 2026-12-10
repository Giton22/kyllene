package dev.hermeskotlin.ui.voice

import dev.hermeskotlin.core.auth.AuthApi
import dev.hermeskotlin.core.auth.NativeSession
import dev.hermeskotlin.core.auth.NativeTokens
import dev.hermeskotlin.core.auth.PersistentCookiesStorage
import dev.hermeskotlin.core.chat.Attachment
import dev.hermeskotlin.core.chat.ChatHost
import dev.hermeskotlin.core.chat.ChatMessage
import dev.hermeskotlin.core.connection.ConnectionState
import dev.hermeskotlin.core.connection.GatewayConnection
import dev.hermeskotlin.core.gateway.GatewayRepository
import dev.hermeskotlin.core.gateway.GatewayUrl
import dev.hermeskotlin.core.gateway.SavedGateway
import dev.hermeskotlin.core.network.createHttpClient
import dev.hermeskotlin.core.sessions.SessionsApi
import dev.hermeskotlin.core.settings.AppSettings
import dev.hermeskotlin.core.settings.SettingsStore
import dev.hermeskotlin.core.storage.InMemoryKeyValueStore
import dev.hermeskotlin.core.voice.AudioApi
import dev.hermeskotlin.core.voice.DeviceLock
import dev.hermeskotlin.core.voice.LiveCall
import dev.hermeskotlin.core.voice.LiveCalls
import dev.hermeskotlin.core.voice.Recording
import dev.hermeskotlin.core.voice.SpeechPlayer
import dev.hermeskotlin.core.voice.SpokenAudio
import dev.hermeskotlin.core.voice.VoiceActivity
import dev.hermeskotlin.core.voice.VoiceKeepAlive
import dev.hermeskotlin.core.voice.VoiceRecorder
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockEngineConfig
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.coroutines.ContinuationInterceptor
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * Tests the app/service-scoped [PhoneBackgroundVoiceOwner] and [BackgroundWakeVoiceKeepAlive] over real
 * [ChatHost], [GatewayRepository], [AuthApi], and [VoiceController] instances without any Activity or ViewModel.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PhoneBackgroundVoiceOwnerTest {

    private class FakeRecorder : VoiceRecorder {
        var calls = 0
        var lastActivity: VoiceActivity? = null
        var recorderDispatcher: ContinuationInterceptor? = null

        override suspend fun record(activity: VoiceActivity, onLevel: (Float) -> Unit, onSpeech: () -> Unit): Recording {
            calls++
            lastActivity = activity
            recorderDispatcher = currentCoroutineContext()[ContinuationInterceptor]
            recording = true
            try {
                awaitCancellation()
            } finally {
                recording = false
            }
        }

        /** A recording is open and not yet let go. */
        var recording = false

        override fun finish() = Unit
    }

    private class FakePlayer : SpeechPlayer {
        override suspend fun play(audio: SpokenAudio) = Unit
    }

    private class FakeVoiceKeepAlive(private val admit: Boolean) : VoiceKeepAlive {
        var holdCalls = 0
        var releaseCalls = 0
        var onEnd: (() -> Unit)? = null
        var onLost: (() -> Unit)? = null
        var admitted = admit

        fun denyPending() {
            admitted = false
            onLost?.invoke()
        }

        override fun hold(onEnd: () -> Unit, onLost: () -> Unit): Boolean {
            holdCalls++
            if (!admit) return false
            this.onEnd = onEnd
            this.onLost = onLost
            return true
        }

        override fun release() {
            releaseCalls++
            onEnd = null
        }
    }

    /** A Live call that connects at once and reports `session.started` only when told to. */
    private class FakeLiveCall : LiveCall {
        private val incoming = Channel<String>(Channel.UNLIMITED)
        override val events: ReceiveChannel<String> = incoming
        var connected = false
        var closed = false

        override suspend fun connect(answer: suspend (offerSdp: String) -> String) {
            answer("v=0 offer\r\n")
            connected = true
        }

        fun start() {
            incoming.trySend("""{"type":"session.started","session":{"id":"s"}}""")
        }

        override fun send(event: String) = true
        override fun speaking() = false
        override fun micLevel() = 0f
        override fun setMuted(muted: Boolean) = Unit
        override fun close() {
            closed = true
            incoming.close()
        }
    }

    private class Fixture(
        val host: ChatHost,
        val gateways: GatewayRepository,
        val tokens: NativeTokens,
        val settings: SettingsStore,
        val recorder: FakeRecorder,
        val userVoiceKeepAlive: FakeVoiceKeepAlive,
        val bridgeKeepAlive: BackgroundWakeVoiceKeepAlive,
        val owner: PhoneBackgroundVoiceOwner,
        val gateway: GatewayUrl,
    ) {
        /** Prompts the chat shows as sent: none while a wake capture is still unsent. */
        fun userPrompts() = host.session.value?.state?.value?.messages.orEmpty().filterIsInstance<ChatMessage.User>()
    }

    private suspend fun TestScope.createFixture(
        dispatcher: CoroutineDispatcher,
        admitUserVoiceService: Boolean = false,
        locked: Boolean = false,
        canRecord: () -> Boolean = { true },
        standbyArmed: MutableStateFlow<Boolean> = MutableStateFlow(true),
        admissionPending: Boolean = false,
        liveCall: FakeLiveCall? = null,
        /** The gateway's socket the remembered chat is opened on. */
        socket: WakeFixtures.Socket = WakeFixtures.Socket(),
        /** The chat attached there before the test goes on; else the link isn't made yet, as out of view. */
        attached: Boolean = true,
    ): Fixture {
        val gateway = GatewayUrl.parse("https://hermes.example")
        val cookies = PersistentCookiesStorage(InMemoryKeyValueStore())
        val tokens = NativeTokens(InMemoryKeyValueStore())
        val json = headersOf(HttpHeaders.ContentType, "application/json")
        val http = createHttpClient(
            MockEngine(
                MockEngineConfig().apply {
                    // On the owner's own dispatcher: every answer has come once the test has run what's current, and
                    // no chat is left winding down behind an answer that came on a real thread after its test.
                    this.dispatcher = dispatcher
                    addHandler { request ->
                        when {
                            request.url.encodedPath.endsWith("api/auth/ws-ticket") ->
                                respond("""{"ticket":"T","ttl_seconds":30}""", HttpStatusCode.OK, json)
                            request.url.encodedPath.startsWith("/api/sessions") ->
                                respond("""{"session_id":"chat-verified-1","messages":[]}""", HttpStatusCode.OK, json)
                            liveCall != null && request.url.encodedPath.endsWith("api/audio/voice-live/status") ->
                                respond("""{"mode":"gpt-live","available":true}""", HttpStatusCode.OK, json)
                            liveCall != null && request.url.encodedPath.endsWith("api/audio/voice-live/session") ->
                                respond("""{"transport":{"sdp":"v=0 answer\r\n"}}""", HttpStatusCode.OK, json)
                            else -> respond("", HttpStatusCode.ServiceUnavailable)
                        }
                    }
                },
            ),
            cookies,
        )
        val auth = AuthApi(http, cookies, tokens)
        val connection = GatewayConnection(auth, { _, _ -> socket }, backgroundScope)
        val sessions = SessionsApi(http)
        val audio = AudioApi(http)
        val host = ChatHost(connection, sessions, backgroundScope)
        val gateways = GatewayRepository(InMemoryKeyValueStore())
        val settings = SettingsStore(InMemoryKeyValueStore(), backgroundScope)
        settings.update { it.copy(phoneWake = true, phoneWakeBackground = true, wakePhrases = "nova") }

        gateways.save(SavedGateway(gateway.value))
        tokens.set(gateway, NativeSession(accessToken = "access-1", refreshToken = "refresh-1"))
        host.open(gateway, storedSessionId = "chat-verified-1", title = "Work")
        if (attached) {
            connection.start(gateway)
            host.session.value!!.state.first { it.attachment is Attachment.Attached }
        }

        val recorder = FakeRecorder()
        val userVoiceKeepAlive = FakeVoiceKeepAlive(admit = admitUserVoiceService)
        if (admissionPending) userVoiceKeepAlive.admitted = false
        val bridgeKeepAlive = BackgroundWakeVoiceKeepAlive(userVoiceKeepAlive, standbyArmed, { userVoiceKeepAlive.admitted })
        val owner = PhoneBackgroundVoiceOwner(
            host = host,
            gateways = gateways,
            auth = auth,
            connection = connection,
            settings = settings,
            audio = audio,
            recorder = recorder,
            player = FakePlayer(),
            appScope = backgroundScope,
            keepAlive = bridgeKeepAlive,
            deviceLock = DeviceLock { locked },
            liveCalls = liveCall?.let { call -> LiveCalls { call } },
            canRecord = canRecord,
            standbyArmed = standbyArmed,
            canPlaySpeech = { true },
            dispatcher = dispatcher,
        )
        runCurrent()
        return Fixture(host, gateways, tokens, settings, recorder, userVoiceKeepAlive, bridgeKeepAlive, owner, gateway)
    }

    @Test
    fun verifiedExistingSessionStartsOneRequestInBackgroundWithoutActivityOrViewModel() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val f = createFixture(dispatcher, admitUserVoiceService = false)
        assertFalse(WakeTarget.canWake, "no ChatScreen or ViewModel is bound")

        val accepted = f.owner.startWake(endMs = 2_500)
        assertTrue(accepted)
        runCurrent()

        assertFalse(f.owner.chat.value.live, "a profile without a live call records one request")
        assertNotEquals(VoicePhase.Off, f.owner.chat.value.phase, "real VoiceController must leave Off")
        assertEquals(1, f.recorder.calls, "real VoiceController must open VoiceRecorder for the wake turn")
        assertSame(dispatcher, f.recorder.recorderDispatcher, "native capture must use the owner's dispatcher, not the app scope's")
        assertEquals(2_500L, f.recorder.lastActivity?.silenceMs)
        assertTrue(VoiceMedia.busyNow(), "active background voice turn must report busy on VoiceMedia")

        f.owner.voice.stopChat()
        runCurrent()
    }

    @Test
    fun stopOnStandbyCancelsUnsentCaptureEvenWhenTheVoiceServiceAdmitsItsHold() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)

        // Case A: the voice service refused; the capture rides wake standby alone.
        val unpromoted = createFixture(dispatcher, admitUserVoiceService = false)
        assertTrue(unpromoted.owner.startWake(2_500))
        runCurrent()
        assertFalse(unpromoted.bridgeKeepAlive.isPromotedToUserVoice)
        assertNotEquals(VoicePhase.Off, unpromoted.owner.chat.value.phase)

        unpromoted.owner.onStandbyStopped()
        runCurrent()
        assertEquals(VoicePhase.Off, unpromoted.owner.chat.value.phase, "Stop must cancel unpromoted feature-owned capture")
        assertFalse(unpromoted.recorder.recording)

        // Case B: the voice service admitted its hold, but nothing has been sent. Admission is a microphone hold,
        // not the person accepting a capture the wake phrase started, so Stop still ends it.
        val promoted = createFixture(dispatcher, admitUserVoiceService = true)
        assertTrue(promoted.owner.startWake(2_500))
        runCurrent()
        assertTrue(promoted.bridgeKeepAlive.isPromotedToUserVoice)
        assertTrue(promoted.recorder.recording)
        assertNotEquals(VoicePhase.Off, promoted.owner.chat.value.phase)

        promoted.owner.onStandbyStopped()
        runCurrent()
        assertEquals(VoicePhase.Off, promoted.owner.chat.value.phase, "admission alone must not keep an unsent capture")
        assertFalse(promoted.recorder.recording, "the recording must be let go")
        assertEquals(1, promoted.userVoiceKeepAlive.releaseCalls, "the voice service hold is released with it")
        assertTrue(promoted.userPrompts().isEmpty(), "nothing is submitted")
        assertFalse(promoted.bridgeKeepAlive.isPromotedToUserVoice)
    }

    @Test
    fun aRequestThatWentOutIsAnsweredAloudThroughStandbyStopAndItsHoldLetGo() = runTest(timeout = 10.seconds) {
        // A chat on a live link, so the request goes all the way: recorded, sent, answered aloud, over.
        val socket = WakeFixtures.Socket()
        val gw = WakeFixtures.Gateway(backgroundScope)
        val tokens = NativeTokens(InMemoryKeyValueStore())
        val auth = AuthApi(gw.client, PersistentCookiesStorage(InMemoryKeyValueStore()), tokens)
        val connection = GatewayConnection(auth, { _, _ -> socket }, backgroundScope)
        val host = ChatHost(connection, SessionsApi(gw.client), backgroundScope)
        val gateways = GatewayRepository(InMemoryKeyValueStore())
        val settings = SettingsStore(InMemoryKeyValueStore(), backgroundScope)
        settings.update { it.copy(phoneWake = true, phoneWakeBackground = true, wakePhrases = "nova") }
        settings.settings.first { it?.phoneWakeBackground == true }
        gateways.save(SavedGateway(WakeFixtures.gateway.value))
        tokens.set(WakeFixtures.gateway, NativeSession(accessToken = "access-1", refreshToken = "refresh-1"))
        host.open(WakeFixtures.gateway, storedSessionId = "stored-9", title = "Work")
        val recorder = WakeFixtures.Recorder()
        val userVoice = FakeVoiceKeepAlive(admit = true)
        val standby = MutableStateFlow(true)
        val owner = PhoneBackgroundVoiceOwner(
            host = host,
            gateways = gateways,
            auth = auth,
            connection = connection,
            settings = settings,
            audio = gw.audio,
            recorder = recorder,
            player = FakePlayer(),
            appScope = backgroundScope,
            keepAlive = BackgroundWakeVoiceKeepAlive(userVoice, standby, { userVoice.admitted }),
            speechStreams = { _, _ -> null },
            standbyArmed = standby,
            canPlaySpeech = { true },
            dispatcher = StandardTestDispatcher(testScheduler),
        )

        // Asked before the claim: the link made and the chat attached.
        assertTrue(owner.canStartWake())
        assertTrue(owner.startWake(2_000))
        recorder.recordings.first { it == 1 }
        assertEquals(2_000L, recorder.activities.single().silenceMs)
        recorder.finish()
        socket.submits.first { it.size == 1 }
        // It has gone out: standby stopping now leaves it to be answered.
        owner.onStandbyStopped()
        assertNotEquals(VoicePhase.Off, owner.chat.value.phase)
        assertEquals(0, userVoice.releaseCalls)
        socket.reply("Done.")
        owner.chat.first { it.phase == VoicePhase.Off }
        assertEquals(listOf("Done."), gw.speakBodies.value)
        assertEquals(1, recorder.recordings.value, "one request, and nothing recorded after it")
        assertEquals(0, recorder.listensOver.value)
        assertEquals(1, userVoice.releaseCalls, "the voice service hold is let go with the chat")
        assertEquals(listOf("Turn the lights down"), host.session.value?.state?.value?.messages.orEmpty().filterIsInstance<ChatMessage.User>().map { it.text })
    }

    @Test
    fun aChatTheGatewayHasNoRowForIsNeverWokenIntoBeingMadeAgain() = runTest(timeout = 10.seconds) {
        // A new chat whose first prompt the gateway turned down: made on the socket, but with no row behind it.
        val socket = WakeFixtures.Socket()
        val gw = WakeFixtures.Gateway(backgroundScope)
        val tokens = NativeTokens(InMemoryKeyValueStore())
        val auth = AuthApi(gw.client, PersistentCookiesStorage(InMemoryKeyValueStore()), tokens)
        val connection = GatewayConnection(auth, { _, _ -> socket }, backgroundScope)
        val host = ChatHost(connection, SessionsApi(gw.client), backgroundScope)
        val gateways = GatewayRepository(InMemoryKeyValueStore())
        val settings = SettingsStore(InMemoryKeyValueStore(), backgroundScope)
        settings.update { it.copy(phoneWake = true, phoneWakeBackground = true, wakePhrases = "nova") }
        settings.settings.first { it?.phoneWakeBackground == true }
        gateways.save(SavedGateway(WakeFixtures.gateway.value))
        tokens.set(WakeFixtures.gateway, NativeSession(accessToken = "access-1", refreshToken = "refresh-1"))
        host.open(WakeFixtures.gateway, storedSessionId = null, title = null)
        connection.start(WakeFixtures.gateway)
        connection.state.first { it is ConnectionState.Connected }
        val session = host.session.value!!
        socket.refusePrompts = true
        assertFalse(session.send("first"))
        assertEquals(1, socket.methods.count { it == "session.create" })
        assertFalse(session.resumable)
        val recorder = WakeFixtures.Recorder()
        val userVoice = FakeVoiceKeepAlive(admit = true)
        val standby = MutableStateFlow(true)
        val owner = PhoneBackgroundVoiceOwner(
            host = host,
            gateways = gateways,
            auth = auth,
            connection = connection,
            settings = settings,
            audio = gw.audio,
            recorder = recorder,
            player = FakePlayer(),
            appScope = backgroundScope,
            keepAlive = BackgroundWakeVoiceKeepAlive(userVoice, standby, { userVoice.admitted }),
            speechStreams = { _, _ -> null },
            standbyArmed = standby,
            canPlaySpeech = { true },
            dispatcher = StandardTestDispatcher(testScheduler),
        )

        // The wake phrase doesn't take it: attaching would make the chat again.
        assertFalse(owner.canStartWake())
        assertFalse(owner.startWake(2_000))
        runCurrent()
        assertEquals(0, recorder.recordings.value)
        assertEquals(1, socket.methods.count { it == "session.create" }, "no second chat is made")
    }

    @Test
    fun aChatTheGatewayTurnsDownAsItOpensIsNeverWoken() = runTest(timeout = 10.seconds) {
        // The chat open in the app was deleted elsewhere: opening it again, the gateway turns it down.
        val socket = WakeFixtures.Socket().apply { refuseResume = true }
        val gw = WakeFixtures.Gateway(backgroundScope)
        val tokens = NativeTokens(InMemoryKeyValueStore())
        val auth = AuthApi(gw.client, PersistentCookiesStorage(InMemoryKeyValueStore()), tokens)
        val connection = GatewayConnection(auth, { _, _ -> socket }, backgroundScope)
        val host = ChatHost(connection, SessionsApi(gw.client), backgroundScope)
        val gateways = GatewayRepository(InMemoryKeyValueStore())
        val settings = SettingsStore(InMemoryKeyValueStore(), backgroundScope)
        settings.update { it.copy(phoneWake = true, phoneWakeBackground = true, wakePhrases = "nova") }
        settings.settings.first { it?.phoneWakeBackground == true }
        gateways.save(SavedGateway(WakeFixtures.gateway.value))
        tokens.set(WakeFixtures.gateway, NativeSession(accessToken = "access-1", refreshToken = "refresh-1"))
        host.open(WakeFixtures.gateway, storedSessionId = "deleted-1", title = "Work")
        connection.start(WakeFixtures.gateway)
        connection.state.first { it is ConnectionState.Connected }
        val session = host.session.value!!
        session.state.first { it.attachment is Attachment.Failed }
        val recorder = WakeFixtures.Recorder()
        val userVoice = FakeVoiceKeepAlive(admit = true)
        val standby = MutableStateFlow(true)
        val owner = PhoneBackgroundVoiceOwner(
            host = host,
            gateways = gateways,
            auth = auth,
            connection = connection,
            settings = settings,
            audio = gw.audio,
            recorder = recorder,
            player = FakePlayer(),
            appScope = backgroundScope,
            keepAlive = BackgroundWakeVoiceKeepAlive(userVoice, standby, { userVoice.admitted }),
            speechStreams = { _, _ -> null },
            standbyArmed = standby,
            canPlaySpeech = { true },
            dispatcher = StandardTestDispatcher(testScheduler),
        )

        assertFalse(owner.canStartWake(), "the wake phrase doesn't take a chat the gateway turned down")
        assertFalse(owner.startWake(2_000))
        assertFalse(owner.canStartWake(sustained = true))
        assertFalse(owner.startWake(2_000, sustained = true))
        runCurrent()
        assertEquals(0, recorder.recordings.value)
        assertTrue(socket.submits.value.isEmpty(), "nothing is sent")
        assertEquals(0, socket.methods.count { it == "session.create" }, "nor is a chat made in its place")
    }

    @Test
    fun aRememberedChatIsWokenOnlyOnceTheGatewayHasTakenIt() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        // Out of view the link was let go: the remembered chat isn't attached, so nothing starts in it yet.
        val detached = createFixture(dispatcher, attached = false)
        assertFalse(detached.owner.startWake(2_500))
        runCurrent()
        assertEquals(0, detached.recorder.calls)
        // Asked before the claim, the link is made again and the chat attached: then it starts.
        assertTrue(detached.owner.canStartWake())
        assertTrue(detached.owner.startWake(2_500))
        runCurrent()
        assertEquals(1, detached.recorder.calls)
        detached.owner.voice.stopChat()
        runCurrent()

        // The gateway slow to take it (still attaching): it isn't woken.
        val attaching = createFixture(dispatcher, socket = WakeFixtures.Socket().apply { holdResume = true }, attached = false)
        assertFalse(attaching.owner.canStartWake(), "not attached in time")
        assertEquals(Attachment.Attaching, attaching.host.session.value!!.state.value.attachment)
        assertFalse(attaching.owner.startWake(2_500))
        runCurrent()
        assertEquals(0, attaching.recorder.calls)
    }

    @Test
    fun aPhoneThatCantStartSaysSoBeforeItClaims() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        // Signed out (no stored login): it can't start, so it doesn't take the utterance the watch may start on.
        val signedOut = createFixture(dispatcher)
        signedOut.tokens.set(signedOut.gateway, null)
        assertFalse(signedOut.owner.canStartWake())
        // Signed in to another gateway since: the same.
        val wrongGateway = createFixture(dispatcher)
        wrongGateway.gateways.save(SavedGateway("https://other.example"))
        assertFalse(wrongGateway.owner.canStartWake())
        // Signed in, its chat attached: it can.
        assertTrue(createFixture(dispatcher).owner.canStartWake())
    }

    @Test
    fun optOutCancelsAnUnsentCaptureTheVoiceServiceHolds() = runTest {
        val f = createFixture(StandardTestDispatcher(testScheduler), admitUserVoiceService = true)
        assertTrue(f.owner.startWake(2_500))
        runCurrent()
        assertTrue(f.bridgeKeepAlive.isPromotedToUserVoice)
        assertTrue(f.recorder.recording)

        f.settings.update { it.copy(phoneWakeBackground = false) }
        advanceTimeBy(251)
        runCurrent()
        assertEquals(VoicePhase.Off, f.owner.chat.value.phase)
        assertFalse(f.recorder.recording)
        assertEquals(1, f.userVoiceKeepAlive.releaseCalls)
        assertTrue(f.userPrompts().isEmpty())
    }

    @Test
    fun stopOnStandbyEndsConnectingLiveButLeavesAStartedOne() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        fun settle() = repeat(5) {
            runCurrent()
            advanceTimeBy(100)
        }

        // Still connecting: not accepted yet, so Stop ends it though the voice service holds it.
        val connectingCall = FakeLiveCall()
        val connecting = createFixture(dispatcher, admitUserVoiceService = true, liveCall = connectingCall)
        assertTrue(connecting.owner.startWake(2_500))
        settle()
        assertTrue(connectingCall.connected)
        assertTrue(connecting.owner.chat.value.live)
        assertEquals(0, connecting.recorder.calls, "a live call opens no recording")
        assertTrue(connecting.bridgeKeepAlive.isPromotedToUserVoice)
        connecting.owner.onStandbyStopped()
        runCurrent()
        assertEquals(VoicePhase.Off, connecting.owner.chat.value.phase)
        assertTrue(connectingCall.closed)
        assertEquals(1, connecting.userVoiceKeepAlive.releaseCalls)

        // Genuinely started: Stop leaves it, and its voice service hold, alone.
        val startedCall = FakeLiveCall()
        val started = createFixture(dispatcher, admitUserVoiceService = true, liveCall = startedCall)
        assertTrue(started.owner.startWake(2_500))
        settle()
        startedCall.start()
        settle()
        started.owner.onStandbyStopped()
        settle()
        assertNotEquals(VoicePhase.Off, started.owner.chat.value.phase, "a started Live call is not stopped by standby Stop")
        assertTrue(started.owner.chat.value.live)
        assertFalse(startedCall.closed)
        assertEquals(0, started.userVoiceKeepAlive.releaseCalls)

        started.owner.voice.stopChat()
        runCurrent()
        assertTrue(startedCall.closed)
    }

    @Test
    fun asynchronouslyDeniedPromotionLeavesCaptureBoundToActualStandby() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val f = createFixture(dispatcher, admitUserVoiceService = true, admissionPending = true)
        assertTrue(f.owner.startWake(2_500))
        runCurrent()
        assertEquals(1, f.recorder.calls)
        assertFalse(f.bridgeKeepAlive.isPromotedToUserVoice, "queued is not admitted")
        f.userVoiceKeepAlive.denyPending()
        runCurrent()
        assertNotEquals(VoicePhase.Off, f.owner.chat.value.phase, "admitted wake standby still backs capture")
        f.owner.onStandbyStopped()
        runCurrent()
        assertEquals(VoicePhase.Off, f.owner.chat.value.phase)
    }

    @Test
    fun micRevocationWithoutASettingsOrScreenTransitionCancelsOnlyThePendingRecording() = runTest {
        var micAllowed = true
        val f = createFixture(StandardTestDispatcher(testScheduler), canRecord = { micAllowed })
        assertTrue(f.owner.startWake(2_500))
        runCurrent()
        assertEquals(1, f.recorder.calls)
        micAllowed = false
        advanceTimeBy(251)
        runCurrent()
        assertEquals(VoicePhase.Off, f.owner.chat.value.phase)
        assertFalse(f.owner.startWake(2_500))
    }

    @Test
    fun refusesUnknownStaleUnauthenticatedOrLockedProvenanceWithoutInventingChat() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)

        // No open chat in ChatHost: refuses and never invents a chat.
        val noChat = createFixture(dispatcher)
        noChat.host.close()
        runCurrent()
        assertNull(noChat.host.session.value)
        assertFalse(noChat.owner.startWake(2_500))
        runCurrent()
        assertNull(noChat.host.session.value)
        assertEquals(0, noChat.recorder.calls)

        // Draft chat with null storedSessionId: refuses instead of creating a new session on gateway.
        val draft = createFixture(dispatcher)
        draft.host.open(draft.gateway, storedSessionId = null, title = null)
        runCurrent()
        assertFalse(draft.owner.startWake(2_500))
        runCurrent()
        assertEquals(0, draft.recorder.calls)

        // Stale account/profile ownerVersion: refuses.
        val staleOwner = createFixture(dispatcher)
        staleOwner.host.invalidateOwner()
        assertFalse(staleOwner.owner.startWake(2_500))
        runCurrent()
        assertEquals(0, staleOwner.recorder.calls)

        // Mismatched current gateway: refuses.
        val wrongGateway = createFixture(dispatcher)
        wrongGateway.gateways.save(SavedGateway("https://other.example"))
        assertTrue(wrongGateway.owner.startWake(2_500))
        runCurrent()
        assertEquals(VoicePhase.Off, wrongGateway.owner.chat.value.phase)
        assertEquals(0, wrongGateway.recorder.calls)

        // Signed out (no stored token/cookie): refuses.
        val signedOut = createFixture(dispatcher)
        signedOut.tokens.set(signedOut.gateway, null)
        assertTrue(signedOut.owner.startWake(2_500))
        runCurrent()
        assertEquals(VoicePhase.Off, signedOut.owner.chat.value.phase)
        assertEquals(0, signedOut.recorder.calls)

        // Locked device: refuses.
        val locked = createFixture(dispatcher, locked = true)
        assertFalse(locked.owner.startWake(2_500))
        runCurrent()
        assertEquals(0, locked.recorder.calls)
    }
}
