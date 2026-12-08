package dev.hermeskotlin.ui.voice

import dev.hermeskotlin.core.auth.AuthApi
import dev.hermeskotlin.core.auth.PersistentCookiesStorage
import dev.hermeskotlin.core.chat.Attachment
import dev.hermeskotlin.core.chat.ChatHost
import dev.hermeskotlin.core.chat.ChatSession
import dev.hermeskotlin.core.chat.LastChat
import dev.hermeskotlin.core.chat.LastChatStore
import dev.hermeskotlin.core.connection.GatewayConnection
import dev.hermeskotlin.core.gateway.GatewayRepository
import dev.hermeskotlin.core.gateway.GatewayUrl
import dev.hermeskotlin.core.gateway.SavedGateway
import dev.hermeskotlin.core.network.createHttpClient
import dev.hermeskotlin.core.sessions.SessionsApi
import dev.hermeskotlin.core.settings.SettingsStore
import dev.hermeskotlin.core.storage.InMemoryKeyValueStore
import dev.hermeskotlin.core.voice.AudioApi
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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Behavioral tests for app-scoped background headset Talk without an Activity or screen ViewModel,
 * covering hidden start/finish on quiet samples, foreground-to-locked handoff, busy consumption,
 * deduplication across foreground and background, explicit End, precedence, and scope/refusal fail-closed guards.
 */
class HeadsetBackgroundTalkTest {

    private val gateway = GatewayUrl.parse("https://hermes.example.ts.net")
    private val otherGateway = GatewayUrl.parse("https://other.example.ts.net")
    private val json = headersOf(HttpHeaders.ContentType, "application/json")

    @BeforeTest
    fun setUp() {
        VoiceButton.reset()
    }

    @AfterTest
    fun tearDown() {
        VoiceButton.reset()
    }

    /**
     * Captures a quiet valid sample: never calls [onSpeech] (so `hearing` stays false), waits until [finish] is
     * invoked, and then returns a valid recording (`heardSpeech = true`).
     */
    private class QuietManualRecorder(private val cancelDrain: CompletableDeferred<Unit>? = null) : VoiceRecorder {
        var recordings = 0
        var finishes = 0
        var cancelled = 0
        val started = Channel<Int>(Channel.UNLIMITED)
        private var finishGate = CompletableDeferred<Unit>()

        override suspend fun record(activity: VoiceActivity, onLevel: (Float) -> Unit, onSpeech: () -> Unit): Recording {
            val number = ++recordings
            finishGate = CompletableDeferred()
            onLevel(0.01f)
            started.send(number)
            try {
                finishGate.await()
            } catch (e: CancellationException) {
                cancelled++
                if (cancelDrain != null) withContext(NonCancellable) { cancelDrain.await() }
                throw e
            }
            return Recording(byteArrayOf(1, 2, 3, 4), "audio/wav", heardSpeech = true)
        }

        override fun finish() {
            finishes++
            finishGate.complete(Unit)
        }
    }

    private class FakePlayer(private val hold: Boolean = false) : SpeechPlayer {
        val started = Channel<String>(Channel.UNLIMITED)
        override suspend fun play(audio: SpokenAudio) {
            started.send(audio.bytes.decodeToString())
            if (hold) awaitCancellation()
        }
    }

    private class FakeKeepAlive(var grants: Boolean = true) : VoiceKeepAlive {
        var holding = false
        var holds = 0
        var releases = 0
        var onEnd: (() -> Unit)? = null
        var onLost: (() -> Unit)? = null

        override fun hold(onEnd: () -> Unit, onLost: () -> Unit): Boolean {
            holds++
            this.onEnd = onEnd
            this.onLost = onLost
            holding = grants
            return grants
        }

        override fun release() {
            releases++
            holding = false
        }
    }

    private class FakeAudioGate(
        var micPermission: Boolean = true,
        var competingAudio: Boolean = false,
        var grantsFocus: Boolean = true,
    ) : BackgroundTalkAudioGate {
        var focusHeld = false
        var focusAcquires = 0
        var focusReleases = 0
        var onFocusLost: (() -> Unit)? = null

        override fun hasMicrophonePermission(): Boolean = micPermission

        override fun competingAudioActive(): Boolean = competingAudio

        override fun acquireFocus(onFocusLost: () -> Unit): Boolean {
            focusAcquires++
            if (!grantsFocus) return false
            focusHeld = true
            this.onFocusLost = onFocusLost
            return true
        }

        override fun releaseFocus() {
            if (!focusHeld) return
            focusHeld = false
            focusReleases++
            onFocusLost = null
        }

        fun loseFocus() {
            val callback = onFocusLost
            releaseFocus()
            callback?.invoke()
        }
    }

    @OptIn(ExperimentalEncodingApi::class)
    private fun audioApi(
        transcript: String,
        transcribes: MutableList<String>,
        dispatcher: CoroutineDispatcher,
        transcribeGate: CompletableDeferred<Unit>? = null,
    ): AudioApi = AudioApi(
        createHttpClient(
            MockEngine(
                MockEngineConfig().apply {
                    this.dispatcher = dispatcher
                    addHandler { request ->
                        when (request.url.encodedPath) {
                            "/api/audio/transcribe" -> {
                                transcribes += request.url.encodedPath
                                transcribeGate?.await()
                                respond("""{"ok":true,"transcript":"$transcript"}""", HttpStatusCode.OK, json)
                            }
                            "/api/audio/speak" -> {
                                val data = Base64.encode("reply".encodeToByteArray())
                                respond("""{"data_url":"data:audio/mpeg;base64,$data","mime_type":"audio/mpeg"}""", HttpStatusCode.OK, json)
                            }
                            else -> respond("""{"ok":true}""", HttpStatusCode.OK, json)
                        }
                    }
                },
            ),
            PersistentCookiesStorage(InMemoryKeyValueStore()),
        ),
    )

    private class TalkHarness(
        val host: ChatHost,
        val gateways: GatewayRepository,
        val connection: GatewayConnection,
        val settings: SettingsStore,
        val recorder: QuietManualRecorder,
        val player: FakePlayer,
        val keeper: FakeKeepAlive,
        val audioGate: FakeAudioGate,
        val voice: VoiceController,
        val controller: BackgroundTalkController,
        val transcribes: MutableList<String>,
        var authorized: Boolean = true,
        var foregroundVisible: Boolean = false,
        var watchCallActive: Boolean = false,
        var readAloudActive: Boolean = false,
        var dictationActive: Boolean = false,
        var allowedProfile: Boolean = true,
    )

    private suspend fun TestScope.createHarness(
        transcript: String = "Stop.",
        transcribeGate: CompletableDeferred<Unit>? = null,
        openStoredSessionId: String? = "session-eligible",
        profile: String? = null,
        phoneLive: Boolean = false,
        authorized: Boolean = true,
        socket: TalkFixtures.Socket? = null,
        cancelDrain: CompletableDeferred<Unit>? = null,
    ): TalkHarness {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val store = InMemoryKeyValueStore()
        val cookies = PersistentCookiesStorage(store)
        val http = createHttpClient(
            MockEngine(
                MockEngineConfig().apply {
                    this.dispatcher = dispatcher
                    addHandler { request ->
                        val body = if (request.url.encodedPath == "/api/auth/ws-ticket") {
                            """{"ticket":"T","ttl_seconds":30}"""
                        } else {
                            """{"messages":[]}"""
                        }
                        respond(body, HttpStatusCode.OK, json)
                    }
                },
            ),
            cookies,
        )
        val connection = GatewayConnection(AuthApi(http, cookies), { _, _ -> socket ?: error("not connecting") }, backgroundScope)
        if (socket != null) connection.start(gateway)
        val sessions = SessionsApi(http)
        val host = ChatHost(connection, sessions, backgroundScope)
        val gateways = GatewayRepository(store)
        gateways.save(SavedGateway(gateway.value))
        val settings = SettingsStore(store, backgroundScope)
        settings.update { it.copy(phoneLive = phoneLive) }
        val transcribes = mutableListOf<String>()
        val recorder = QuietManualRecorder(cancelDrain)
        val player = FakePlayer()
        val keeper = FakeKeepAlive(grants = true)
        val audioGate = FakeAudioGate()
        val voice = VoiceController(
            audio = audioApi(transcript, transcribes, dispatcher, transcribeGate),
            recorder = recorder,
            player = player,
            scope = backgroundScope,
            appScope = backgroundScope,
            keepAlive = keeper,
        )
        lateinit var harness: TalkHarness
        val controller = BackgroundTalkController(
            host = host,
            gateways = gateways,
            connection = connection,
            settings = settings,
            voice = voice,
            audioGate = audioGate,
            scope = backgroundScope,
            isAuthorized = { harness.authorized },
            isForegroundVisible = { harness.foregroundVisible },
            isWatchCallActive = { harness.watchCallActive },
            isReadAloudActive = { harness.readAloudActive },
            isDictationActive = { harness.dictationActive },
            isProfileAllowed = { harness.allowedProfile },
        )
        harness = TalkHarness(
            host = host,
            gateways = gateways,
            connection = connection,
            settings = settings,
            recorder = recorder,
            player = player,
            keeper = keeper,
            audioGate = audioGate,
            voice = voice,
            controller = controller,
            transcribes = transcribes,
            authorized = authorized,
        )
        if (openStoredSessionId != null) {
            host.open(gateway, openStoredSessionId, "Eligible chat", profile)
        }
        controller.start()
        testScheduler.runCurrent()
        return harness
    }

    @Test
    fun hiddenPressWithoutViewModelStartsTalkSubmitsQuietSampleOnceAndAllowsNextPress() = runTest {
        val h = createHarness()

        assertTrue(h.controller.sessionShouldBeActive)
        assertEquals(0, h.recorder.recordings, "Standby must not open the microphone")
        assertFalse(h.audioGate.focusHeld, "Standby must not hold audio focus")
        assertFalse(h.keeper.holding, "Standby must not hold microphone foreground service")

        val startDown = h.controller.onPress(down = true, repeat = 0, downTime = 1_000L, device = 7)
        val startUp = h.controller.onPress(down = false, repeat = 0, downTime = 1_000L, device = 7)

        assertTrue(startDown)
        assertTrue(startUp)
        assertEquals(1, h.recorder.started.receive())
        assertEquals(VoicePhase.Listening, h.voice.chat.value.phase)
        assertTrue(h.voice.chat.value.manual)
        assertFalse(h.voice.chat.value.hearing)
        assertTrue(h.keeper.holding)
        assertTrue(h.audioGate.focusHeld)

        val sendDown = h.controller.onPress(down = true, repeat = 0, downTime = 2_000L, device = 7)
        val sendUp = h.controller.onPress(down = false, repeat = 0, downTime = 2_000L, device = 7)

        assertTrue(sendDown)
        assertTrue(sendUp)
        h.voice.chat.first { it.phase == VoicePhase.Off }
        testScheduler.runCurrent()
        assertEquals(1, h.recorder.finishes)
        assertEquals(1, h.transcribes.size)
        assertEquals(1, h.recorder.recordings, "Must not auto-listen after turn completes")
        assertFalse(h.keeper.holding, "Microphone foreground hold must release after turn")
        assertFalse(h.audioGate.focusHeld, "Transient audio focus must release after turn")

        // A later independent press starts a fresh recording without any auto-listen in between.
        assertTrue(h.controller.onPress(down = true, repeat = 0, downTime = 4_000L, device = 7))
        assertEquals(2, h.recorder.started.receive())
        assertEquals(VoicePhase.Listening, h.voice.chat.value.phase)
        h.controller.stop()
    }

    @Test
    fun hiddenSecondPressFinishesForegroundStartedRecordingAfterScreenLocks() = runTest {
        val h = createHarness()
        val fgRecorder = QuietManualRecorder()
        val fgVoice = VoiceController(
            audio = audioApi("Stop.", h.transcribes, StandardTestDispatcher(testScheduler)),
            recorder = fgRecorder,
            player = FakePlayer(),
            scope = backgroundScope,
            appScope = backgroundScope,
            keepAlive = h.keeper,
        )
        val session = h.host.session.value!!
        val owner = Any()
        VoiceButton.bind(owner, fgVoice, canStart = { true }) {
            fgVoice.startChat(session, gateway, profile = null, mode = VoiceMode.Manual)
        }
        h.foregroundVisible = true
        VoiceButton.resumed(owner, true)

        assertTrue(VoiceButton.press(down = true, repeat = 0, downTime = 1_000L, device = 9))
        assertTrue(VoiceButton.press(down = false, repeat = 0, downTime = 1_000L, device = 9))
        assertEquals(1, fgRecorder.started.receive())
        assertEquals(VoicePhase.Listening, fgVoice.chat.value.phase)

        // Screen locks mid-recording: Activity pauses/stops while Talk stays held by VoiceKeepAlive.
        VoiceButton.resumed(owner, false)
        h.foregroundVisible = false
        fgVoice.onBackground()
        assertEquals(VoicePhase.Listening, fgVoice.chat.value.phase)
        assertTrue(h.keeper.holding)

        // Second press delivered via the app-scoped background entry finishes the active recording once.
        val finishDown = h.controller.onPress(down = true, repeat = 0, downTime = 2_500L, device = 9)
        val finishUp = h.controller.onPress(down = false, repeat = 0, downTime = 2_500L, device = 9)

        assertTrue(finishDown)
        assertTrue(finishUp)
        fgVoice.chat.first { it.phase == VoicePhase.Off }
        testScheduler.runCurrent()
        assertEquals(1, fgRecorder.finishes)
        assertEquals(1, h.transcribes.size)
        assertEquals(1, fgRecorder.recordings)
        assertEquals(0, h.recorder.recordings, "Must reuse the active foreground Talk turn rather than starting a second one")
        h.controller.stop()
    }

    @Test
    fun busyKeyIsConsumedWhileHiddenTalkOwnsItWithoutDuplicateSubmit() = runTest {
        val gate = CompletableDeferred<Unit>()
        val h = createHarness(transcribeGate = gate)

        assertTrue(h.controller.onPress(down = true, repeat = 0, downTime = 1_000L, device = 5))
        assertEquals(1, h.recorder.started.receive())
        assertTrue(h.controller.onPress(down = true, repeat = 0, downTime = 2_000L, device = 5))
        h.voice.chat.first { it.phase == VoicePhase.Transcribing }

        val busyDown = h.controller.onPress(down = true, repeat = 0, downTime = 3_000L, device = 5)
        val busyUp = h.controller.onPress(down = false, repeat = 0, downTime = 3_000L, device = 5)

        assertTrue(busyDown)
        assertTrue(busyUp)
        assertEquals(1, h.recorder.finishes)
        assertEquals(1, h.recorder.recordings)

        gate.complete(Unit)
        h.voice.chat.first { it.phase == VoicePhase.Off }
        testScheduler.runCurrent()
        h.controller.stop()
    }

    @Test
    fun pressDeduplicationSpansForegroundAndBackgroundWithoutSuppressingNextPress() = runTest {
        val h = createHarness()
        val fgRecorder = QuietManualRecorder()
        val fgVoice = VoiceController(
            audio = audioApi("Stop.", h.transcribes, StandardTestDispatcher(testScheduler)),
            recorder = fgRecorder,
            player = FakePlayer(),
            scope = backgroundScope,
            appScope = backgroundScope,
            keepAlive = h.keeper,
        )
        val session = h.host.session.value!!
        val owner = Any()
        VoiceButton.bind(owner, fgVoice, canStart = { true }) {
            fgVoice.startChat(session, gateway, profile = null, mode = VoiceMode.Manual)
        }
        h.foregroundVisible = true
        VoiceButton.resumed(owner, true)

        // Foreground takes the initial press; duplicate delivery of the same press to background must not submit it.
        assertTrue(VoiceButton.press(down = true, repeat = 0, downTime = 4_000L, device = 3))
        assertEquals(1, fgRecorder.started.receive())
        assertTrue(h.controller.onPress(down = true, repeat = 0, downTime = 4_000L, device = 3))
        assertTrue(h.controller.onPress(down = true, repeat = 1, downTime = 4_000L, device = 3))
        assertTrue(h.controller.onPress(down = false, repeat = 0, downTime = 4_000L, device = 3))
        assertEquals(0, fgRecorder.finishes)

        // Independent subsequent press submits once even after the UI hides.
        VoiceButton.resumed(owner, false)
        h.foregroundVisible = false
        fgVoice.onBackground()
        assertTrue(h.controller.onPress(down = true, repeat = 0, downTime = 5_000L, device = 3))
        assertTrue(VoiceButton.press(down = false, repeat = 0, downTime = 5_000L, device = 3))
        fgVoice.chat.first { it.phase == VoicePhase.Off }
        testScheduler.runCurrent()
        assertEquals(1, fgRecorder.finishes)
        assertEquals(1, h.transcribes.size)
        h.controller.stop()
    }

    @Test
    fun explicitEndDiscardsHiddenRecordingWithoutSubmittingAndReleasesResources() = runTest {
        val h = createHarness(transcript = "never used")

        assertTrue(h.controller.onPress(down = true, repeat = 0, downTime = 1_000L, device = 6))
        assertEquals(1, h.recorder.started.receive())
        h.controller.end()

        h.voice.chat.first { it.phase == VoicePhase.Off }
        testScheduler.runCurrent()
        assertEquals(1, h.recorder.cancelled)
        assertEquals(0, h.recorder.finishes)
        assertEquals(0, h.transcribes.size)
        assertEquals(1, h.recorder.recordings)
        assertFalse(h.keeper.holding)
        assertFalse(h.audioGate.focusHeld)
        h.controller.stop()
    }

    @Test
    fun endRetiresHiddenOwnerBeforeRecorderDrainsAndNeverReopensALegacyQuestion() = runTest {
        val socket = TalkFixtures.Socket()
        val drain = CompletableDeferred<Unit>()
        val h = createHarness(transcript = "Dim the lights", openStoredSessionId = "stored-9", socket = socket, cancelDrain = drain)
        val session = h.host.session.value!!
        session.state.first { it.attachment is Attachment.Attached }
        assertFalse(session.usesCanonicalControls())
        assertEquals("stored-9", h.controller.verifiedTarget()?.storedSessionId)
        fun press(time: Long) = h.controller.onPress(down = true, repeat = 0, downTime = time, device = 19)
        try {
            assertTrue(press(40_000L))
            assertEquals(1, h.recorder.started.receive())
            socket.event("approval.request", """{"prompt_id":"legacy-question","description":"Dim the lights?"}""")
            session.state.first { it.inputRequests.singleOrNull()?.id == "legacy-question" }

            h.controller.end()
            assertEquals(VoicePhase.Off, h.voice.chat.value.phase, "End is terminal even while native capture drains")
            assertFalse(h.controller.active.value)
            assertNull(VoiceChats.activeManual)
            assertFalse(h.audioGate.focusHeld)
            assertTrue(press(40_000L), "Late duplicate does not act as Send or as a new start")
            h.voice.sendNow()
            testScheduler.runCurrent()
            assertEquals(1, h.recorder.cancelled)
            drain.complete(Unit)
            testScheduler.runCurrent()
            assertEquals(0, h.recorder.finishes)
            assertEquals(1, h.recorder.recordings)
            assertTrue(h.transcribes.isEmpty())
            assertNull(h.player.started.tryReceive().getOrNull(), "The legacy question must not reopen and speak")
            assertTrue(socket.submits.value.isEmpty())
            assertFalse(h.keeper.holding)
            assertEquals("legacy-question", session.state.value.inputRequests.single().id, "End does not erase a server question")

            socket.event("approval.cancelled", """{"prompt_id":"legacy-question"}""")
            session.state.first { it.inputRequests.isEmpty() }
            assertTrue(press(40_100L), "A deliberate new press can start on the same still-verified session")
            assertEquals(2, h.recorder.started.receive())
            assertTrue(press(40_200L))
            assertTrue(press(40_200L))
            val submitted = socket.submits.first { it.isNotEmpty() }.single()
            assertTrue("Dim the lights" in submitted)
            assertTrue("rt9" in submitted)
            assertFalse("session.create" in socket.methods)
            socket.reply("Dimmed.")
            assertEquals("reply", h.player.started.receive())
            h.voice.chat.first { it.phase == VoicePhase.Ready }
            assertEquals(1, h.recorder.finishes)
            assertEquals(1, h.transcribes.size)
            assertEquals(1, socket.submits.value.size)
        } finally {
            drain.complete(Unit)
            h.controller.stop()
        }
    }

    @Test
    fun notificationEndDiscardsPendingTranscriptButDoesNotInterruptAcceptedGatewayWork() = runTest {
        val socket = TalkFixtures.Socket()
        val transcribe = CompletableDeferred<Unit>()
        val h = createHarness("Dim the lights", transcribe, openStoredSessionId = "stored-9", socket = socket)
        h.host.session.value!!.state.first { it.attachment is Attachment.Attached }
        assertTrue(h.controller.onPress(true, 0, 41_000L, 20))
        assertEquals(1, h.recorder.started.receive())
        assertTrue(h.controller.onPress(true, 0, 41_100L, 20))
        testScheduler.runCurrent()
        assertEquals(VoicePhase.Transcribing, h.voice.chat.value.phase)
        assertEquals(1, h.transcribes.size)
        h.keeper.onEnd!!.invoke()
        assertEquals(VoicePhase.Off, h.voice.chat.value.phase)
        assertFalse(h.controller.active.value)
        assertFalse(h.audioGate.focusHeld)
        transcribe.complete(Unit)
        testScheduler.runCurrent()
        assertTrue(socket.submits.value.isEmpty())
        assertFalse(h.keeper.holding)
        assertEquals(1, h.recorder.recordings)

        // Once the gateway has accepted a distinct request, End closes local Talk without cancelling that work.
        assertTrue(h.controller.onPress(true, 0, 41_200L, 20))
        assertEquals(2, h.recorder.started.receive())
        assertTrue(h.controller.onPress(true, 0, 41_300L, 20))
        val accepted = socket.submits.first { it.isNotEmpty() }.single()
        assertTrue("Dim the lights" in accepted)
        val session = h.host.session.value!!
        session.state.first { it.running }
        h.keeper.onEnd!!.invoke()
        testScheduler.runCurrent()
        assertEquals(VoicePhase.Off, h.voice.chat.value.phase)
        assertFalse(h.keeper.holding)
        assertTrue(session.state.value.running)
        assertFalse("session.interrupt" in socket.methods)
        socket.reply("Dimmed after End.")
        session.state.first { !it.running }
        assertEquals(1, socket.submits.value.size)
        assertNull(h.player.started.tryReceive().getOrNull(), "A late reply is not spoken by the ended owner")
        h.controller.stop()
    }

    @Test
    fun readyPhaseAcceptsNextPressInForegroundAndExplicitEndLeavesNoAutoListen() = runTest {
        val transcribes = mutableListOf<String>()
        val recorder = QuietManualRecorder()
        val keeper = FakeKeepAlive(grants = true)
        val voice = VoiceController(
            audio = audioApi("Stop.", transcribes, StandardTestDispatcher(testScheduler)),
            recorder = recorder,
            player = FakePlayer(),
            scope = backgroundScope,
            appScope = backgroundScope,
            keepAlive = keeper,
        )
        val store = InMemoryKeyValueStore()
        val cookies = PersistentCookiesStorage(store)
        val http = createHttpClient(MockEngine { error("no REST in this test") }, cookies)
        val connection = GatewayConnection(AuthApi(http, cookies), { _, _ -> error("not connecting") }, backgroundScope)
        val session = ChatSession(gateway, "session-eligible", "Eligible chat", connection, SessionsApi(http), backgroundScope)
        val owner = Any()
        VoiceButton.bind(owner, voice, canStart = { true }) {
            voice.startChat(session, gateway, profile = null, mode = VoiceMode.Manual)
        }
        VoiceButton.resumed(owner, true)

        assertTrue(VoiceButton.press(down = true, repeat = 0, downTime = 100L, device = 1))
        assertEquals(1, recorder.started.receive())
        voice.end()
        voice.chat.first { it.phase == VoicePhase.Ready }
        assertEquals(1, recorder.recordings)
        assertEquals(0, transcribes.size)

        // Ready accepts the next press to begin recording again.
        assertTrue(VoiceButton.press(down = true, repeat = 0, downTime = 200L, device = 1))
        assertEquals(2, recorder.started.receive())
        assertEquals(VoicePhase.Listening, voice.chat.value.phase)
        voice.stopChat()
        voice.chat.first { it.phase == VoicePhase.Off }
        testScheduler.runCurrent()
        assertFalse(keeper.holding)
    }

    @Test
    fun phoneLiveCallsReadAloudDictationCompetingPlaybackAndFocusLossKeepPrecedence() = runTest {
        val h = createHarness()

        // Phone Live ON has precedence.
        h.settings.update { it.copy(phoneLive = true) }
        testScheduler.runCurrent()
        assertFalse(h.controller.sessionShouldBeActive)
        assertFalse(h.controller.onPress(down = true, repeat = 0, downTime = 6_000L, device = 2))
        h.settings.update { it.copy(phoneLive = false) }
        testScheduler.runCurrent()

        // Watch call has precedence.
        h.watchCallActive = true
        assertFalse(h.controller.sessionShouldBeActive)
        assertFalse(h.controller.onPress(down = true, repeat = 0, downTime = 6_100L, device = 2))
        h.watchCallActive = false

        // Read aloud has precedence.
        h.readAloudActive = true
        assertFalse(h.controller.sessionShouldBeActive)
        assertFalse(h.controller.onPress(down = true, repeat = 0, downTime = 6_200L, device = 2))
        h.readAloudActive = false

        // Active dictation on another controller has precedence.
        val dictRecorder = QuietManualRecorder()
        val otherVoice = VoiceController(
            audio = audioApi("unused", mutableListOf(), StandardTestDispatcher(testScheduler)),
            recorder = dictRecorder,
            player = FakePlayer(hold = true),
            scope = backgroundScope,
            appScope = backgroundScope,
        )
        otherVoice.startDictation(gateway, null) {}
        assertEquals(1, dictRecorder.started.receive())
        assertFalse(h.controller.sessionShouldBeActive)
        assertFalse(h.controller.onPress(down = true, repeat = 0, downTime = 6_300L, device = 2))
        otherVoice.cancelDictation()
        testScheduler.runCurrent()

        // Active chained/live voice chat has precedence.
        val callRecorder = QuietManualRecorder()
        val callVoice = VoiceController(
            audio = audioApi("unused", mutableListOf(), StandardTestDispatcher(testScheduler)),
            recorder = callRecorder,
            player = FakePlayer(),
            scope = backgroundScope,
            appScope = backgroundScope,
        )
        callVoice.startChat(h.host.session.value!!, gateway, profile = null, mode = VoiceMode.Stock)
        assertEquals(1, callRecorder.started.receive())
        assertFalse(h.controller.onPress(down = true, repeat = 0, downTime = 6_400L, device = 2))
        callVoice.stopChat()
        callVoice.chat.first { it.phase == VoicePhase.Off }
        testScheduler.runCurrent()

        // Competing active playback or telecom call has precedence.
        h.audioGate.competingAudio = true
        assertFalse(h.controller.onPress(down = true, repeat = 0, downTime = 6_500L, device = 2))
        h.audioGate.competingAudio = false

        // Refused audio focus after admission fails closed without opening the microphone or keeping the FGS held.
        h.audioGate.grantsFocus = false
        assertTrue(h.controller.onPress(down = true, repeat = 0, downTime = 6_600L, device = 2))
        testScheduler.runCurrent()
        assertEquals(VoicePhase.Off, h.voice.chat.value.phase)
        assertEquals(0, h.recorder.recordings)
        assertFalse(h.keeper.holding)
        assertFalse(h.audioGate.focusHeld)
        h.audioGate.grantsFocus = true

        // Permanent focus loss mid-turn stops hidden Talk cleanly and allows a later legitimate press.
        assertTrue(h.controller.onPress(down = true, repeat = 0, downTime = 6_700L, device = 2))
        assertEquals(1, h.recorder.started.receive())
        h.audioGate.loseFocus()
        h.voice.chat.first { it.phase == VoicePhase.Off }
        testScheduler.runCurrent()
        assertEquals(1, h.recorder.cancelled)
        assertFalse(h.keeper.holding)
        assertFalse(h.audioGate.focusHeld)

        assertTrue(h.controller.onPress(down = true, repeat = 0, downTime = 6_800L, device = 2))
        assertEquals(2, h.recorder.started.receive())
        h.controller.stop()
    }

    @Test
    fun coldProcessLastChatOnlyNewChatWrongScopeAndOsRefusalFailClosed() = runTest {
        // LastChatStore alone is gateway/profile-keyed and never authorizes hidden Talk without a verified ChatHost session.
        val lastChats = LastChatStore(InMemoryKeyValueStore())
        lastChats.set(gateway, LastChat("session-work", title = "Work"), profile = "work")
        assertNull(lastChats.get(gateway, profile = null))
        assertNull(lastChats.get(otherGateway, profile = "work"))

        val cold = createHarness(openStoredSessionId = null)
        assertFalse(cold.controller.sessionShouldBeActive)
        assertFalse(cold.controller.onPress(down = true, repeat = 0, downTime = 7_000L, device = 4))
        assertEquals(0, cold.recorder.recordings)
        cold.controller.stop()

        // Empty new chat (storedSessionId == null) must never silently create a new chat.
        val newChat = createHarness(openStoredSessionId = null)
        newChat.host.open(gateway, storedSessionId = null, title = null, profile = null)
        testScheduler.runCurrent()
        assertFalse(newChat.controller.sessionShouldBeActive)
        assertFalse(newChat.controller.onPress(down = true, repeat = 0, downTime = 7_100L, device = 4))
        assertEquals(0, newChat.recorder.recordings)
        newChat.controller.stop()

        // Invalidated ownerVersion (profile or account change), wrong gateway, or revoked auth fails closed.
        val scoped = createHarness(openStoredSessionId = "session-work", profile = "work")
        assertTrue(scoped.controller.sessionShouldBeActive)
        scoped.host.invalidateOwner()
        testScheduler.runCurrent()
        assertFalse(scoped.controller.sessionShouldBeActive)
        assertFalse(scoped.controller.onPress(down = true, repeat = 0, downTime = 7_200L, device = 4))

        // Re-open under current ownerVersion, then switch current gateway: must fail closed.
        scoped.host.open(gateway, "session-work", "Work", profile = "work")
        testScheduler.runCurrent()
        assertTrue(scoped.controller.sessionShouldBeActive)
        scoped.gateways.save(SavedGateway(otherGateway.value))
        testScheduler.runCurrent()
        assertFalse(scoped.controller.sessionShouldBeActive)
        assertFalse(scoped.controller.onPress(down = true, repeat = 0, downTime = 7_300L, device = 4))

        // Switch back and verify immediate OS FGS refusal fails closed with zero recording or focus leak.
        scoped.gateways.select(gateway.value)
        testScheduler.runCurrent()
        assertTrue(scoped.controller.sessionShouldBeActive)
        scoped.keeper.grants = false
        assertFalse(scoped.controller.onPress(down = true, repeat = 0, downTime = 7_400L, device = 4))
        assertEquals(0, scoped.recorder.recordings)
        assertFalse(scoped.audioGate.focusHeld)

        // Deferred OS FGS loss while recording fails closed immediately with no idle microphone.
        scoped.keeper.grants = true
        assertTrue(scoped.controller.onPress(down = true, repeat = 0, downTime = 7_500L, device = 4))
        assertEquals(1, scoped.recorder.started.receive())
        scoped.keeper.onLost!!.invoke()
        scoped.voice.chat.first { it.phase == VoicePhase.Off }
        testScheduler.runCurrent()
        assertEquals(1, scoped.recorder.cancelled)
        assertFalse(scoped.keeper.holding)
        assertFalse(scoped.audioGate.focusHeld)

        // Sign-out / host.close mid-turn immediately cancels the recording and releases focus.
        assertTrue(scoped.controller.onPress(down = true, repeat = 0, downTime = 7_600L, device = 4))
        assertEquals(2, scoped.recorder.started.receive())
        scoped.authorized = false
        scoped.host.close()
        scoped.voice.chat.first { it.phase == VoicePhase.Off }
        testScheduler.runCurrent()
        assertEquals(2, scoped.recorder.cancelled)
        assertFalse(scoped.keeper.holding)
        assertFalse(scoped.audioGate.focusHeld)
        scoped.controller.stop()
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test
    fun delayedForegroundServiceAdmissionBlocksFocusAndRecordUntilAdmittedAndFailsClosedOnDenialOrEnd() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val store = InMemoryKeyValueStore()
        val cookies = PersistentCookiesStorage(store)
        val http = createHttpClient(
            MockEngine(
                MockEngineConfig().apply {
                    this.dispatcher = dispatcher
                    addHandler { respond("""{"messages":[]}""", HttpStatusCode.OK, json) }
                },
            ),
            cookies,
        )
        val connection = GatewayConnection(AuthApi(http, cookies), { _, _ -> error("not connecting") }, backgroundScope)
        val host = ChatHost(connection, SessionsApi(http), backgroundScope)
        val gateways = GatewayRepository(store)
        gateways.save(SavedGateway(gateway.value))
        val settings = SettingsStore(store, backgroundScope)
        settings.update { it.copy(phoneLive = false) }
        val transcribes = mutableListOf<String>()
        val recorder = QuietManualRecorder()

        // Models Android's real asynchronous FGS admission with generation tracking.
        var serviceAdmitted = false
        val keeper = object : VoiceKeepAlive {
            var holding = false
            var holds = 0
            var generation = 0L
            private var pendingGen = 0L
            private var onEnd: (() -> Unit)? = null
            private var onLost: (() -> Unit)? = null
            private var onAdmitted: (() -> Unit)? = null

            override fun hold(onEnd: () -> Unit, onLost: () -> Unit): Boolean =
                holdWithAdmission(onEnd, onLost) {}

            override fun holdWithAdmission(onEnd: () -> Unit, onLost: () -> Unit, onAdmitted: () -> Unit): Boolean {
                holds++
                pendingGen = ++generation
                this.onEnd = onEnd
                this.onLost = onLost
                this.onAdmitted = onAdmitted
                holding = true
                return true
            }

            override fun release() {
                generation++
                holding = false
                serviceAdmitted = false
                onEnd = null
                onLost = null
                onAdmitted = null
            }

            fun admit(gen: Long = pendingGen) {
                if (!holding || gen != generation) return
                serviceAdmitted = true
                val cb = onAdmitted
                onAdmitted = null
                cb?.invoke()
            }

            fun deny(gen: Long = pendingGen) {
                if (gen != generation) return
                val cb = onLost
                generation++
                holding = false
                serviceAdmitted = false
                onEnd = null
                onLost = null
                onAdmitted = null
                cb?.invoke()
            }
        }
        val audioGate = object : BackgroundTalkAudioGate {
            var focusAcquires = 0
            var focusHeld = false
            override fun hasMicrophonePermission(): Boolean = true
            override fun competingAudioActive(): Boolean = false
            override fun acquireFocus(onFocusLost: () -> Unit): Boolean {
                focusAcquires++
                if (!serviceAdmitted) return false
                focusHeld = true
                return true
            }
            override fun releaseFocus() {
                focusHeld = false
            }
        }
        val voice = VoiceController(
            audio = audioApi("Stop.", transcribes, dispatcher),
            recorder = recorder,
            player = FakePlayer(),
            scope = backgroundScope,
            appScope = backgroundScope,
            keepAlive = keeper,
        )
        var authorized = true
        val controller = BackgroundTalkController(
            host = host,
            gateways = gateways,
            connection = connection,
            settings = settings,
            voice = voice,
            audioGate = audioGate,
            scope = backgroundScope,
            isAuthorized = { authorized },
        )
        host.open(gateway, "session-eligible", "Eligible chat", profile = null)
        controller.start()
        testScheduler.runCurrent()

        // Press synchronously queues FGS start without requesting focus or opening the microphone yet.
        assertTrue(controller.onPress(down = true, repeat = 0, downTime = 8_000L, device = 8))
        testScheduler.runCurrent()
        assertEquals(1, keeper.holds)
        assertEquals(VoicePhase.Connecting, voice.chat.value.phase)
        assertEquals(0, audioGate.focusAcquires)
        assertFalse(audioGate.focusHeld)
        assertEquals(0, recorder.recordings)
        assertEquals(0, transcribes.size)

        // Second press while still starting is consumed deterministically without submitting empty once admitted.
        assertTrue(controller.onPress(down = true, repeat = 0, downTime = 8_100L, device = 8))
        assertTrue(controller.onPress(down = false, repeat = 0, downTime = 8_100L, device = 8))
        assertEquals(0, audioGate.focusAcquires)
        assertEquals(0, recorder.recordings)

        // Positive FGS admission now acquires focus and starts recording.
        keeper.admit()
        assertEquals(1, recorder.started.receive())
        assertEquals(1, audioGate.focusAcquires)
        assertTrue(audioGate.focusHeld)
        assertEquals(VoicePhase.Listening, voice.chat.value.phase)
        assertEquals(0, recorder.finishes)

        // Distinct press while listening submits once and releases focus and service hold.
        assertTrue(controller.onPress(down = true, repeat = 0, downTime = 8_200L, device = 8))
        voice.chat.first { it.phase == VoicePhase.Off }
        testScheduler.runCurrent()
        assertEquals(1, recorder.finishes)
        assertEquals(1, transcribes.size)
        assertFalse(keeper.holding)
        assertFalse(audioGate.focusHeld)

        // Denial while pending plus a late admission attempt leaves focus/record/submit unchanged.
        assertTrue(controller.onPress(down = true, repeat = 0, downTime = 8_300L, device = 8))
        val deniedGen = keeper.generation
        testScheduler.runCurrent()
        keeper.deny(deniedGen)
        keeper.admit(deniedGen)
        testScheduler.runCurrent()
        assertEquals(VoicePhase.Off, voice.chat.value.phase)
        assertEquals(1, audioGate.focusAcquires)
        assertEquals(1, recorder.recordings)

        // Explicit End while pending plus a late admission attempt leaves focus/record/submit unchanged.
        assertTrue(controller.onPress(down = true, repeat = 0, downTime = 8_400L, device = 8))
        val endedGen = keeper.generation
        testScheduler.runCurrent()
        controller.end()
        keeper.admit(endedGen)
        testScheduler.runCurrent()
        assertEquals(VoicePhase.Off, voice.chat.value.phase)
        assertEquals(1, audioGate.focusAcquires)
        assertEquals(1, recorder.recordings)

        // Revoked auth detected on fresh post-admission check aborts without focus/record and releases the FGS.
        assertTrue(controller.onPress(down = true, repeat = 0, downTime = 8_500L, device = 8))
        val revokedGen = keeper.generation
        testScheduler.runCurrent()
        authorized = false
        keeper.admit(revokedGen)
        testScheduler.runCurrent()
        assertEquals(VoicePhase.Off, voice.chat.value.phase)
        assertFalse(keeper.holding)
        assertEquals(1, audioGate.focusAcquires)
        assertEquals(1, recorder.recordings)

        // Stalled service admission times out cleanly and releases the pending hold.
        authorized = true
        controller.refreshAuthorization()
        assertTrue(controller.onPress(down = true, repeat = 0, downTime = 8_600L, device = 8))
        testScheduler.advanceTimeBy(6_000L)
        testScheduler.runCurrent()
        assertEquals(VoicePhase.Off, voice.chat.value.phase)
        assertFalse(keeper.holding)
        assertEquals(1, audioGate.focusAcquires)
        assertEquals(1, recorder.recordings)
        controller.stop()
    }
}
