package dev.hermeskotlin.ui.voice

import dev.hermeskotlin.core.auth.AuthApi
import dev.hermeskotlin.core.auth.PersistentCookiesStorage
import dev.hermeskotlin.core.chat.ChatSession
import dev.hermeskotlin.core.chat.LastChat
import dev.hermeskotlin.core.chat.LastChatStore
import dev.hermeskotlin.core.connection.GatewayConnection
import dev.hermeskotlin.core.gateway.GatewayUrl
import dev.hermeskotlin.core.network.createHttpClient
import dev.hermeskotlin.core.sessions.SessionsApi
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
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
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
 * Phase 1 RED + control tests for #646: headphones' Talk button on the phone while Kyllene's UI is hidden or the
 * screen is locked.
 *
 * Pre-edit behavioral substitute note: the predecessor has no app/service-owned Talk command or Android MediaSession
 * Talk entry yet — [VoiceButton] is the sole headset Talk dispatch seam and explicitly rejects presses whenever no
 * chat screen is resumed (`VoiceButton.resumed(owner, false)`). The RED tests below exercise that real observable
 * production path across activity pause/stop (`resumed(false)` + `VoiceController.onBackground()`) so they compile
 * against the predecessor and fail specifically because hidden-UI start, hidden-UI finish, and hidden-UI busy-key
 * ownership are not yet supported.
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
    private class QuietManualRecorder : VoiceRecorder {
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

    private class FakeKeepAlive(private val grants: Boolean = true) : VoiceKeepAlive {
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

    private fun TestScope.eligibleSession(storedId: String? = "session-eligible"): ChatSession {
        val cookies = PersistentCookiesStorage(InMemoryKeyValueStore())
        val http = createHttpClient(MockEngine { error("no REST in this test") }, cookies)
        val connection = GatewayConnection(AuthApi(http, cookies), { _, _ -> error("not connecting") }, backgroundScope)
        return ChatSession(gateway, storedId, "Eligible chat", connection, SessionsApi(http), backgroundScope)
    }

    /**
     * RED (#646): While the activity is stopped (UI hidden / screen locked), a first headset press on an eligible
     * signed-in chat must begin Talk recording and a second press must submit the quiet valid sample once with no
     * auto-listen afterward. Fails on predecessor because [VoiceButton.press] drops every event when not resumed.
     */
    @Test
    fun hiddenPressWhileActivityStoppedStartsTalkAndSecondPressSubmitsQuietSampleOnce() = runTest {
        val transcribes = mutableListOf<String>()
        val recorder = QuietManualRecorder()
        val keeper = FakeKeepAlive(grants = true)
        val voice = VoiceController(
            audioApi("Stop.", transcribes, StandardTestDispatcher(testScheduler)),
            recorder,
            FakePlayer(),
            backgroundScope,
            backgroundScope,
            keepAlive = keeper,
        )
        val session = eligibleSession()
        val owner = Any()
        VoiceButton.bind(owner, voice, canStart = { true }) {
            voice.startChat(session, gateway, profile = null, mode = VoiceMode.Manual)
        }
        // Activity was visible, then moved to background / screen locked.
        VoiceButton.resumed(owner, true)
        VoiceButton.resumed(owner, false)
        voice.onBackground()

        val startDown = VoiceButton.press(down = true, repeat = 0, downTime = 1_000L, device = 7)
        val startUp = VoiceButton.press(down = false, repeat = 0, downTime = 1_000L, device = 7)

        assertTrue(startDown, "Hidden Talk start press must be accepted while UI is stopped (#646)")
        assertTrue(startUp, "Matching key-up for accepted Talk press must be consumed")
        assertEquals(1, recorder.started.receive())
        assertEquals(VoicePhase.Listening, voice.chat.value.phase)
        assertTrue(voice.chat.value.manual)
        assertFalse(voice.chat.value.hearing, "Quiet valid sample should not require VAD speech detection")
        assertTrue(keeper.holding)

        val sendDown = VoiceButton.press(down = true, repeat = 0, downTime = 2_000L, device = 7)
        val sendUp = VoiceButton.press(down = false, repeat = 0, downTime = 2_000L, device = 7)

        assertTrue(sendDown, "Second hidden press must submit the quiet Talk recording (#646)")
        assertTrue(sendUp)
        voice.chat.first { it.phase == VoicePhase.Off }
        testScheduler.runCurrent()
        assertEquals(1, recorder.finishes)
        assertEquals(1, transcribes.size)
        assertEquals(1, recorder.recordings, "Must not auto-listen after turn finishes")
        assertFalse(keeper.holding, "Microphone foreground hold must release with no idle mic")
    }

    /**
     * RED (#646): If Talk began recording and the screen locks mid-recording (`ON_PAUSE` + `ON_STOP`), the second
     * headphone press must still finish and submit the quiet recording once. Fails on predecessor because
     * `VoiceButton.resumed(owner, false)` stops [VoiceButton.press] from dispatching `voice.sendNow()`.
     */
    @Test
    fun hiddenSecondPressFinishesInFlightTalkRecordingAfterScreenLocks() = runTest {
        val transcribes = mutableListOf<String>()
        val recorder = QuietManualRecorder()
        val keeper = FakeKeepAlive(grants = true)
        val voice = VoiceController(
            audioApi("Stop.", transcribes, StandardTestDispatcher(testScheduler)),
            recorder,
            FakePlayer(),
            backgroundScope,
            backgroundScope,
            keepAlive = keeper,
        )
        val session = eligibleSession()
        val owner = Any()
        VoiceButton.bind(owner, voice, canStart = { true }) {
            voice.startChat(session, gateway, profile = null, mode = VoiceMode.Manual)
        }
        VoiceButton.resumed(owner, true)

        assertTrue(VoiceButton.press(down = true, repeat = 0, downTime = 1_000L, device = 9))
        assertTrue(VoiceButton.press(down = false, repeat = 0, downTime = 1_000L, device = 9))
        assertEquals(1, recorder.started.receive())
        assertEquals(VoicePhase.Listening, voice.chat.value.phase)

        // Screen locks while the user is still speaking into the headset.
        VoiceButton.resumed(owner, false)
        voice.onBackground()
        assertEquals(VoicePhase.Listening, voice.chat.value.phase)
        assertTrue(keeper.holding)

        val finishDown = VoiceButton.press(down = true, repeat = 0, downTime = 2_500L, device = 9)
        val finishUp = VoiceButton.press(down = false, repeat = 0, downTime = 2_500L, device = 9)

        assertTrue(finishDown, "Second headset press must finish an active Talk recording after screen lock (#646)")
        assertTrue(finishUp)
        voice.chat.first { it.phase == VoicePhase.Off }
        testScheduler.runCurrent()
        assertEquals(1, recorder.finishes)
        assertEquals(1, transcribes.size)
        assertEquals(1, recorder.recordings)
    }

    /**
     * RED (#646): While hidden Talk owns the turn and is busy transcribing/thinking/speaking, a headset press must be
     * consumed (so competing playback is not toggled over Talk) without submitting twice or starting another recording.
     */
    @Test
    fun busyKeyIsConsumedWhileHiddenTalkOwnsItWithoutDuplicateSubmit() = runTest {
        val transcribes = mutableListOf<String>()
        val gate = CompletableDeferred<Unit>()
        val recorder = QuietManualRecorder()
        val keeper = FakeKeepAlive(grants = true)
        val voice = VoiceController(
            audioApi("Stop.", transcribes, StandardTestDispatcher(testScheduler), transcribeGate = gate),
            recorder,
            FakePlayer(),
            backgroundScope,
            backgroundScope,
            keepAlive = keeper,
        )
        val session = eligibleSession()
        val owner = Any()
        VoiceButton.bind(owner, voice, canStart = { true }) {
            voice.startChat(session, gateway, profile = null, mode = VoiceMode.Manual)
        }
        VoiceButton.resumed(owner, true)

        assertTrue(VoiceButton.press(down = true, repeat = 0, downTime = 1_000L, device = 5))
        assertEquals(1, recorder.started.receive())
        assertTrue(VoiceButton.press(down = true, repeat = 0, downTime = 2_000L, device = 5))
        voice.chat.first { it.phase == VoicePhase.Transcribing }

        // Activity stops while Talk owns the busy transcribing phase.
        VoiceButton.resumed(owner, false)
        voice.onBackground()

        val busyDown = VoiceButton.press(down = true, repeat = 0, downTime = 3_000L, device = 5)
        val busyUp = VoiceButton.press(down = false, repeat = 0, downTime = 3_000L, device = 5)

        assertTrue(busyDown, "Busy headset press must be consumed while hidden Talk owns the turn (#646)")
        assertTrue(busyUp)
        assertEquals(1, recorder.finishes)
        assertEquals(1, recorder.recordings)

        gate.complete(Unit)
        voice.chat.first { it.phase == VoicePhase.Off }
    }

    /** Control: key repeats, ups, and duplicate downs with the same (device, downTime) must not double-fire. */
    @Test
    fun keyRepeatsUpsAndDuplicateDownsForSamePressDoNotDoubleFire() = runTest {
        val transcribes = mutableListOf<String>()
        val recorder = QuietManualRecorder()
        val voice = VoiceController(
            audioApi("Stop.", transcribes, StandardTestDispatcher(testScheduler)),
            recorder,
            FakePlayer(),
            backgroundScope,
            backgroundScope,
        )
        val session = eligibleSession()
        val owner = Any()
        VoiceButton.bind(owner, voice, canStart = { true }) {
            voice.startChat(session, gateway, profile = null, mode = VoiceMode.Manual)
        }
        VoiceButton.resumed(owner, true)

        assertTrue(VoiceButton.press(down = true, repeat = 0, downTime = 4_000L, device = 3))
        assertEquals(1, recorder.started.receive())
        assertTrue(VoiceButton.press(down = true, repeat = 1, downTime = 4_000L, device = 3))
        assertTrue(VoiceButton.press(down = true, repeat = 0, downTime = 4_000L, device = 3))
        assertTrue(VoiceButton.press(down = false, repeat = 0, downTime = 4_000L, device = 3))
        assertEquals(0, recorder.finishes, "Repeats, duplicate downs, and key-up must not submit the first press")

        assertTrue(VoiceButton.press(down = true, repeat = 0, downTime = 5_000L, device = 3))
        assertTrue(VoiceButton.press(down = true, repeat = 1, downTime = 5_000L, device = 3))
        assertTrue(VoiceButton.press(down = false, repeat = 0, downTime = 5_000L, device = 3))
        voice.chat.first { it.phase == VoicePhase.Off }
        assertEquals(1, recorder.finishes, "Second distinct press must submit exactly once")
        assertEquals(1, transcribes.size)
    }

    /** Control: explicit End discards an in-progress Talk recording without submitting and never auto-listens. */
    @Test
    fun explicitEndDiscardsRecordingWithoutSubmittingAndLeavesNoAutoListen() = runTest {
        val transcribes = mutableListOf<String>()
        val recorder = QuietManualRecorder()
        val keeper = FakeKeepAlive(grants = true)
        val voice = VoiceController(
            audioApi("never used", transcribes, StandardTestDispatcher(testScheduler)),
            recorder,
            FakePlayer(),
            backgroundScope,
            backgroundScope,
            keepAlive = keeper,
        )
        val session = eligibleSession()

        voice.startChat(session, gateway, profile = null, mode = VoiceMode.Manual)
        assertEquals(1, recorder.started.receive())
        voice.end()

        voice.chat.first { it.phase == VoicePhase.Ready }
        assertEquals(1, recorder.cancelled)
        assertEquals(0, recorder.finishes)
        assertEquals(0, transcribes.size, "Explicit End must discard without transcribing or submitting")
        assertEquals(1, recorder.recordings, "Must stay at Ready without auto-listening")

        voice.end()
        voice.chat.first { it.phase == VoicePhase.Off }
        testScheduler.runCurrent()
        assertFalse(keeper.holding)
    }

    /** Control: Phone Live ON, Read aloud, dictation, and non-manual calls retain precedence over Talk. */
    @Test
    fun phoneLiveReadAloudDictationAndChainedCallKeepPrecedenceOverTalkButton() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val recorder = QuietManualRecorder()
        val player = FakePlayer(hold = true)
        val voice = VoiceController(
            audioApi("unused", mutableListOf(), dispatcher),
            recorder,
            player,
            backgroundScope,
            backgroundScope,
        )
        val session = eligibleSession()
        val owner = Any()
        var phoneLive = true
        var starts = 0
        VoiceButton.bind(owner, voice, canStart = { phoneVoiceMode(phoneLive) == VoiceMode.Manual }) {
            starts++
            voice.startChat(session, gateway, profile = null, mode = VoiceMode.Manual)
        }
        VoiceButton.resumed(owner, true)

        // Phone Live ON has precedence: headset button is not taken by Talk.
        assertFalse(VoiceButton.press(down = true, repeat = 0, downTime = 6_000L, device = 2))
        assertEquals(0, starts)

        phoneLive = false

        // Read aloud has precedence: headset button is left for Read aloud media controls.
        voice.readAloud("reply-1", "Reading reply aloud.", gateway, null)
        player.started.receive()
        assertFalse(VoiceButton.press(down = true, repeat = 0, downTime = 6_500L, device = 2))
        assertEquals("reply-1", voice.reading.value.key)
        voice.stopReading()

        // Dictation has precedence: headset button does not hijack active dictation.
        voice.startDictation(gateway, null) {}
        assertEquals(1, recorder.started.receive())
        assertFalse(VoiceButton.press(down = true, repeat = 0, downTime = 7_000L, device = 2))
        assertTrue(voice.dictation.value.active)
        voice.cancelDictation()

        // Active non-manual / foreground call leaves the key alone.
        assertEquals(VoicePress.None, voicePress(VoiceChatState(VoicePhase.Listening, manual = false, live = false), canStart = true))
        assertEquals(VoicePress.None, voicePress(VoiceChatState(VoicePhase.Listening, manual = false, live = true), canStart = true))
        assertEquals(0, starts)
    }

    /**
     * Control: wrong-scope / missing eligible chat does not open a new chat or microphone, and OS refusal of the
     * microphone foreground hold while out of sight fails closed with no idle microphone.
     */
    @Test
    fun wrongScopeOrBackgroundRefusedMicHoldFailsClosedWithNoNewChatOrIdleMic() = runTest {
        val store = LastChatStore(InMemoryKeyValueStore())
        store.set(gateway, LastChat("session-work", title = "Work"), profile = "work")

        // Stale or mismatched gateway/profile scopes must never resolve another scope's chat.
        assertNull(store.get(gateway, profile = null))
        assertNull(store.get(otherGateway, profile = "work"))
        assertEquals("session-work", store.get(gateway, profile = "work")?.sessionId)

        val recorder = QuietManualRecorder()
        val keeper = FakeKeepAlive(grants = true)
        val voice = VoiceController(
            audioApi("unused", mutableListOf(), StandardTestDispatcher(testScheduler)),
            recorder,
            FakePlayer(),
            backgroundScope,
            backgroundScope,
            keepAlive = keeper,
        )
        val owner = Any()
        var startedNewChat = false
        VoiceButton.bind(owner, voice, canStart = { false }) { startedNewChat = true }
        VoiceButton.resumed(owner, true)

        assertFalse(VoiceButton.press(down = true, repeat = 0, downTime = 8_000L, device = 4))
        assertFalse(startedNewChat)
        assertEquals(0, recorder.recordings)
        assertFalse(keeper.holding)

        // If the OS refuses/revokes the microphone foreground service while out of sight, fail closed.
        voice.startChat(eligibleSession(), gateway, profile = "work", mode = VoiceMode.Manual)
        assertEquals(1, recorder.started.receive())
        voice.onBackground()
        keeper.onLost!!.invoke()
        voice.chat.first { it.phase == VoicePhase.Off }
        testScheduler.runCurrent()
        assertEquals(1, recorder.cancelled)
        assertFalse(keeper.holding)
    }
}
