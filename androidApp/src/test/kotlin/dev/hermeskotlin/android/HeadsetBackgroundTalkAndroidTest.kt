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
        val audioGate = AndroidTalkAudioGate(app, readAloudKeeper, voiceKeeper)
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
    ): KeyEvent = KeyEvent(downTime, downTime, action, keyCode, repeat, 0, deviceId, 0)

    private fun mediaButtonIntent(event: KeyEvent): Intent =
        Intent(Intent.ACTION_MEDIA_BUTTON).putExtra(Intent.EXTRA_KEY_EVENT, event)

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
        assertEquals(
            PlaybackState.STATE_STOPPED,
            session.controller.playbackState?.state,
            "Standby Talk MediaSession must not claim STATE_PLAYING",
        )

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
        assertEquals(1, env.recorder.started.receive())
        assertEquals(VoicePhase.Listening, env.voice.chat.value.phase)
        assertTrue(voiceKeeper.holding)
        assertEquals(VoiceCallService::class.java.name, Shadows.shadowOf(app).nextStartedService?.component?.className)
        assertNull(Shadows.shadowOf(app).nextStartedActivity)

        val secondDown = env.mediaSession.callback.onMediaButtonEvent(
            mediaButtonIntent(keyEvent(KeyEvent.ACTION_DOWN, downTime = 11_000L, deviceId = 11)),
        )
        val secondUp = env.mediaSession.callback.onMediaButtonEvent(
            mediaButtonIntent(keyEvent(KeyEvent.ACTION_UP, downTime = 11_000L, deviceId = 11)),
        )

        assertTrue(secondDown)
        assertTrue(secondUp)
        env.voice.chat.first { it.phase == VoicePhase.Off }
        testScheduler.runCurrent()
        assertEquals(1, env.recorder.finishes)
        assertEquals(1, env.transcribes.size)
        assertFalse(voiceKeeper.holding)
        assertNull(Shadows.shadowOf(app).nextStartedActivity)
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

        // Authentic system-routed ACTION_MEDIA_BUTTON with KEYCODE_HEADSETHOOK starts and finishes Talk.
        receiver.onReceive(app, mediaButtonIntent(keyEvent(KeyEvent.ACTION_DOWN, 13_000L, 14, keyCode = KeyEvent.KEYCODE_HEADSETHOOK)))
        receiver.onReceive(app, mediaButtonIntent(keyEvent(KeyEvent.ACTION_UP, 13_000L, 14, keyCode = KeyEvent.KEYCODE_HEADSETHOOK)))
        assertEquals(1, env.recorder.started.receive())
        assertEquals(VoicePhase.Listening, env.voice.chat.value.phase)
        assertNull(Shadows.shadowOf(app).nextStartedActivity)

        // MediaSession onStop discards the recording without submitting.
        env.mediaSession.callerInfoProvider = { Process.SYSTEM_UID to "android" }
        env.mediaSession.callback.onStop()
        env.voice.chat.first { it.phase == VoicePhase.Off }
        testScheduler.runCurrent()
        assertEquals(1, env.recorder.cancelled)
        assertEquals(0, env.transcribes.size)
        assertFalse(voiceKeeper.holding)
    }

    @Test
    fun competingAudioReadAloudAndOsFgsRefusalKeepPrecedenceAndFailClosed() = runTest {
        val env = createAndroidEnv()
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
        assertEquals(1, fgRecorder.started.receive())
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
        fgVoice.chat.first { it.phase == VoicePhase.Off }
        testScheduler.runCurrent()
        assertEquals(1, fgRecorder.cancelled)
        assertFalse(voiceKeeper.holding)
        serviceController.destroy()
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
