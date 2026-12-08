package dev.hermeskotlin.android

import android.Manifest
import android.app.Application
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioManager
import android.media.session.PlaybackState
import android.os.Build
import android.os.Process
import android.view.KeyEvent
import dev.hermeskotlin.android.notify.AndroidTalkAudioGate
import dev.hermeskotlin.android.notify.ChatNotifications
import dev.hermeskotlin.android.notify.ReadAloudKeeper
import dev.hermeskotlin.android.notify.TalkMediaButtonReceiver
import dev.hermeskotlin.android.notify.TalkMediaSession
import dev.hermeskotlin.android.notify.VoiceCallKeeper
import dev.hermeskotlin.android.notify.VoiceCallService
import dev.hermeskotlin.core.auth.AuthApi
import dev.hermeskotlin.core.auth.PersistentCookiesStorage
import dev.hermeskotlin.core.chat.ChatHost
import dev.hermeskotlin.core.connection.GatewayConnection
import dev.hermeskotlin.core.gateway.GatewayRepository
import dev.hermeskotlin.core.gateway.GatewayUrl
import dev.hermeskotlin.core.gateway.SavedGateway
import dev.hermeskotlin.core.network.createHttpClient
import dev.hermeskotlin.core.sessions.SessionsApi
import dev.hermeskotlin.core.settings.SettingsStore
import dev.hermeskotlin.core.storage.InMemoryKeyValueStore
import dev.hermeskotlin.core.voice.AudioApi
import dev.hermeskotlin.core.voice.ReadAloudControls
import dev.hermeskotlin.core.voice.Recording
import dev.hermeskotlin.core.voice.SpeechPlayer
import dev.hermeskotlin.core.voice.SpokenAudio
import dev.hermeskotlin.core.voice.VoiceActivity
import dev.hermeskotlin.core.voice.VoiceRecorder
import dev.hermeskotlin.ui.voice.BackgroundTalkAudioGate
import dev.hermeskotlin.ui.voice.BackgroundTalkController
import dev.hermeskotlin.ui.voice.VoiceButton
import dev.hermeskotlin.ui.voice.VoiceController
import dev.hermeskotlin.ui.voice.VoiceMode
import dev.hermeskotlin.ui.voice.VoicePhase
import dev.hermeskotlin.ui.voice.voiceKeyEvent
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockEngineConfig
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.GlobalContext
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Android integration tests for background headset Talk using the merged `AndroidManifest.xml`,
 * [TalkMediaSession], [TalkMediaButtonReceiver], [AndroidTalkAudioGate], [VoiceCallKeeper],
 * [VoiceCallService], and [ReadAloudKeeper] under Robolectric SDK 35.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class HeadsetBackgroundTalkAndroidTest {

    private val gateway = GatewayUrl.parse("https://hermes.example.ts.net")
    private val json = headersOf(HttpHeaders.ContentType, "application/json")
    private val boundOwners = mutableListOf<Any>()

    private lateinit var app: Application
    private lateinit var voiceKeeper: VoiceCallKeeper
    private lateinit var readAloudKeeper: ReadAloudKeeper
    private var activeMediaSession: TalkMediaSession? = null

    @Before
    fun setUp() {
        if (GlobalContext.getOrNull() != null) stopKoin()
        app = RuntimeEnvironment.getApplication()
        Shadows.shadowOf(app).grantPermissions(
            Manifest.permission.RECORD_AUDIO,
            Manifest.permission.FOREGROUND_SERVICE_MICROPHONE,
        )
        voiceKeeper = VoiceCallKeeper(app)
        readAloudKeeper = ReadAloudKeeper(app)
    }

    @After
    fun tearDown() {
        activeMediaSession?.close()
        activeMediaSession = null
        boundOwners.forEach(VoiceButton::unbind)
        boundOwners.clear()
        if (GlobalContext.getOrNull() != null) stopKoin()
    }

    private class QuietRecorder : VoiceRecorder {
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
            return Recording(byteArrayOf(1, 2, 3), "audio/wav", heardSpeech = true)
        }

        override fun finish() {
            finishes++
            finishGate.complete(Unit)
        }
    }

    private class SilentPlayer : SpeechPlayer {
        override suspend fun play(audio: SpokenAudio) = Unit
    }

    private fun audioApi(transcript: String, transcribes: MutableList<String>, dispatcher: CoroutineDispatcher): AudioApi =
        AudioApi(
            createHttpClient(
                MockEngine(
                    MockEngineConfig().apply {
                        this.dispatcher = dispatcher
                        addHandler { request ->
                            if (request.url.encodedPath == "/api/audio/transcribe") {
                                transcribes += request.url.encodedPath
                                respond("""{"ok":true,"transcript":"$transcript"}""", HttpStatusCode.OK, json)
                            } else {
                                respond("""{"ok":true}""", HttpStatusCode.OK, json)
                            }
                        }
                    },
                ),
                PersistentCookiesStorage(InMemoryKeyValueStore()),
            ),
        )

    private class AndroidTalkEnv(
        val host: ChatHost,
        val settings: SettingsStore,
        val recorder: QuietRecorder,
        val voice: VoiceController,
        val audioGate: AndroidTalkAudioGate,
        val controller: BackgroundTalkController,
        val mediaSession: TalkMediaSession,
        val transcribes: MutableList<String>,
    )

    private suspend fun TestScope.createAndroidEnv(
        transcript: String = "Stop.",
        phoneLive: Boolean = false,
        foregroundVisible: () -> Boolean = { false },
    ): AndroidTalkEnv {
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
        settings.update { it.copy(phoneLive = phoneLive) }
        val transcribes = mutableListOf<String>()
        val recorder = QuietRecorder()
        val voice = VoiceController(
            audio = audioApi(transcript, transcribes, dispatcher),
            recorder = recorder,
            player = SilentPlayer(),
            scope = backgroundScope,
            appScope = backgroundScope,
            keepAlive = voiceKeeper,
        )
        val audioGate = AndroidTalkAudioGate(app, readAloudKeeper)
        val controller = BackgroundTalkController(
            host = host,
            gateways = gateways,
            connection = connection,
            settings = settings,
            voice = voice,
            audioGate = audioGate,
            scope = backgroundScope,
            isAuthorized = { true },
            isForegroundVisible = foregroundVisible,
            isReadAloudActive = { readAloudKeeper.holding },
            extraSignals = listOf(readAloudKeeper.held),
        )
        val mediaSession = TalkMediaSession(app, controller)
        activeMediaSession = mediaSession
        if (GlobalContext.getOrNull() != null) stopKoin()
        startKoin {
            modules(
                module {
                    single { ChatNotifications(app) }
                    single { voiceKeeper }
                    single { readAloudKeeper }
                    single { mediaSession }
                },
            )
        }
        host.open(gateway, "session-eligible", "Eligible chat", profile = null)
        mediaSession.start()
        testScheduler.runCurrent()
        return AndroidTalkEnv(host, settings, recorder, voice, audioGate, controller, mediaSession, transcribes)
    }

    private fun keyEvent(
        action: Int,
        downTime: Long,
        deviceId: Int,
        keyCode: Int = KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
        repeat: Int = 0,
        eventTime: Long = downTime,
    ): KeyEvent = KeyEvent(downTime, eventTime, action, keyCode, repeat, 0, deviceId, 0)

    private fun mediaButtonIntent(event: KeyEvent): Intent =
        Intent(Intent.ACTION_MEDIA_BUTTON).putExtra(Intent.EXTRA_KEY_EVENT, event)

    private suspend fun TestScope.awaitPhase(voice: VoiceController, expected: VoicePhase, message: String) {
        testScheduler.runCurrent()
        if (voice.chat.value.phase == expected) return
        val reached = withTimeoutOrNull(5_000L) { voice.chat.first { it.phase == expected } }
        assertEquals(expected, reached?.phase ?: voice.chat.value.phase, message)
    }

    private suspend fun TestScope.awaitRecording(recorder: QuietRecorder, expected: Int, message: String) {
        testScheduler.runCurrent()
        val immediate = recorder.started.tryReceive().getOrNull()
        if (immediate != null) {
            assertEquals(expected, immediate, message)
            return
        }
        val received = withTimeoutOrNull(5_000L) { recorder.started.receive() }
        assertEquals(expected, received, message)
    }

    /**
     * Verifies the Android manifest boundary: `VoiceCallService` is microphone-typed and non-exported,
     * `TalkMediaButtonReceiver` is declared non-exported (so third-party apps cannot forge explicit intents),
     * no AccessibilityService or DeviceAdminReceiver exists, and [TalkMediaSession] exposes an honest
     * non-playing standby `MediaSession` that rejects untrusted third-party controllers.
     */
    @Test
    fun androidEntryBoundaryQualifiesPrivateMediaSessionAndRejectsUntrustedCallers() = runTest {
        val pm = app.packageManager
        val pkgInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getPackageInfo(app.packageName, PackageManager.PackageInfoFlags.of(PackageManager.GET_SERVICES.toLong()))
        } else {
            @Suppress("DEPRECATION")
            pm.getPackageInfo(app.packageName, PackageManager.GET_SERVICES)
        }
        val voiceService = pkgInfo.services?.firstOrNull { it.name == VoiceCallService::class.java.name }
        assertNotNull(voiceService)
        assertFalse(voiceService.exported)
        assertTrue((voiceService.foregroundServiceType and ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE) != 0)

        val receiverComponent = ComponentName(app, TalkMediaButtonReceiver::class.java)
        val receiverInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getReceiverInfo(receiverComponent, PackageManager.ComponentInfoFlags.of(0L))
        } else {
            @Suppress("DEPRECATION")
            pm.getReceiverInfo(receiverComponent, 0)
        }
        assertFalse(receiverInfo.exported, "TalkMediaButtonReceiver must be non-exported so other apps cannot forge it")

        val accessibilityServices = queryServices(pm, Intent("android.accessibilityservice.AccessibilityService").setPackage(app.packageName))
        val deviceAdmins = queryReceivers(pm, Intent("android.app.action.DEVICE_ADMIN_ENABLED").setPackage(app.packageName))
        assertTrue(accessibilityServices.isEmpty())
        assertTrue(deviceAdmins.isEmpty())

        val env = createAndroidEnv()
        val session = env.mediaSession.mediaSession
        assertNotNull(session)
        assertTrue(session.isActive)
        val standbyState = session.controller.playbackState ?: env.mediaSession.playbackState
        assertNotNull(standbyState, "Standby Talk MediaSession must publish a PlaybackState")
        assertEquals(
            PlaybackState.STATE_STOPPED,
            standbyState.state,
            "Standby Talk MediaSession must not claim STATE_PLAYING",
        )
        assertEquals(0f, standbyState.playbackSpeed)

        // Untrusted third-party controller must be rejected even with a valid ACTION_MEDIA_BUTTON key event.
        env.mediaSession.callerInfoProvider = { 10_999 to "com.untrusted.forger" }
        assertFalse(env.mediaSession.callback.onMediaButtonEvent(mediaButtonIntent(keyEvent(KeyEvent.ACTION_DOWN, 1_000L, 1))))
        assertEquals(0, env.recorder.recordings)
        assertFalse(voiceKeeper.holding)

        // Foreign UID spoofing Kyllene's own package name or "android" must also be rejected.
        assertFalse(TalkMediaSession.isTrustedCaller(10_999, app.packageName, Process.myUid()))
        assertFalse(TalkMediaSession.isTrustedCaller(10_999, "android", Process.myUid()))
        assertTrue(TalkMediaSession.isTrustedCaller(Process.SYSTEM_UID, "android", Process.myUid()))
        assertTrue(TalkMediaSession.isTrustedCaller(Process.BLUETOOTH_UID, "com.android.bluetooth", Process.myUid()))
        assertTrue(TalkMediaSession.isTrustedCaller(Process.myUid(), app.packageName, Process.myUid()))
    }

    @Test
    fun mediaSessionCallbackStartsAndSubmitsHiddenTalkWithoutLaunchingActivity() = runTest {
        val env = createAndroidEnv()
        env.mediaSession.callerInfoProvider = { Process.BLUETOOTH_UID to "com.android.bluetooth" }

        val firstDown = env.mediaSession.callback.onMediaButtonEvent(
            mediaButtonIntent(keyEvent(KeyEvent.ACTION_DOWN, downTime = 10_000L, deviceId = 11)),
        )
        val firstUp = env.mediaSession.callback.onMediaButtonEvent(
            mediaButtonIntent(keyEvent(KeyEvent.ACTION_UP, downTime = 10_000L, deviceId = 11)),
        )

        assertTrue(firstDown)
        assertTrue(firstUp)
        assertTrue(voiceKeeper.holding)
        val serviceIntent = Shadows.shadowOf(app).nextStartedService
        assertEquals(VoiceCallService::class.java.name, serviceIntent?.component?.className)
        val serviceController = Robolectric.buildService(VoiceCallService::class.java, serviceIntent).create().startCommand(0, 1)
        awaitRecording(env.recorder, 1, "Admitted VoiceCallService must start recording")
        assertEquals(VoicePhase.Listening, env.voice.chat.value.phase)
        assertNull(Shadows.shadowOf(app).nextStartedActivity)

        val secondDown = env.mediaSession.callback.onMediaButtonEvent(
            mediaButtonIntent(keyEvent(KeyEvent.ACTION_DOWN, downTime = 11_000L, deviceId = 11)),
        )
        val secondUp = env.mediaSession.callback.onMediaButtonEvent(
            mediaButtonIntent(keyEvent(KeyEvent.ACTION_UP, downTime = 11_000L, deviceId = 11)),
        )

        assertTrue(secondDown)
        assertTrue(secondUp)
        awaitPhase(env.voice, VoicePhase.Off, "Second press must submit and return hidden Talk to Off")
        testScheduler.runCurrent()
        assertEquals(1, env.recorder.finishes)
        assertEquals(1, env.transcribes.size)
        assertFalse(voiceKeeper.holding)
        assertNull(Shadows.shadowOf(app).nextStartedActivity)
        serviceController.destroy()
    }

    @Test
    fun zeroDownTimeUsesEventTimeAcrossMediaSessionAndResumedChatWithoutReplacingTheCapture() = runTest {
        var foreground = false
        val env = createAndroidEnv(foregroundVisible = { foreground })
        env.mediaSession.callerInfoProvider = { Process.SYSTEM_UID to "android" }
        fun media(event: KeyEvent) = env.mediaSession.callback.onMediaButtonEvent(mediaButtonIntent(event))
        val down = keyEvent(KeyEvent.ACTION_DOWN, 0L, 27, eventTime = 31_000L)
        val repeat = keyEvent(KeyEvent.ACTION_DOWN, 0L, 27, repeat = 1, eventTime = 31_010L)
        val up = keyEvent(KeyEvent.ACTION_UP, 0L, 27, eventTime = 31_020L)
        assertTrue(media(down))
        val intent = assertNotNull(Shadows.shadowOf(app).nextStartedService)
        val service = Robolectric.buildService(VoiceCallService::class.java, intent).create().startCommand(0, 1)
        try {
            awaitRecording(env.recorder, 1, "First headset press opens the owned hidden capture after FGS admission")
            val fgRecorder = QuietRecorder()
            val fgVoice = VoiceController(
                audio = audioApi("Stop.", env.transcribes, StandardTestDispatcher(testScheduler)),
                recorder = fgRecorder,
                player = SilentPlayer(),
                scope = backgroundScope,
                appScope = backgroundScope,
                keepAlive = voiceKeeper,
            )
            var foregroundStarts = 0
            val owner = Any().also { boundOwners += it }
            VoiceButton.bind(owner, fgVoice, canStart = { true }) {
                foregroundStarts++
                fgVoice.startChat(env.host.session.value!!, gateway, profile = null, mode = VoiceMode.Manual)
            }
            foreground = true
            VoiceButton.resumed(owner, true)
            assertTrue(voiceKeyEvent(down), "Duplicate down crossing ingress must not send or start a new turn")
            assertTrue(voiceKeyEvent(repeat), "Repeat has its own eventTime but belongs to the held press")
            assertTrue(voiceKeyEvent(up), "Key-up after resume belongs to the hidden down")
            assertTrue(media(up), "The identical delivered release remains consumed")
            assertEquals(0, env.recorder.finishes)
            assertEquals(0, foregroundStarts)

            val second = keyEvent(KeyEvent.ACTION_DOWN, 0L, 27, eventTime = 32_000L)
            assertTrue(voiceKeyEvent(second))
            assertTrue(media(second), "Duplicate second down must not send again")
            assertTrue(media(keyEvent(KeyEvent.ACTION_UP, 0L, 27, eventTime = 32_014L)))
            awaitPhase(env.voice, VoicePhase.Off, "Second press must finish the existing hidden capture")
            assertEquals(0, foregroundStarts)
            assertEquals(0, fgRecorder.recordings)
            assertEquals(1, env.recorder.recordings)
            assertEquals(1, env.recorder.finishes)
            assertEquals(1, env.transcribes.size)
            assertFalse(voiceKeeper.holding)
        } finally {
            service.destroy()
        }
    }

    @Test
    fun anonymousZeroTimeKeyNeedsObservablePressBoundariesAndCanBeUsedAgain() = runTest {
        val env = createAndroidEnv()
        env.mediaSession.callerInfoProvider = { Process.BLUETOOTH_UID to "com.android.bluetooth" }
        fun key(action: Int, repeat: Int = 0) = env.mediaSession.callback.onMediaButtonEvent(
            mediaButtonIntent(keyEvent(action, 0L, -1, repeat = repeat)),
        )
        assertFalse(key(KeyEvent.ACTION_UP), "An orphan key-up is not a press")
        assertFalse(key(KeyEvent.ACTION_DOWN, repeat = 1), "An orphan repeat is not a press")
        assertTrue(key(KeyEvent.ACTION_DOWN))
        val intent = assertNotNull(Shadows.shadowOf(app).nextStartedService)
        val service = Robolectric.buildService(VoiceCallService::class.java, intent).create().startCommand(0, 1)
        try {
            awaitRecording(env.recorder, 1, "Anonymous key down admitted capture")
            assertTrue(key(KeyEvent.ACTION_DOWN), "Indistinguishable second down while held stays one press")
            assertTrue(key(KeyEvent.ACTION_DOWN, repeat = 1))
            assertEquals(0, env.recorder.finishes)
            assertTrue(key(KeyEvent.ACTION_UP))
            assertFalse(key(KeyEvent.ACTION_UP))
            assertTrue(key(KeyEvent.ACTION_DOWN), "A new down after up is actionable even with no timestamp")
            assertTrue(key(KeyEvent.ACTION_UP))
            awaitPhase(env.voice, VoicePhase.Off, "Second anonymous press finishes the capture")
            assertEquals(1, env.recorder.finishes)
            assertEquals(1, env.transcribes.size)
        } finally {
            service.destroy()
        }
    }

    @Test
    fun competingMusicStartingDuringTheHoldBlocksCaptureAfterTheExactServiceAck() = runTest {
        val env = createAndroidEnv()
        env.mediaSession.callerInfoProvider = { Process.SYSTEM_UID to "android" }
        assertTrue(env.mediaSession.callback.onMediaButtonEvent(mediaButtonIntent(keyEvent(KeyEvent.ACTION_DOWN, 33_000L, 29))))
        val intent = assertNotNull(Shadows.shadowOf(app).nextStartedService)
        assertTrue(voiceKeeper.holding)
        val audio = Shadows.shadowOf(app.getSystemService(AudioManager::class.java)!!)
        assertNull(audio.lastAudioFocusRequest)
        audio.setIsMusicActive(true)
        val service = Robolectric.buildService(VoiceCallService::class.java, intent).create().startCommand(0, 1)
        try {
            assertEquals(ChatNotifications.VOICE_ID, Shadows.shadowOf(service.get()).lastForegroundNotificationId)
            awaitPhase(env.voice, VoicePhase.Off, "Service ACK is not permission to interrupt newly active music")
            assertNull(audio.lastAudioFocusRequest)
            assertEquals(0, env.recorder.recordings)
            assertTrue(env.transcribes.isEmpty())
            assertFalse(voiceKeeper.holding)
        } finally {
            audio.setIsMusicActive(false)
            service.destroy()
        }
    }

    @Test
    fun transientFocusLossTerminatesHiddenCaptureAndGainOrAStaleCallbackCannotRestartOrStopItsSuccessor() = runTest {
        val env = createAndroidEnv()
        env.mediaSession.callerInfoProvider = { Process.SYSTEM_UID to "android" }
        fun press(time: Long) = env.mediaSession.callback.onMediaButtonEvent(
            mediaButtonIntent(keyEvent(KeyEvent.ACTION_DOWN, time, 30)),
        )
        assertTrue(press(34_000L))
        val intent = assertNotNull(Shadows.shadowOf(app).nextStartedService)
        val service = Robolectric.buildService(VoiceCallService::class.java, intent).create().startCommand(0, 1)
        try {
            awaitRecording(env.recorder, 1, "Focus is held for the first recording")
            val audio = Shadows.shadowOf(app.getSystemService(AudioManager::class.java)!!)
            val first = assertNotNull(audio.lastAudioFocusRequest)
            first.listener.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
            assertFalse(env.controller.active.value, "Transient focus loss revokes hidden ownership immediately")
            awaitPhase(env.voice, VoicePhase.Off, "Transient loss ends the capture")
            assertEquals(first.audioFocusRequest, audio.lastAbandonedAudioFocusRequest)
            first.listener.onAudioFocusChange(AudioManager.AUDIOFOCUS_GAIN)
            testScheduler.runCurrent()
            assertEquals(1, env.recorder.cancelled)
            assertEquals(1, env.recorder.recordings)
            assertEquals(0, env.recorder.finishes)
            assertTrue(env.transcribes.isEmpty())
            assertFalse(voiceKeeper.holding)

            assertTrue(press(34_100L), "Only a distinct deliberate press can start again")
            val nextIntent = assertNotNull(Shadows.shadowOf(app).nextStartedService)
            service.get().onStartCommand(nextIntent, 0, 2)
            awaitRecording(env.recorder, 2, "A new exact admission can obtain a new focus request")
            first.listener.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
            testScheduler.runCurrent()
            assertEquals(VoicePhase.Listening, env.voice.chat.value.phase)
            assertTrue(env.controller.active.value)
            env.mediaSession.callback.onStop()
            assertFalse(env.controller.active.value)
            awaitPhase(env.voice, VoicePhase.Off, "Stop cleans up the successor")
        } finally {
            service.destroy()
        }
    }

    @Test
    fun privateMediaButtonReceiverRejectsGenericIntentsAndRoutesValidHeadsetHookPresses() = runTest {
        val env = createAndroidEnv()
        val receiver = TalkMediaButtonReceiver()

        // Generic explicit broadcast, missing KeyEvent, or non-Talk keycode must do nothing.
        receiver.onReceive(app, Intent("dev.hermeskotlin.FORGED"))
        receiver.onReceive(app, Intent(Intent.ACTION_MEDIA_BUTTON))
        receiver.onReceive(app, mediaButtonIntent(keyEvent(KeyEvent.ACTION_DOWN, 12_000L, 14, keyCode = KeyEvent.KEYCODE_VOLUME_UP)))
        assertEquals(0, env.recorder.recordings)
        assertFalse(voiceKeeper.holding)

        // Authentic system-routed ACTION_MEDIA_BUTTON with KEYCODE_HEADSETHOOK queues VoiceCallService and records once admitted.
        receiver.onReceive(app, mediaButtonIntent(keyEvent(KeyEvent.ACTION_DOWN, 13_000L, 14, keyCode = KeyEvent.KEYCODE_HEADSETHOOK)))
        receiver.onReceive(app, mediaButtonIntent(keyEvent(KeyEvent.ACTION_UP, 13_000L, 14, keyCode = KeyEvent.KEYCODE_HEADSETHOOK)))
        val serviceIntent = Shadows.shadowOf(app).nextStartedService
        assertEquals(VoiceCallService::class.java.name, serviceIntent?.component?.className)
        val serviceController = Robolectric.buildService(VoiceCallService::class.java, serviceIntent).create().startCommand(0, 1)
        awaitRecording(env.recorder, 1, "Private receiver press must start recording after FGS admission")
        assertEquals(VoicePhase.Listening, env.voice.chat.value.phase)
        assertNull(Shadows.shadowOf(app).nextStartedActivity)

        // MediaSession onStop discards the recording without submitting.
        env.mediaSession.callerInfoProvider = { Process.SYSTEM_UID to "android" }
        env.mediaSession.callback.onStop()
        awaitPhase(env.voice, VoicePhase.Off, "Trusted MediaSession onStop must end hidden Talk")
        testScheduler.runCurrent()
        assertEquals(1, env.recorder.cancelled)
        assertEquals(0, env.transcribes.size)
        assertFalse(voiceKeeper.holding)
        serviceController.destroy()
    }

    @Test
    fun competingAudioReadAloudAndOsFgsRefusalKeepPrecedenceAndFailClosed() = runTest {
        val env = createAndroidEnv()
        env.mediaSession.callerInfoProvider = { Process.BLUETOOTH_UID to "com.android.bluetooth" }
        val audioManager = app.getSystemService(AudioManager::class.java)

        // Active music playback keeps precedence over starting hidden Talk.
        Shadows.shadowOf(audioManager).setIsMusicActive(true)
        assertFalse(env.mediaSession.callback.onMediaButtonEvent(mediaButtonIntent(keyEvent(KeyEvent.ACTION_DOWN, 15_000L, 15))))
        assertEquals(0, env.recorder.recordings)
        Shadows.shadowOf(audioManager).setIsMusicActive(false)

        // Ongoing telecom call keeps precedence.
        audioManager.mode = AudioManager.MODE_IN_CALL
        assertFalse(env.mediaSession.callback.onMediaButtonEvent(mediaButtonIntent(keyEvent(KeyEvent.ACTION_DOWN, 15_100L, 15))))
        assertEquals(0, env.recorder.recordings)
        audioManager.mode = AudioManager.MODE_NORMAL

        // Active Read aloud deactivates Talk's MediaSession and keeps precedence.
        readAloudKeeper.hold(
            object : ReadAloudControls {
                override fun pause() = Unit
                override fun resume() = Unit
                override fun stop() = Unit
            },
        )
        testScheduler.runCurrent()
        assertFalse(env.mediaSession.mediaSession?.isActive == true)
        assertFalse(env.mediaSession.callback.onMediaButtonEvent(mediaButtonIntent(keyEvent(KeyEvent.ACTION_DOWN, 15_200L, 15))))
        readAloudKeeper.release()
        testScheduler.runCurrent()
        assertTrue(env.mediaSession.mediaSession?.isActive == true)

        // Missing RECORD_AUDIO permission fails closed.
        Shadows.shadowOf(app).denyPermissions(Manifest.permission.RECORD_AUDIO)
        assertFalse(env.mediaSession.callback.onMediaButtonEvent(mediaButtonIntent(keyEvent(KeyEvent.ACTION_DOWN, 15_300L, 15))))
        assertEquals(0, env.recorder.recordings)
        Shadows.shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO)

        // Foreground voiceKeyEvent dedup + VoiceCallService microphone foreground lifecycle + OS refusal fail-closed.
        val fgRecorder = QuietRecorder()
        val fgVoice = VoiceController(
            audio = audioApi("Stop.", env.transcribes, StandardTestDispatcher(testScheduler)),
            recorder = fgRecorder,
            player = SilentPlayer(),
            scope = backgroundScope,
            appScope = backgroundScope,
            keepAlive = voiceKeeper,
        )
        val owner = Any().also { boundOwners += it }
        VoiceButton.bind(owner, fgVoice, canStart = { true }) {
            fgVoice.startChat(env.host.session.value!!, gateway, profile = null, mode = VoiceMode.Manual)
        }
        VoiceButton.resumed(owner, true)

        assertTrue(voiceKeyEvent(keyEvent(KeyEvent.ACTION_DOWN, downTime = 20_000L, deviceId = 12, repeat = 0)))
        awaitRecording(fgRecorder, 1, "Foreground voiceKeyEvent must start recording")
        assertTrue(voiceKeyEvent(keyEvent(KeyEvent.ACTION_DOWN, downTime = 20_000L, deviceId = 12, repeat = 1)))
        assertTrue(voiceKeyEvent(keyEvent(KeyEvent.ACTION_UP, downTime = 20_000L, deviceId = 12, repeat = 0)))
        assertEquals(0, fgRecorder.finishes)

        val serviceController = Robolectric.buildService(VoiceCallService::class.java).create().startCommand(0, 1)
        val serviceShadow = Shadows.shadowOf(serviceController.get())
        assertEquals(ChatNotifications.VOICE_ID, serviceShadow.lastForegroundNotificationId)
        assertFalse(serviceShadow.isStoppedBySelf)
        assertNull(Shadows.shadowOf(app).nextStartedActivity)

        fgVoice.onBackground()
        voiceKeeper.lost()
        awaitPhase(fgVoice, VoicePhase.Off, "FGS loss in background must end Talk")
        testScheduler.runCurrent()
        assertEquals(1, fgRecorder.cancelled)
        assertFalse(voiceKeeper.holding)
        serviceController.destroy()
    }

    /**
     * Enforces Android 15+'s background audio-focus rule against the real Robolectric [VoiceCallService] foreground
     * state: `acquireFocus` is denied unless `ServiceCompat.startForeground` has actually succeeded on the service.
     */
    private class ForegroundEnforcedAudioGate(
        private val delegate: AndroidTalkAudioGate,
        private val isForegroundServiceRunning: () -> Boolean,
    ) : BackgroundTalkAudioGate {
        var focusAcquires = 0
        var focusHeld = false

        override fun hasMicrophonePermission(): Boolean = delegate.hasMicrophonePermission()

        override fun competingAudioActive(): Boolean = delegate.competingAudioActive()

        override fun acquireFocus(onFocusLost: () -> Unit): Boolean {
            focusAcquires++
            if (!isForegroundServiceRunning()) return false
            val granted = delegate.acquireFocus(onFocusLost)
            if (granted) focusHeld = true
            return granted
        }

        override fun releaseFocus() {
            focusHeld = false
            delegate.releaseFocus()
        }
    }

    private suspend fun TestScope.createDelayedAdmissionEnv(
        isForegroundServiceRunning: () -> Boolean,
    ): Pair<AndroidTalkEnv, ForegroundEnforcedAudioGate> {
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
        val recorder = QuietRecorder()
        val voice = VoiceController(
            audio = audioApi("Stop.", transcribes, dispatcher),
            recorder = recorder,
            player = SilentPlayer(),
            scope = backgroundScope,
            appScope = backgroundScope,
            keepAlive = voiceKeeper,
        )
        val rawGate = AndroidTalkAudioGate(app, readAloudKeeper)
        val enforcedGate = ForegroundEnforcedAudioGate(rawGate, isForegroundServiceRunning)
        val controller = BackgroundTalkController(
            host = host,
            gateways = gateways,
            connection = connection,
            settings = settings,
            voice = voice,
            audioGate = enforcedGate,
            scope = backgroundScope,
            isAuthorized = { true },
            isReadAloudActive = { readAloudKeeper.holding },
            extraSignals = listOf(readAloudKeeper.held),
        )
        val mediaSession = TalkMediaSession(app, controller)
        activeMediaSession = mediaSession
        if (GlobalContext.getOrNull() != null) stopKoin()
        startKoin {
            modules(
                module {
                    single { ChatNotifications(app) }
                    single { voiceKeeper }
                    single { readAloudKeeper }
                    single { mediaSession }
                },
            )
        }
        host.open(gateway, "session-eligible", "Eligible chat", profile = null)
        mediaSession.start()
        testScheduler.runCurrent()
        return AndroidTalkEnv(host, settings, recorder, voice, rawGate, controller, mediaSession, transcribes) to enforcedGate
    }

    @Test
    fun delayedVoiceCallServiceAdmissionGatesFocusAndRecordUntilStartForegroundSucceeds() = runTest {
        var currentService: VoiceCallService? = null
        val (env, gate) = createDelayedAdmissionEnv {
            val service = currentService ?: return@createDelayedAdmissionEnv false
            val shadow = Shadows.shadowOf(service)
            shadow.lastForegroundNotification != null &&
                shadow.lastForegroundNotificationId == ChatNotifications.VOICE_ID &&
                !shadow.isStoppedBySelf
        }
        env.mediaSession.callerInfoProvider = { Process.BLUETOOTH_UID to "com.android.bluetooth" }

        // Press queues VoiceCallService synchronously, but onStartCommand/startForeground has not run yet.
        val firstDown = env.mediaSession.callback.onMediaButtonEvent(
            mediaButtonIntent(keyEvent(KeyEvent.ACTION_DOWN, downTime = 25_000L, deviceId = 18)),
        )
        val firstUp = env.mediaSession.callback.onMediaButtonEvent(
            mediaButtonIntent(keyEvent(KeyEvent.ACTION_UP, downTime = 25_000L, deviceId = 18)),
        )
        testScheduler.runCurrent()

        assertTrue(firstDown, "Trusted media-button press must queue foreground service start synchronously")
        assertTrue(firstUp)
        assertTrue(voiceKeeper.holding)
        val serviceIntent = Shadows.shadowOf(app).nextStartedService
        assertEquals(VoiceCallService::class.java.name, serviceIntent?.component?.className)
        assertEquals(0, gate.focusAcquires, "Must not request audio focus before VoiceCallService enters foreground")
        assertFalse(gate.focusHeld)
        assertEquals(0, env.recorder.recordings, "Must not open microphone before VoiceCallService enters foreground")
        assertEquals(0, env.transcribes.size)

        // A second press while still pending admission is consumed without submitting an empty recording once admitted.
        assertTrue(
            env.mediaSession.callback.onMediaButtonEvent(
                mediaButtonIntent(keyEvent(KeyEvent.ACTION_DOWN, downTime = 25_500L, deviceId = 18)),
            ),
        )
        assertTrue(
            env.mediaSession.callback.onMediaButtonEvent(
                mediaButtonIntent(keyEvent(KeyEvent.ACTION_UP, downTime = 25_500L, deviceId = 18)),
            ),
        )
        assertEquals(0, gate.focusAcquires)
        assertEquals(0, env.recorder.recordings)

        // Now run the real VoiceCallService.onStartCommand so ServiceCompat.startForeground actually succeeds.
        val serviceController = Robolectric.buildService(VoiceCallService::class.java, serviceIntent).create()
        currentService = serviceController.get()
        serviceController.startCommand(0, 1)
        testScheduler.runCurrent()

        val serviceShadow = Shadows.shadowOf(serviceController.get())
        assertEquals(ChatNotifications.VOICE_ID, serviceShadow.lastForegroundNotificationId)
        assertFalse(serviceShadow.isStoppedBySelf)
        assertEquals(1, gate.focusAcquires, "Audio focus must be requested once VoiceCallService is admitted in foreground")
        assertTrue(gate.focusHeld)
        awaitRecording(env.recorder, 1, "Admitted hidden Talk must start recording")
        assertEquals(VoicePhase.Listening, env.voice.chat.value.phase)
        assertEquals(0, env.recorder.finishes)
        assertNull(Shadows.shadowOf(app).nextStartedActivity)

        // Second distinct press submits the quiet valid recording once and releases focus and service hold.
        assertTrue(
            env.mediaSession.callback.onMediaButtonEvent(
                mediaButtonIntent(keyEvent(KeyEvent.ACTION_DOWN, downTime = 26_000L, deviceId = 18)),
            ),
        )
        assertTrue(
            env.mediaSession.callback.onMediaButtonEvent(
                mediaButtonIntent(keyEvent(KeyEvent.ACTION_UP, downTime = 26_000L, deviceId = 18)),
            ),
        )
        awaitPhase(env.voice, VoicePhase.Off, "Second press must submit and return hidden Talk to Off")
        testScheduler.runCurrent()
        assertEquals(1, env.recorder.finishes)
        assertEquals(1, env.transcribes.size)
        assertFalse(voiceKeeper.holding)
        assertFalse(gate.focusHeld)
        serviceController.destroy()
    }

    @Test
    fun pendingServiceDenialOrEndWithLateStartCommandNeverAcquiresFocusOrRecords() = runTest {
        var currentService: VoiceCallService? = null
        val (env, gate) = createDelayedAdmissionEnv {
            val service = currentService ?: return@createDelayedAdmissionEnv false
            val shadow = Shadows.shadowOf(service)
            shadow.lastForegroundNotification != null &&
                shadow.lastForegroundNotificationId == ChatNotifications.VOICE_ID &&
                !shadow.isStoppedBySelf
        }
        env.mediaSession.callerInfoProvider = { Process.BLUETOOTH_UID to "com.android.bluetooth" }

        // Case 1: OS refuses foreground service before admission, followed by a late onStartCommand.
        assertTrue(
            env.mediaSession.callback.onMediaButtonEvent(
                mediaButtonIntent(keyEvent(KeyEvent.ACTION_DOWN, downTime = 27_000L, deviceId = 19)),
            ),
        )
        testScheduler.runCurrent()
        val deniedIntent = Shadows.shadowOf(app).nextStartedService
        assertEquals(VoiceCallService::class.java.name, deniedIntent?.component?.className)
        assertTrue(voiceKeeper.holding)
        assertEquals(0, gate.focusAcquires)
        assertEquals(0, env.recorder.recordings)
        assertEquals(0, env.transcribes.size)

        voiceKeeper.lost(assertNotNull(deniedIntent).getLongExtra(VoiceCallService.EXTRA_GENERATION, 0L))
        testScheduler.runCurrent()
        assertEquals(VoicePhase.Off, env.voice.chat.value.phase)
        assertFalse(voiceKeeper.holding)
        assertEquals(0, gate.focusAcquires)
        assertEquals(0, env.recorder.recordings)
        assertEquals(0, env.transcribes.size)

        val lateDenied = Robolectric.buildService(VoiceCallService::class.java, deniedIntent).create()
        currentService = lateDenied.get()
        lateDenied.startCommand(0, 1)
        testScheduler.runCurrent()
        assertTrue(Shadows.shadowOf(lateDenied.get()).isStoppedBySelf)
        assertEquals(0, gate.focusAcquires)
        assertEquals(0, env.recorder.recordings)
        assertEquals(0, env.transcribes.size)
        lateDenied.destroy()
        currentService = null

        // Case 2: Explicit End while admission is pending, followed by a late onStartCommand.
        assertTrue(
            env.mediaSession.callback.onMediaButtonEvent(
                mediaButtonIntent(keyEvent(KeyEvent.ACTION_DOWN, downTime = 28_000L, deviceId = 19)),
            ),
        )
        testScheduler.runCurrent()
        val endedIntent = Shadows.shadowOf(app).nextStartedService
        assertEquals(VoiceCallService::class.java.name, endedIntent?.component?.className)
        assertTrue(voiceKeeper.holding)
        assertEquals(0, gate.focusAcquires)
        assertEquals(0, env.recorder.recordings)

        env.mediaSession.callback.onStop()
        testScheduler.runCurrent()
        assertEquals(VoicePhase.Off, env.voice.chat.value.phase)
        assertFalse(voiceKeeper.holding)

        val lateEnded = Robolectric.buildService(VoiceCallService::class.java, endedIntent).create()
        currentService = lateEnded.get()
        lateEnded.startCommand(0, 2)
        testScheduler.runCurrent()
        assertTrue(Shadows.shadowOf(lateEnded.get()).isStoppedBySelf)
        assertEquals(0, gate.focusAcquires)
        assertEquals(0, env.recorder.recordings)
        assertEquals(0, env.transcribes.size)
        lateEnded.destroy()
        currentService = null

        // Case 3: A stale start intent from an ended turn must not admit a newer pending turn.
        assertTrue(
            env.mediaSession.callback.onMediaButtonEvent(
                mediaButtonIntent(keyEvent(KeyEvent.ACTION_DOWN, downTime = 29_000L, deviceId = 19)),
            ),
        )
        val staleIntent = Shadows.shadowOf(app).nextStartedService
        assertNotNull(staleIntent, "Initial press must queue a VoiceCallService start intent")
        assertEquals(VoiceCallService::class.java.name, staleIntent.component?.className)
        env.mediaSession.callback.onStop()
        awaitPhase(env.voice, VoicePhase.Off, "Immediate End before dispatch must reset Talk to Off")
        assertFalse(voiceKeeper.holding, "Immediate End must release the pending foreground service hold")

        assertTrue(
            env.mediaSession.callback.onMediaButtonEvent(
                mediaButtonIntent(keyEvent(KeyEvent.ACTION_DOWN, downTime = 29_500L, deviceId = 19)),
            ),
        )
        val freshIntent = Shadows.shadowOf(app).nextStartedService
        assertNotNull(freshIntent, "Fresh press after End must queue a new VoiceCallService start intent")
        assertEquals(VoiceCallService::class.java.name, freshIntent.component?.className)
        assertTrue(voiceKeeper.holding)
        testScheduler.runCurrent()

        val serviceController = Robolectric.buildService(VoiceCallService::class.java, staleIntent).create()
        currentService = serviceController.get()
        serviceController.startCommand(0, 3)
        testScheduler.runCurrent()
        assertFalse(Shadows.shadowOf(serviceController.get()).isStoppedBySelf)
        assertEquals(0, gate.focusAcquires, "Stale generation start must not admit the newer turn")
        assertEquals(0, env.recorder.recordings)

        // A service command untagged with the current hidden hold may enter foreground but cannot admit capture.
        serviceController.get().onStartCommand(Intent(app, VoiceCallService::class.java), 0, 4)
        voiceKeeper.lost(0L)
        testScheduler.runCurrent()
        assertEquals(VoicePhase.Connecting, env.voice.chat.value.phase)
        assertEquals(0, gate.focusAcquires, "Generation zero must not acknowledge a hidden turn")
        assertEquals(0, env.recorder.recordings)

        // Now deliver the fresh, positively tagged generation intent: the newer turn admits cleanly.
        assertTrue(freshIntent.getLongExtra(VoiceCallService.EXTRA_GENERATION, 0L) > 0L)
        serviceController.get().onStartCommand(freshIntent, 0, 5)
        testScheduler.runCurrent()
        assertEquals(1, gate.focusAcquires, "Fresh generation start must admit audio focus")
        awaitRecording(env.recorder, 1, "Fresh generation start must open recording")
        assertEquals(VoicePhase.Listening, env.voice.chat.value.phase)
        env.mediaSession.callback.onStop()
        awaitPhase(env.voice, VoicePhase.Off, "End after fresh admission must return Talk to Off")
        testScheduler.runCurrent()
        serviceController.destroy()
    }

    @Test
    fun mediaSessionCallbackRejectsAbsentUnknownAndForeignUidComAndroidCallersWhileTrustedSystemWorks() = runTest {
        val env = createAndroidEnv()

        // Absent (null) currentControllerInfo must fail closed with no command or microphone effect.
        env.mediaSession.callerInfoProvider = { null }
        assertFalse(
            env.mediaSession.callback.onMediaButtonEvent(
                mediaButtonIntent(keyEvent(KeyEvent.ACTION_DOWN, downTime = 30_000L, deviceId = 21)),
            ),
        )
        assertEquals(0, env.recorder.recordings)
        assertFalse(voiceKeeper.holding)

        // Unknown/invalid UID must fail closed even with a privileged-looking package name.
        env.mediaSession.callerInfoProvider = { -1 to "android.media.session.MediaController" }
        assertFalse(
            env.mediaSession.callback.onMediaButtonEvent(
                mediaButtonIntent(keyEvent(KeyEvent.ACTION_DOWN, downTime = 30_100L, deviceId = 21)),
            ),
        )
        assertFalse(TalkMediaSession.isTrustedCaller(-1, "com.android.systemui", Process.myUid()))
        assertFalse(TalkMediaSession.isTrustedCaller(-1, "com.android.bluetooth", Process.myUid()))
        assertEquals(0, env.recorder.recordings)
        assertFalse(voiceKeeper.holding)

        // Ordinary foreign app UIDs claiming com.android.* package names must be rejected.
        assertFalse(TalkMediaSession.isTrustedCaller(10_999, "com.android.systemui", Process.myUid()))
        assertFalse(TalkMediaSession.isTrustedCaller(10_999, "com.android.bluetooth", Process.myUid()))
        assertFalse(TalkMediaSession.isTrustedCaller(10_999, "com.android.shell", Process.myUid()))

        env.mediaSession.callerInfoProvider = { 10_999 to "com.android.systemui" }
        assertFalse(
            env.mediaSession.callback.onMediaButtonEvent(
                mediaButtonIntent(keyEvent(KeyEvent.ACTION_DOWN, downTime = 30_200L, deviceId = 21)),
            ),
        )
        env.mediaSession.callerInfoProvider = { 10_999 to "com.android.bluetooth" }
        assertFalse(
            env.mediaSession.callback.onMediaButtonEvent(
                mediaButtonIntent(keyEvent(KeyEvent.ACTION_DOWN, downTime = 30_300L, deviceId = 21)),
            ),
        )
        assertEquals(0, env.recorder.recordings)
        assertFalse(voiceKeeper.holding)

        // Trusted system/Bluetooth/own UIDs, platform-certified controllers, and private receiver remain accepted.
        assertTrue(TalkMediaSession.isTrustedCaller(Process.SYSTEM_UID, "android", Process.myUid()))
        assertTrue(TalkMediaSession.isTrustedCaller(Process.BLUETOOTH_UID, "com.android.bluetooth", Process.myUid()))
        assertTrue(TalkMediaSession.isTrustedCaller(Process.myUid(), app.packageName, Process.myUid()))
        assertTrue(
            TalkMediaSession.isTrustedCaller(
                uid = 10_500,
                packageName = "com.android.systemui",
                ownUid = Process.myUid(),
                isPlatformSigned = { uid, pkg -> uid == 10_500 && pkg == "com.android.systemui" },
            ),
        )

        env.mediaSession.callerInfoProvider = { Process.SYSTEM_UID to "android" }
        assertTrue(
            env.mediaSession.callback.onMediaButtonEvent(
                mediaButtonIntent(keyEvent(KeyEvent.ACTION_DOWN, downTime = 30_400L, deviceId = 21)),
            ),
        )
        assertTrue(voiceKeeper.holding)

        // Absent or foreign-UID callers must not be able to stop an active Talk session via onStop().
        env.mediaSession.callerInfoProvider = { null }
        env.mediaSession.callback.onStop()
        env.mediaSession.callerInfoProvider = { 10_999 to "com.android.systemui" }
        env.mediaSession.callback.onStop()
        assertTrue(voiceKeeper.holding)

        env.mediaSession.callerInfoProvider = { Process.SYSTEM_UID to "android" }
        env.mediaSession.callback.onStop()
        awaitPhase(env.voice, VoicePhase.Off, "Trusted system onStop must end pending Talk without hanging")
        testScheduler.runCurrent()
        assertFalse(voiceKeeper.holding)

        // A direct invocation verifies the private receiver's handler, not that the OS will route to it.
        while (Shadows.shadowOf(app).nextStartedService != null) {}
        TalkMediaButtonReceiver().onReceive(
            app,
            mediaButtonIntent(keyEvent(KeyEvent.ACTION_DOWN, downTime = 30_500L, deviceId = 21)),
        )
        assertTrue(voiceKeeper.holding)
        assertEquals(VoiceCallService::class.java.name, Shadows.shadowOf(app).nextStartedService?.component?.className)
        env.mediaSession.callback.onStop()
        awaitPhase(env.voice, VoicePhase.Off, "Trusted system onStop must end private-receiver Talk without hanging")
        testScheduler.runCurrent()
        assertFalse(voiceKeeper.holding)
    }

    private fun queryReceivers(pm: PackageManager, intent: Intent) =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.queryBroadcastReceivers(intent, PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_DISABLED_COMPONENTS.toLong()))
        } else {
            @Suppress("DEPRECATION")
            pm.queryBroadcastReceivers(intent, PackageManager.MATCH_DISABLED_COMPONENTS)
        }

    private fun queryServices(pm: PackageManager, intent: Intent) =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.queryIntentServices(intent, PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_DISABLED_COMPONENTS.toLong()))
        } else {
            @Suppress("DEPRECATION")
            pm.queryIntentServices(intent, PackageManager.MATCH_DISABLED_COMPONENTS)
        }
}
