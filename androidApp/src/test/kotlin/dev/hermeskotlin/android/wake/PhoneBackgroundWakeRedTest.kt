package dev.hermeskotlin.android.wake

import android.Manifest
import android.app.Activity
import android.app.Application
import android.app.Notification
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.PermissionInfo
import android.content.pm.ResolveInfo
import android.content.pm.ServiceInfo
import android.media.AudioManager
import android.os.Bundle
import android.os.Looper
import android.os.PowerManager
import android.speech.RecognitionService
import android.speech.SpeechRecognizer
import dev.hermeskotlin.android.notify.AppVisibility
import dev.hermeskotlin.android.notify.ChatNotifications
import dev.hermeskotlin.android.notify.RestartReceiver
import dev.hermeskotlin.android.notify.VoiceCallService
import dev.hermeskotlin.core.auth.AuthApi
import dev.hermeskotlin.core.auth.NativeSession
import dev.hermeskotlin.core.auth.NativeTokens
import dev.hermeskotlin.core.auth.PersistentCookiesStorage
import dev.hermeskotlin.core.bots.BotChats
import dev.hermeskotlin.core.bots.BotsApi
import dev.hermeskotlin.core.chat.ChatHost
import dev.hermeskotlin.core.chat.ChatMessage
import dev.hermeskotlin.core.connection.GatewayConnection
import dev.hermeskotlin.core.gateway.GatewayRepository
import dev.hermeskotlin.core.gateway.GatewayUrl
import dev.hermeskotlin.core.gateway.SavedGateway
import dev.hermeskotlin.core.network.createHttpClient
import dev.hermeskotlin.core.profiles.ProfileStore
import dev.hermeskotlin.core.profiles.ProfilesApi
import dev.hermeskotlin.core.sessions.SessionsApi
import dev.hermeskotlin.core.settings.AppSettings
import dev.hermeskotlin.core.settings.SettingsStore
import dev.hermeskotlin.core.storage.InMemoryKeyValueStore
import dev.hermeskotlin.core.voice.AudioApi
import dev.hermeskotlin.core.voice.DeviceLock
import dev.hermeskotlin.core.voice.Recording
import dev.hermeskotlin.core.voice.SpeechPlayer
import dev.hermeskotlin.core.voice.SpokenAudio
import dev.hermeskotlin.core.voice.VoiceActivity
import dev.hermeskotlin.core.voice.VoiceKeepAlive
import dev.hermeskotlin.core.voice.VoiceRecorder
import dev.hermeskotlin.core.wear.WatchOutbox
import dev.hermeskotlin.core.wear.WatchRelay
import dev.hermeskotlin.ui.voice.BackgroundWakeVoiceKeepAlive
import dev.hermeskotlin.ui.voice.PhoneBackgroundVoiceOwner
import dev.hermeskotlin.ui.voice.VoiceController
import dev.hermeskotlin.ui.voice.VoiceMedia
import dev.hermeskotlin.ui.voice.VoicePhase
import dev.hermeskotlin.ui.voice.WakeTarget
import dev.hermeskotlin.wearlink.AndroidWakeRecognizer
import dev.hermeskotlin.wearlink.WAKE_PLAYBACK_COOLDOWN_MS
import dev.hermeskotlin.wearlink.WakeSessionEnd
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSpeechRecognizer
import java.time.Duration
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * Android Phone background wake phrase tests at the real manifest, [PhoneWakeService], [PhoneWakeController],
 * [AndroidWakeRecognizer], and [PhoneBackgroundVoiceOwner] entry boundaries on Robolectric.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class PhoneBackgroundWakeRedTest {

    private val app: Application = RuntimeEnvironment.getApplication()
    private val powerManager: PowerManager = app.getSystemService(PowerManager::class.java)
    private val audioManager: AudioManager = app.getSystemService(AudioManager::class.java)

    private val scopes = mutableListOf<CoroutineScope>()
    private val wakeOwners = mutableListOf<Any>()
    private val controllers = mutableListOf<PhoneWakeController>()
    private val stores = mutableListOf<SettingsStore>()
    private var ownsKoin = false

    @After
    fun tearDown() {
        audioManager.isMicrophoneMute = false
        controllers.forEach { it.stop() }
        controllers.clear()
        stores.forEach { it.update { AppSettings() } }
        wakeOwners.forEach { owner ->
            WakeTarget.resumed(owner, false)
            WakeTarget.unbind(owner)
        }
        wakeOwners.clear()
        VoiceMedia.wakeHolds(false)
        idle()
        scopes.forEach { it.cancel() }
        scopes.clear()
        stores.clear()
        if (ownsKoin) stopKoin()
    }

    private fun idle(ms: Long = 0L) {
        val looper = shadowOf(Looper.getMainLooper())
        if (ms > 0L) looper.idleFor(Duration.ofMillis(ms)) else looper.idle()
    }

    private fun grantWakePermissions() {
        shadowOf(app).grantPermissions(
            Manifest.permission.RECORD_AUDIO,
            Manifest.permission.POST_NOTIFICATIONS,
        )
    }

    private fun recognitionService(pkg: String, name: String) {
        val info = ResolveInfo().apply {
            serviceInfo = ServiceInfo().apply {
                packageName = pkg
                this.name = name
            }
        }
        shadowOf(app.packageManager).addResolveInfoForIntent(Intent(RecognitionService.SERVICE_INTERFACE), info)
    }

    private class SuspendingRecorder : VoiceRecorder {
        var calls = 0
        var lastActivity: VoiceActivity? = null

        override suspend fun record(activity: VoiceActivity, onLevel: (Float) -> Unit, onSpeech: () -> Unit): Recording {
            calls++
            lastActivity = activity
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

    private class NoOpPlayer : SpeechPlayer {
        override suspend fun play(audio: SpokenAudio) = Unit
    }

    private class FakeVoiceKeepAlive(var admit: Boolean = false) : VoiceKeepAlive {
        var holds = 0
        var releases = 0

        override fun hold(onEnd: () -> Unit, onLost: () -> Unit): Boolean {
            holds++
            return admit
        }

        override fun release() {
            releases++
        }
    }

    private class Harness(
        val scope: CoroutineScope,
        val settings: SettingsStore,
        val visibility: AppVisibility,
        val host: ChatHost,
        val gateways: GatewayRepository,
        val tokens: NativeTokens,
        val relay: WatchRelay,
        val audio: AudioApi,
        val notifications: ChatNotifications,
        val standby: PhoneWakeStandbyKeeper,
        val recorder: SuspendingRecorder,
        val userVoiceKeepAlive: FakeVoiceKeepAlive,
        val backgroundOwner: PhoneBackgroundVoiceOwner,
        val controller: PhoneWakeController,
        val gateway: GatewayUrl,
    )

    private fun createHarness(
        onDeviceAvailable: Boolean = false,
        admitUserVoiceService: Boolean = false,
        locked: () -> Boolean = { false },
        seedVerifiedSession: Boolean = false,
    ): Harness {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate).also { scopes += it }
        val settings = SettingsStore(InMemoryKeyValueStore(), scope).also { stores += it }
        val visibility = AppVisibility(app)
        val cookies = PersistentCookiesStorage(InMemoryKeyValueStore())
        val tokens = NativeTokens(InMemoryKeyValueStore())
        val http = createHttpClient(MockEngine { respond("", HttpStatusCode.ServiceUnavailable) }, cookies)
        val auth = AuthApi(http, cookies, tokens)
        val connection = GatewayConnection(auth, { _, _ -> awaitCancellation() }, scope)
        val sessions = SessionsApi(http)
        val audio = AudioApi(http)
        val host = ChatHost(connection, sessions, scope)
        val gateways = GatewayRepository(InMemoryKeyValueStore())
        val bots = BotsApi(connection)
        val outbox = object : WatchOutbox {
            override suspend fun send(node: String, path: String, data: ByteArray): Boolean = false
            override suspend fun stream(node: String, path: String, data: ByteArray): Boolean = false
        }
        val relay = WatchRelay(
            gateways = gateways,
            auth = auth,
            profiles = ProfileStore(InMemoryKeyValueStore()),
            connection = connection,
            sessions = sessions,
            audio = audio,
            host = host,
            appScope = scope,
            outbox = outbox,
            bots = bots,
            botChats = BotChats(bots),
            settings = settings,
            profilesApi = ProfilesApi(http),
        )
        val notifications = ChatNotifications(app)
        val standby = PhoneWakeStandbyKeeper(app)
        if (ownsKoin) stopKoin()
        startKoin {
            modules(module {
                single { standby }
                single { notifications }
            })
        }
        ownsKoin = true

        val recorder = SuspendingRecorder()
        val userVoiceKeepAlive = FakeVoiceKeepAlive(admit = admitUserVoiceService)
        val bridgeKeepAlive = BackgroundWakeVoiceKeepAlive(userVoiceKeepAlive, standby.armed, { userVoiceKeepAlive.admit })
        val backgroundOwner = PhoneBackgroundVoiceOwner(
            host = host,
            gateways = gateways,
            auth = auth,
            connection = connection,
            settings = settings,
            audio = audio,
            recorder = recorder,
            player = NoOpPlayer(),
            appScope = scope,
            keepAlive = bridgeKeepAlive,
            deviceLock = DeviceLock(locked),
            canRecord = {
                app.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED &&
                    !audioManager.isMicrophoneMute
            },
            standbyArmed = standby.armed,
            canPlaySpeech = { true },
            dispatcher = Dispatchers.Main.immediate,
        )
        val gateway = GatewayUrl.parse("https://hermes.example")
        if (seedVerifiedSession) {
            scope.launch {
                gateways.save(SavedGateway(gateway.value))
                tokens.set(gateway, NativeSession(accessToken = "tok-1", refreshToken = "ref-1"))
            }
            host.open(gateway, storedSessionId = "chat-verified-1", title = "Work")
            idle()
        }
        val controller = PhoneWakeController(
            context = app,
            settings = settings,
            visibility = visibility,
            relay = relay,
            standby = standby,
            backgroundWake = backgroundOwner::startWake,
            onStopBackgroundCapture = backgroundOwner::onStandbyStopped,
            recognizerFactory = { onDeviceOnly ->
                AndroidWakeRecognizer(
                    context = app,
                    onDeviceAvailable = { onDeviceAvailable },
                    onDeviceOnly = onDeviceOnly,
                    createOnDevice = { SpeechRecognizer.createSpeechRecognizer(it) },
                    korean = { false },
                )
            },
            deviceLocked = locked,
        ).also { controllers += it }
        return Harness(
            scope, settings, visibility, host, gateways, tokens, relay, audio, notifications,
            standby, recorder, userVoiceKeepAlive, backgroundOwner, controller, gateway,
        )
    }

    @Suppress("DEPRECATION")
    @Test
    fun phoneObsoleteStandbyStartDrainsOnceWithoutArmingOrStoppingTheReplacement() {
        grantWakePermissions()
        val h = createHarness()
        val keeper = h.standby
        assertTrue(keeper.requestStart())
        assertTrue(keeper.requestStart())
        val first = assertNotNull(shadowOf(app).nextStartedService)
        assertNull(shadowOf(app).nextStartedService, "pending start must be requested only once")
        keeper.release()
        assertTrue(keeper.requestStart())
        val next = assertNotNull(shadowOf(app).nextStartedService)
        var promotions = 0
        val old = Robolectric.buildService(PhoneWakeService::class.java, first).create()
        old.get().foregroundAdmitter = { _, _, _, _ -> promotions++ }
        old.startCommand(0, 1)
        assertEquals(1, promotions, "obsolete but legitimate FGS request must drain")
        assertFalse(keeper.armed.value)
        assertFalse(shadowOf(old.get()).isStoppedBySelf, "replacement delivery is still pending")
        val current = Robolectric.buildService(PhoneWakeService::class.java, next).create()
        current.get().foregroundAdmitter = { _, _, _, _ -> promotions++ }
        current.startCommand(0, 2)
        assertTrue(keeper.armed.value)
        old.destroy()
        assertTrue(keeper.armed.value, "stale destroy must not disarm the replacement")
        current.destroy()
        assertFalse(keeper.armed.value, "actual service destruction invalidates admission")
        assertEquals(2, promotions)
    }

    @Test
    fun phoneManifestDeclaresDedicatedNonExportedMicrophoneFgsForBackgroundWake() {
        val pkgInfo = app.packageManager.getPackageInfo(
            app.packageName,
            PackageManager.GET_SERVICES or PackageManager.GET_PERMISSIONS,
        )
        val permissions = pkgInfo.requestedPermissions.orEmpty().toSet()
        assertTrue(Manifest.permission.FOREGROUND_SERVICE in permissions)
        assertTrue(Manifest.permission.FOREGROUND_SERVICE_MICROPHONE in permissions)

        val service = pkgInfo.services.orEmpty().firstOrNull { it.name == PhoneWakeService::class.java.name }
        assertNotNull(service, "androidApp manifest must declare PhoneWakeService")
        assertFalse(service.exported, "PhoneWakeService must be non-exported")
        assertTrue(
            (service.foregroundServiceType and ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE) != 0,
            "PhoneWakeService must declare foregroundServiceType=\"microphone\"",
        )
        assertNotEquals(VoiceCallService::class.java.name, service.name)
    }

    @Test
    fun phoneStandbyIsTruthfulRequestedAloneIsNotArmedAndDenialIsSafe() {
        grantWakePermissions()
        shadowOf(powerManager).setIsInteractive(true)

        val h = createHarness()
        h.controller.start()
        idle()

        val activity = Robolectric.buildActivity(Activity::class.java).create().start()
        assertTrue(h.visibility.visible.value)

        h.settings.update { it.copy(phoneWake = true, phoneWakeBackground = true, wakePhrases = "nova") }
        idle(200)

        // Start was requested, but standby MUST NOT report armed until PhoneWakeService foreground admission succeeds.
        val startedFgs = shadowOf(app).nextStartedService
        assertNotNull(startedFgs, "visible opt-in must request PhoneWakeService")
        assertEquals(PhoneWakeService::class.java.name, startedFgs.component?.className)
        assertFalse(h.controller.standbyArmed.value, "requesting FGS alone must not publish standby as armed")

        // Simulate platform foreground admission denial: safe, never published as armed, service stops itself.
        val deniedController = Robolectric.buildService(PhoneWakeService::class.java, startedFgs).create()
        deniedController.get().foregroundAdmitter = { _, _, _, _ -> throw SecurityException("denied") }
        val deniedService = deniedController.startCommand(0, 0).get()
        assertFalse(h.controller.standbyArmed.value, "denied FGS admission must leave standbyArmed false")
        assertTrue(shadowOf(deniedService).isStoppedBySelf, "denied PhoneWakeService must stop itself promptly")

        // Clear denial hook, re-request while visible, and admit via real PhoneWakeService.
        assertTrue(h.standby.requestStart())
        val retryIntent = shadowOf(app).nextStartedService
        assertNotNull(retryIntent)
        val admittedService = Robolectric.buildService(PhoneWakeService::class.java, retryIntent).create().startCommand(0, 0).get()

        assertTrue(h.controller.standbyArmed.value, "standbyArmed must become true after microphone FGS admission")
        val fgNotification = shadowOf(admittedService).lastForegroundNotification
        assertNotNull(fgNotification, "admitted PhoneWakeService must post its ongoing notification")
        assertEquals(ChatNotifications.WAKE_STANDBY_ID, shadowOf(admittedService).lastForegroundNotificationId)
        assertEquals("Wake phrase standby", fgNotification.extras.getString(Notification.EXTRA_TITLE))
        assertTrue((fgNotification.flags and Notification.FLAG_ONGOING_EVENT) != 0)
        val stopAction = fgNotification.actions?.firstOrNull { it.title?.toString() == "Stop" }
        assertNotNull(stopAction, "Wake phrase standby notification must expose a Stop action")

        activity.stop()
        idle()
    }

    @Test
    fun phoneHiddenModeIsStrictlyOnDeviceOnlyAndLanguageErrorStaysSilent() {
        grantWakePermissions()
        recognitionService("com.example.speech", "com.example.speech.Recognizer")

        // Without on-device recognition, hidden onDeviceOnly recognizer refuses without creating an off-device recognizer.
        val strictNoOnDevice = AndroidWakeRecognizer(app, onDeviceAvailable = { false }, onDeviceOnly = true) { false }
        assertEquals(AndroidWakeRecognizer.NO_ON_DEVICE_RECOGNIZER, strictNoOnDevice.unavailable())
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate).also { scopes += it }
        var end: WakeSessionEnd? = null
        scope.launch { end = strictNoOnDevice.session({}, {}) }
        idle()
        assertEquals(WakeSessionEnd.Unavailable(AndroidWakeRecognizer.NO_ON_DEVICE_RECOGNIZER), end)
        assertNull(ShadowSpeechRecognizer.getLatestSpeechRecognizer(), "onDeviceOnly must never open off-device SpeechRecognizer")

        // On-device availability is not language support: ERROR_LANGUAGE_NOT_SUPPORTED returns Unavailable without fallback.
        val strictOnDevice = AndroidWakeRecognizer(
            context = app,
            onDeviceAvailable = { true },
            onDeviceOnly = true,
            createOnDevice = { SpeechRecognizer.createSpeechRecognizer(it) },
        ) { false }
        var langEnd: WakeSessionEnd? = null
        scope.launch { langEnd = strictOnDevice.session({}, {}) }
        idle()
        val sr = ShadowSpeechRecognizer.getLatestSpeechRecognizer()
        assertNotNull(sr)
        shadowOf(sr).triggerOnError(12) // ERROR_LANGUAGE_NOT_SUPPORTED
        idle()
        assertEquals(WakeSessionEnd.Unavailable(AndroidWakeRecognizer.NO_LANGUAGE), langEnd)
    }

    @Test
    fun phoneHiddenOffToOnWithOnDeviceRecognitionDispatchesToRealBackgroundOwnerWithoutActivity() {
        grantWakePermissions()
        shadowOf(powerManager).setIsInteractive(true)
        recognitionService("com.example.speech", "com.example.speech.Recognizer")

        val h = createHarness(onDeviceAvailable = true, seedVerifiedSession = true)
        h.controller.start()
        idle()

        val activity = Robolectric.buildActivity(Activity::class.java).create().start()
        h.settings.update { it.copy(phoneWake = true, phoneWakeBackground = true, wakePhrases = "nova", wakeEndSilenceMs = 2_500) }
        idle(200)

        // Admit PhoneWakeService while visible.
        val startIntent = shadowOf(app).nextStartedService
        assertNotNull(startIntent)
        Robolectric.buildService(PhoneWakeService::class.java, startIntent).create().startCommand(0, 0)
        assertTrue(h.controller.standbyArmed.value)

        // Leave foreground with no Activity / ChatScreen / ViewModel bound.
        activity.stop()
        assertFalse(h.visibility.visible.value)
        assertFalse(WakeTarget.canWake)
        idle(WAKE_PLAYBACK_COOLDOWN_MS + 1_000L)

        // Genuine screen OFF -> ON opens the on-device recognizer in hidden mode.
        shadowOf(powerManager).setIsInteractive(false)
        app.sendBroadcast(Intent(Intent.ACTION_SCREEN_OFF))
        idle(200)
        shadowOf(powerManager).setIsInteractive(true)
        app.sendBroadcast(Intent(Intent.ACTION_SCREEN_ON))
        idle(300)

        val sr = ShadowSpeechRecognizer.getLatestSpeechRecognizer()
        assertNotNull(sr, "admitted hidden screen OFF->ON with on-device support must open recognizer")

        // Duplicate ACTION_SCREEN_ON while already on must not open a fresh recognizer.
        app.sendBroadcast(Intent(Intent.ACTION_SCREEN_ON))
        idle(100)
        assertSame(sr, ShadowSpeechRecognizer.getLatestSpeechRecognizer())

        // Valid on-device recognition dispatches to the real PhoneBackgroundVoiceOwner without opening any Activity.
        val shadowSr = shadowOf(sr)
        shadowSr.triggerOnReadyForSpeech(Bundle())
        shadowSr.triggerOnPartialResults(Bundle().apply {
            putStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION, arrayListOf("nova check status"))
        })
        idle(300)

        assertNotEquals(VoicePhase.Off, h.backgroundOwner.chat.value.phase, "real app-scoped owner must start Talk")
        assertTrue(h.backgroundOwner.chat.value.manual)
        assertEquals(1, h.recorder.calls, "real VoiceController must start recording on verified session")
        assertEquals(2_500L, h.recorder.lastActivity?.silenceMs)
        assertNull(shadowOf(app).nextStartedActivity, "background wake must never open visible UI")

        h.backgroundOwner.voice.stopChat()
        idle()
    }

    private fun Harness.userPrompts() =
        host.session.value?.state?.value?.messages.orEmpty().filterIsInstance<ChatMessage.User>()

    @Test
    fun phoneNotificationStopDisablesStandbyEndsAdmittedUnsentCaptureAndDoesNotRearm() {
        grantWakePermissions()
        shadowOf(powerManager).setIsInteractive(true)

        val h = createHarness(onDeviceAvailable = true, admitUserVoiceService = true, seedVerifiedSession = true)
        h.controller.start()
        idle()

        val activity = Robolectric.buildActivity(Activity::class.java).create().start()
        h.settings.update { it.copy(phoneWake = true, phoneWakeBackground = true, wakePhrases = "nova") }
        idle(200)

        val startIntent = shadowOf(app).nextStartedService
        assertNotNull(startIntent)
        val service = Robolectric.buildService(PhoneWakeService::class.java, startIntent).create().startCommand(0, 0).get()
        assertTrue(h.controller.standbyArmed.value)

        // A wake-started Talk capture the ordinary voice service admitted: a microphone hold, nothing sent yet.
        assertTrue(h.backgroundOwner.startWake(2_500))
        idle(100)
        assertNotEquals(VoicePhase.Off, h.backgroundOwner.chat.value.phase)
        assertTrue(h.recorder.recording)
        assertEquals(1, h.userVoiceKeepAlive.holds, "the voice service was asked to hold the microphone")

        // Tap Stop in the Wake phrase standby notification.
        val stopIntent = Intent(app, PhoneWakeService::class.java).setAction(PhoneWakeService.ACTION_STOP)
        service.onStartCommand(stopIntent, 0, 0)
        idle(100)

        assertFalse(h.controller.standbyArmed.value, "Stop must disarm standby immediately")
        assertEquals(false, h.settings.settings.value?.phoneWakeBackground, "Stop must turn off background wake persistently")
        assertEquals(true, h.settings.settings.value?.phoneWake, "Stop must not alter master phoneWake setting")
        assertTrue(shadowOf(service).isStoppedBySelf, "Stop must stop PhoneWakeService promptly")
        assertEquals(VoicePhase.Off, h.backgroundOwner.chat.value.phase, "admission is not acceptance: Stop ends the unsent capture")
        assertFalse(h.recorder.recording, "Stop must let the recording go")
        assertEquals(1, h.userVoiceKeepAlive.releases, "the voice service hold is released with it")
        assertTrue(h.userPrompts().isEmpty(), "an unsent capture is never submitted")
        assertNull(shadowOf(app).nextStartedActivity, "Stop/opt-out must never reopen UI")

        // Leaving and turning screen OFF -> ON does not spontaneously rearm standby.
        activity.stop()
        idle(WAKE_PLAYBACK_COOLDOWN_MS + 1_000L)
        shadowOf(powerManager).setIsInteractive(false)
        app.sendBroadcast(Intent(Intent.ACTION_SCREEN_OFF))
        idle(200)
        shadowOf(powerManager).setIsInteractive(true)
        app.sendBroadcast(Intent(Intent.ACTION_SCREEN_ON))
        idle(500)
        assertFalse(h.controller.standbyArmed.value)
        assertNull(ShadowSpeechRecognizer.getLatestSpeechRecognizer())
    }

    @Test
    fun phoneScreenOffEndsAdmittedUnsentCaptureWithoutSubmitting() {
        grantWakePermissions()
        shadowOf(powerManager).setIsInteractive(true)

        val h = createHarness(onDeviceAvailable = true, admitUserVoiceService = true, seedVerifiedSession = true)
        h.controller.start()
        idle()

        val activity = Robolectric.buildActivity(Activity::class.java).create().start()
        h.settings.update { it.copy(phoneWake = true, phoneWakeBackground = true, wakePhrases = "nova") }
        idle(200)
        val startIntent = assertNotNull(shadowOf(app).nextStartedService)
        Robolectric.buildService(PhoneWakeService::class.java, startIntent).create().startCommand(0, 0)
        assertTrue(h.controller.standbyArmed.value)

        assertTrue(h.backgroundOwner.startWake(2_500))
        idle(100)
        assertNotEquals(VoicePhase.Off, h.backgroundOwner.chat.value.phase)
        assertTrue(h.recorder.recording)

        // The voice service holds the microphone, but nothing was sent: screen-off still ends the capture.
        shadowOf(powerManager).setIsInteractive(false)
        app.sendBroadcast(Intent(Intent.ACTION_SCREEN_OFF))
        idle(100)

        assertEquals(VoicePhase.Off, h.backgroundOwner.chat.value.phase)
        assertFalse(h.recorder.recording)
        assertEquals(1, h.userVoiceKeepAlive.releases)
        assertTrue(h.userPrompts().isEmpty())

        activity.stop()
        idle()
    }

    @Test
    fun phoneDefaultOffForegroundPreservedAndBootOrPolicyDenialsHold() {
        shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO) // POST_NOTIFICATIONS omitted first
        shadowOf(powerManager).setIsInteractive(true)
        recognitionService("com.example.speech", "com.example.speech.Recognizer")

        // Boot / package replace never starts PhoneWakeService.
        RestartReceiver().onReceive(app, Intent(Intent.ACTION_BOOT_COMPLETED))
        RestartReceiver().onReceive(app, Intent(Intent.ACTION_MY_PACKAGE_REPLACED))
        idle()
        assertNull(shadowOf(app).nextStartedService, "Boot/package-replace must never start a wake FGS")

        // Hidden startup with persisted phoneWakeBackground=true must never start PhoneWakeService from background.
        val hidden = createHarness()
        hidden.settings.update { it.copy(phoneWake = true, phoneWakeBackground = true, wakePhrases = "nova") }
        hidden.controller.start()
        idle(200)
        assertFalse(hidden.visibility.visible.value)
        assertNull(shadowOf(app).nextStartedService, "background wake must never start FGS while hidden")

        // Even while visible, missing POST_NOTIFICATIONS or muted mic prevents FGS start.
        val visibleNoNotif = Robolectric.buildActivity(Activity::class.java).create().start()
        idle(200)
        assertNull(shadowOf(app).nextStartedService, "missing POST_NOTIFICATIONS must block FGS start")

        grantWakePermissions()
        audioManager.isMicrophoneMute = true
        hidden.settings.update { it.copy(wakePhrases = "nova hermes") }
        idle(200)
        assertNull(shadowOf(app).nextStartedService, "muted microphone must block FGS start")
        audioManager.isMicrophoneMute = false
        visibleNoNotif.stop()
        hidden.controller.stop()
        idle()

        // Default OFF preserves foreground wake without starting any FGS, and never invents a chat when none is open.
        val fg = createHarness()
        val owner = Any().also { wakeOwners += it }
        val voice = VoiceController(fg.audio, SuspendingRecorder(), NoOpPlayer(), fg.scope, fg.scope)
        WakeTarget.bind(owner, voice) { }
        WakeTarget.resumed(owner, true)
        fg.settings.update { it.copy(phoneWake = true, phoneWakeBackground = false, wakePhrases = "nova") }
        fg.controller.start()
        idle(WAKE_PLAYBACK_COOLDOWN_MS + 1_000L)
        val fgActivity = Robolectric.buildActivity(Activity::class.java).create().start()
        idle(1_500)
        assertNotNull(ShadowSpeechRecognizer.getLatestSpeechRecognizer(), "foreground wake must still work with background OFF")
        assertNull(shadowOf(app).nextStartedService, "default OFF background wake must not start any FGS")
        assertNull(fg.host.session.value)
        assertFalse(fg.backgroundOwner.startWake(2_000), "missing ChatHost session must refuse without inventing a chat")
        assertNull(fg.host.session.value)
        fgActivity.stop()
        idle()
    }

    private fun wakeReceiverFilter() = shadowOf(app).registeredReceivers
        .map { it.intentFilter }
        .single { it.hasAction(Intent.ACTION_SCREEN_ON) && it.hasAction(Intent.ACTION_USER_PRESENT) }

    /**
     * Below API 33, AndroidX `ContextCompat.registerReceiver(…, RECEIVER_NOT_EXPORTED)` guards the receiver with
     * `<package>.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION`. The androidx.core manifest declares it at signature level
     * and requests it, so Android grants it to the app at install. Robolectric grants only what a test grants, so
     * check the merged manifest declares and requests it, then grant just that one.
     */
    private fun grantInstallTimeReceiverPermission() {
        val name = "${app.packageName}.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION"
        val pkgInfo = app.packageManager.getPackageInfo(app.packageName, PackageManager.GET_PERMISSIONS)
        val declared = pkgInfo.permissions.orEmpty().singleOrNull { it.name == name }
        assertNotNull(declared, "merged manifest must declare $name")
        @Suppress("DEPRECATION") // getProtection() is API 28 and later; this runs on 27.
        val base = declared.protectionLevel and PermissionInfo.PROTECTION_MASK_BASE
        assertEquals(PermissionInfo.PROTECTION_SIGNATURE, base, "$name must be signature-level")
        assertTrue(name in pkgInfo.requestedPermissions.orEmpty(), "merged manifest must request $name")
        shadowOf(app).grantPermissions(name)
    }

    @Test
    @Config(sdk = [27])
    fun phoneBeforeApi28RegistersNoMuteBroadcastButKeepsRecheckEdges() {
        grantInstallTimeReceiverPermission()
        val h = createHarness()
        h.controller.start()
        idle()

        val filter = wakeReceiverFilter()
        assertFalse(filter.hasAction(AudioManager.ACTION_MICROPHONE_MUTE_CHANGED), "mute broadcast is API 28+")
        assertTrue(filter.hasAction(Intent.ACTION_SCREEN_OFF))
    }

    @Test
    fun phoneMuteBroadcastReleasesArmedStandby() {
        grantWakePermissions()
        shadowOf(powerManager).setIsInteractive(true)

        val h = createHarness()
        h.controller.start()
        idle()
        assertTrue(wakeReceiverFilter().hasAction(AudioManager.ACTION_MICROPHONE_MUTE_CHANGED))

        val activity = Robolectric.buildActivity(Activity::class.java).create().start()
        h.settings.update { it.copy(phoneWake = true, phoneWakeBackground = true, wakePhrases = "nova") }
        idle(200)
        val startIntent = assertNotNull(shadowOf(app).nextStartedService)
        Robolectric.buildService(PhoneWakeService::class.java, startIntent).create().startCommand(0, 0)
        assertTrue(h.controller.standbyArmed.value)

        audioManager.isMicrophoneMute = true
        idle(100)
        assertTrue(h.controller.standbyArmed.value, "muting alone is not observed without the broadcast")
        app.sendBroadcast(Intent(AudioManager.ACTION_MICROPHONE_MUTE_CHANGED))
        idle(100)
        assertFalse(h.controller.standbyArmed.value, "mute broadcast must release standby")

        activity.stop()
        idle()
    }
}
