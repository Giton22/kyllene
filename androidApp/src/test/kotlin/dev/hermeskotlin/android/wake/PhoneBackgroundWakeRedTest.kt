package dev.hermeskotlin.android.wake

import android.Manifest
import android.app.Activity
import android.app.NotificationManager
import android.app.NotificationChannel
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
import dev.hermeskotlin.android.wear.wakeVoiceKeepAlive
import dev.hermeskotlin.core.auth.AuthApi
import dev.hermeskotlin.core.auth.NativeSession
import dev.hermeskotlin.core.auth.NativeTokens
import dev.hermeskotlin.core.auth.PersistentCookiesStorage
import dev.hermeskotlin.core.bots.BotChats
import dev.hermeskotlin.core.bots.BotsApi
import dev.hermeskotlin.core.chat.Attachment
import dev.hermeskotlin.core.chat.ChatHost
import dev.hermeskotlin.core.chat.ChatMessage
import dev.hermeskotlin.core.connection.GatewayConnection
import dev.hermeskotlin.core.gateway.GatewayRepository
import dev.hermeskotlin.core.gateway.GatewayUrl
import dev.hermeskotlin.core.gateway.SavedGateway
import dev.hermeskotlin.core.network.createHttpClient
import dev.hermeskotlin.core.profiles.ProfileStore
import dev.hermeskotlin.core.profiles.ProfilesApi
import dev.hermeskotlin.core.rpc.RpcTransport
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
import dev.hermeskotlin.core.voice.VoiceRecorder
import dev.hermeskotlin.core.wear.WatchOutbox
import dev.hermeskotlin.core.wear.WatchRelay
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
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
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

    /** The gateway's socket: it says it's ready, opens the remembered chat, and answers whatever else with nothing. */
    private class GatewaySocket : RpcTransport {
        private val inbound = Channel<String>(Channel.UNLIMITED).apply {
            trySend("""{"jsonrpc":"2.0","method":"event","params":{"type":"gateway.ready","payload":{}}}""")
        }
        override val incoming: Flow<String> = inbound.receiveAsFlow()
        override suspend fun send(text: String) {
            val message = Json.parseToJsonElement(text).jsonObject
            val id = message["id"] ?: return
            val result = if (message["method"]?.jsonPrimitive?.contentOrNull == "session.resume") {
                """{"session_id":"rt1","running":false}"""
            } else {
                "{}"
            }
            inbound.trySend("""{"jsonrpc":"2.0","id":$id,"result":$result}""")
        }
        override suspend fun close(code: Short, reason: String) = Unit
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
        val backgroundOwner: PhoneBackgroundVoiceOwner,
        val controller: PhoneWakeController,
        val gateway: GatewayUrl,
    )

    private fun createHarness(
        onDeviceAvailable: Boolean = false,
        locked: () -> Boolean = { false },
        seedVerifiedSession: Boolean = false,
        ownerCharging: () -> Boolean = { false },
    ): Harness {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate).also { scopes += it }
        val settings = SettingsStore(InMemoryKeyValueStore(), scope).also { stores += it }
        val visibility = AppVisibility(app)
        val cookies = PersistentCookiesStorage(InMemoryKeyValueStore())
        val tokens = NativeTokens(InMemoryKeyValueStore())
        val json = headersOf(HttpHeaders.ContentType, "application/json")
        val http = createHttpClient(
            MockEngine { request ->
                val path = request.url.encodedPath
                when {
                    path.endsWith("api/auth/ws-ticket") -> respond("""{"ticket":"T","ttl_seconds":30}""", HttpStatusCode.OK, json)
                    path.startsWith("/api/sessions") -> respond("""{"session_id":"chat-verified-1","messages":[]}""", HttpStatusCode.OK, json)
                    else -> respond("", HttpStatusCode.ServiceUnavailable)
                }
            },
            cookies,
        )
        val auth = AuthApi(http, cookies, tokens)
        val connection = GatewayConnection(auth, { _, _ -> GatewaySocket() }, scope)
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
        // As the app wires it: the standby service holds what the wake phrase starts out of view.
        val bridgeKeepAlive = wakeVoiceKeepAlive(standby)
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
            charging = ownerCharging,
        )
        val gateway = GatewayUrl.parse("https://hermes.example")
        if (seedVerifiedSession) {
            scope.launch {
                gateways.save(SavedGateway(gateway.value))
                tokens.set(gateway, NativeSession(accessToken = "tok-1", refreshToken = "ref-1"))
            }
            host.open(gateway, storedSessionId = "chat-verified-1", title = "Work")
            idle()
            // Attached at the gateway, as a chat the wake phrase starts in has to be. Its answers may come on another
            // thread: waited for a moment at a time.
            connection.start(gateway)
            val until = System.currentTimeMillis() + 5_000
            while (host.session.value?.state?.value?.attachment !is Attachment.Attached && System.currentTimeMillis() < until) {
                idle()
                Thread.sleep(10)
            }
        }
        val controller = PhoneWakeController(
            context = app,
            settings = settings,
            visibility = visibility,
            relay = relay,
            standby = standby,
            backgroundWake = { endMs -> backgroundOwner.startWake(endMs) },
            backgroundReady = { backgroundOwner.canStartWake() },
            sustainedWake = { endMs -> backgroundOwner.startWake(endMs, sustained = true) },
            sustainedReady = { backgroundOwner.canStartWake(sustained = true) },
            sustainedStarting = backgroundOwner::wakeStarting,
            onStopBackgroundCapture = backgroundOwner::onStandbyStopped,
            onScreenOffCapture = backgroundOwner::onScreenOff,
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
            standby, recorder, backgroundOwner, controller, gateway,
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
        // Heard mid-utterance, the phrase starts nothing yet: what's said after it in one breath isn't the request.
        shadowSr.triggerOnPartialResults(Bundle().apply {
            putStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION, arrayListOf("nova check status"))
        })
        idle(300)
        assertEquals(VoicePhase.Off, h.backgroundOwner.chat.value.phase, "nothing starts while the utterance goes on")
        assertEquals(0, h.recorder.calls)
        // The utterance over (the final hypothesis), the chat's voice starts and records what's said from then on.
        shadowSr.triggerOnResults(Bundle().apply {
            putStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION, arrayListOf("nova check status"))
        })
        idle(300)

        assertNotEquals(VoicePhase.Off, h.backgroundOwner.chat.value.phase, "real app-scoped owner must start the chat's voice")
        assertFalse(h.backgroundOwner.chat.value.live)
        assertEquals(1, h.recorder.calls, "real VoiceController must start recording on verified session")
        assertEquals(2_500L, h.recorder.lastActivity?.silenceMs)
        assertNull(shadowOf(app).nextStartedActivity, "background wake must never open visible UI")
        assertTrue(h.userPrompts().isEmpty(), "the words heard with the phrase are never sent")

        h.backgroundOwner.voice.stopChat()
        idle()
    }

    /** Out of view the stock voice service is never asked to start (Android doesn't allow it from the background). */
    private fun assertNoVoiceServiceStarted() {
        val started = generateSequence { shadowOf(app).nextStartedService }.toList()
        assertTrue(started.none { it.component?.className == VoiceCallService::class.java.name }, "voice service started: $started")
    }

    private fun Harness.userPrompts() =
        host.session.value?.state?.value?.messages.orEmpty().filterIsInstance<ChatMessage.User>()

    @Test
    fun phoneNotificationStopDisablesStandbyEndsAdmittedUnsentCaptureAndDoesNotRearm() {
        grantWakePermissions()
        shadowOf(powerManager).setIsInteractive(true)

        val h = createHarness(onDeviceAvailable = true, seedVerifiedSession = true)
        h.controller.start()
        idle()

        val activity = Robolectric.buildActivity(Activity::class.java).create().start()
        h.settings.update { it.copy(phoneWake = true, phoneWakeBackground = true, wakePhrases = "nova") }
        idle(200)

        val startIntent = shadowOf(app).nextStartedService
        assertNotNull(startIntent)
        val service = Robolectric.buildService(PhoneWakeService::class.java, startIntent).create().startCommand(0, 0).get()
        assertTrue(h.controller.standbyArmed.value)

        // A wake-started capture the standby service holds: nothing sent yet.
        assertTrue(h.backgroundOwner.startWake(2_500))
        idle(100)
        assertNotEquals(VoicePhase.Off, h.backgroundOwner.chat.value.phase)
        assertTrue(h.recorder.recording)
        assertNoVoiceServiceStarted()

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
    fun phoneStandbyWithItsNotificationChannelTurnedOffNeverListensOutOfView() {
        grantWakePermissions()
        shadowOf(powerManager).setIsInteractive(true)
        recognitionService("com.example.speech", "com.example.speech.Recognizer")

        val h = createHarness(onDeviceAvailable = true, seedVerifiedSession = true)
        h.controller.start()
        idle()
        val activity = Robolectric.buildActivity(Activity::class.java).create().start()
        h.settings.update { it.copy(phoneWake = true, phoneWakeBackground = true, wakePhrases = "nova") }
        idle(200)
        val startIntent = assertNotNull(shadowOf(app).nextStartedService)
        Robolectric.buildService(PhoneWakeService::class.java, startIntent).create().startCommand(0, 0)
        assertTrue(h.controller.standbyArmed.value)

        // The user turns the standby notification's channel off: there would be no notification and no Stop.
        val notifications = app.getSystemService(NotificationManager::class.java)
        val channel = notifications.getNotificationChannel(ChatNotifications.WAKE_STANDBY_CHANNEL)
        if (channel != null) channel.importance = NotificationManager.IMPORTANCE_NONE
        else notifications.createNotificationChannel(NotificationChannel(ChatNotifications.WAKE_STANDBY_CHANNEL, "Voice", NotificationManager.IMPORTANCE_NONE))
        assertEquals(NotificationManager.IMPORTANCE_NONE, notifications.getNotificationChannel(ChatNotifications.WAKE_STANDBY_CHANNEL).importance)

        activity.stop()
        idle(WAKE_PLAYBACK_COOLDOWN_MS + 1_000L)
        shadowOf(powerManager).setIsInteractive(false)
        app.sendBroadcast(Intent(Intent.ACTION_SCREEN_OFF))
        idle(200)
        shadowOf(powerManager).setIsInteractive(true)
        app.sendBroadcast(Intent(Intent.ACTION_SCREEN_ON))
        idle(500)
        assertFalse(h.controller.standbyArmed.value, "standby lets go when its notification can't be seen")
        assertNull(ShadowSpeechRecognizer.getLatestSpeechRecognizer(), "nothing listens out of view without it")
        assertEquals(VoicePhase.Off, h.backgroundOwner.chat.value.phase)
    }

    @Suppress("DEPRECATION")
    @Test
    fun phoneStandbyNotificationGoneOrItsChannelBlockedMidWindowEndsListeningBeforeAnythingStarts() {
        grantWakePermissions()
        shadowOf(powerManager).setIsInteractive(true)
        recognitionService("com.example.speech", "com.example.speech.Recognizer")
        val h = createHarness(onDeviceAvailable = true, seedVerifiedSession = true)
        h.controller.start()
        idle()
        val activity = Robolectric.buildActivity(Activity::class.java).create().start()
        h.settings.update { it.copy(phoneWake = true, phoneWakeBackground = true, wakePhrases = "nova") }
        idle(200)
        Robolectric.buildService(PhoneWakeService::class.java, assertNotNull(shadowOf(app).nextStartedService)).create().startCommand(0, 0)
        assertTrue(h.controller.standbyArmed.value)
        val notifications = app.getSystemService(NotificationManager::class.java)
        assertTrue(notifications.activeNotifications.any { it.id == ChatNotifications.WAKE_STANDBY_ID }, "standby's notification is posted")
        activity.stop()
        idle(WAKE_PLAYBACK_COOLDOWN_MS + 1_000L)
        shadowOf(powerManager).setIsInteractive(false)
        app.sendBroadcast(Intent(Intent.ACTION_SCREEN_OFF))
        idle(200)
        shadowOf(powerManager).setIsInteractive(true)
        app.sendBroadcast(Intent(Intent.ACTION_SCREEN_ON))
        idle(300)
        val sr = assertNotNull(ShadowSpeechRecognizer.getLatestSpeechRecognizer(), "the window is open")
        shadowOf(sr).triggerOnReadyForSpeech(Bundle())

        // The notification goes (swiped away; its dismissal not delivered yet): listening ends within a check.
        notifications.cancel(ChatNotifications.WAKE_STANDBY_ID)
        idle(300)
        shadowOf(sr).triggerOnResults(Bundle().apply {
            putStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION, arrayListOf("nova check status"))
        })
        idle(300)
        assertEquals(VoicePhase.Off, h.backgroundOwner.chat.value.phase, "nothing starts once standby can't be seen")
        assertEquals(0, h.recorder.calls)

        // Its channel blocked: the broadcast lets standby go at once, not at the next screen-on.
        val channel = notifications.getNotificationChannel(ChatNotifications.WAKE_STANDBY_CHANNEL)
        if (channel != null) channel.importance = NotificationManager.IMPORTANCE_NONE
        else notifications.createNotificationChannel(NotificationChannel(ChatNotifications.WAKE_STANDBY_CHANNEL, "Voice", NotificationManager.IMPORTANCE_NONE))
        app.sendBroadcast(Intent(NotificationManager.ACTION_NOTIFICATION_CHANNEL_BLOCK_STATE_CHANGED))
        idle()
        assertFalse(h.controller.standbyArmed.value, "a blocked channel lets standby go at once")
    }

    @Test
    fun phoneStandbyNotificationSwipedAwayLetsStandbyGoUntilTheAppShowsAgain() {
        grantWakePermissions()
        shadowOf(powerManager).setIsInteractive(true)
        recognitionService("com.example.speech", "com.example.speech.Recognizer")

        val h = createHarness(onDeviceAvailable = true, seedVerifiedSession = true)
        h.controller.start()
        idle()
        val activity = Robolectric.buildActivity(Activity::class.java).create().start()
        h.settings.update { it.copy(phoneWake = true, phoneWakeBackground = true, wakePhrases = "nova") }
        idle(200)
        val startIntent = assertNotNull(shadowOf(app).nextStartedService)
        val service = Robolectric.buildService(PhoneWakeService::class.java, startIntent).create().startCommand(0, 0).get()
        assertTrue(h.controller.standbyArmed.value)
        assertNotNull(shadowOf(service).lastForegroundNotification?.deleteIntent, "the standby notification says when it's swiped away")

        // Swiped away: nothing shows standby or its Stop, so standby lets go. The switch stays on.
        service.onStartCommand(Intent(app, PhoneWakeService::class.java).setAction(PhoneWakeService.ACTION_DISMISSED), 0, 0)
        idle(100)
        assertFalse(h.controller.standbyArmed.value)
        assertEquals(true, h.settings.settings.value?.phoneWakeBackground)
        activity.stop()
        idle(WAKE_PLAYBACK_COOLDOWN_MS + 1_000L)
        shadowOf(powerManager).setIsInteractive(false)
        app.sendBroadcast(Intent(Intent.ACTION_SCREEN_OFF))
        idle(200)
        shadowOf(powerManager).setIsInteractive(true)
        app.sendBroadcast(Intent(Intent.ACTION_SCREEN_ON))
        idle(500)
        assertNull(ShadowSpeechRecognizer.getLatestSpeechRecognizer(), "nothing listens out of view once it's gone")
        assertEquals(VoicePhase.Off, h.backgroundOwner.chat.value.phase)

        // In view again, standby is asked for again, and with it its notification.
        Robolectric.buildActivity(Activity::class.java).create().start()
        idle(200)
        assertNotNull(shadowOf(app).nextStartedService)
    }

    @Test
    fun phoneWakeStartThatFindsNoStoredLoginIsNoLongerOnItsWayAndStartsNothing() {
        grantWakePermissions()
        shadowOf(powerManager).setIsInteractive(true)

        val h = createHarness(onDeviceAvailable = true, seedVerifiedSession = true)
        h.controller.start()
        idle()

        val activity = Robolectric.buildActivity(Activity::class.java).create().start()
        h.settings.update { it.copy(phoneWake = true, phoneWakeBackground = true, wakePhrases = "nova") }
        idle(200)
        val startIntent = assertNotNull(shadowOf(app).nextStartedService)
        Robolectric.buildService(PhoneWakeService::class.java, startIntent).create().startCommand(0, 0)
        assertTrue(h.controller.standbyArmed.value)

        // Signed out meanwhile: the start passes its quick checks, then finds no stored login on its way.
        h.scope.launch { h.tokens.set(h.gateway, null) }
        idle()
        assertTrue(h.backgroundOwner.startWake(2_500))
        idle(100)
        assertFalse(h.backgroundOwner.wakeStarting(), "no longer on its way: listening may go on at once")
        assertEquals(VoicePhase.Off, h.backgroundOwner.chat.value.phase)
        assertEquals(0, h.recorder.calls)

        activity.stop()
        idle()
    }

    @Test
    fun phoneScreenOffEndsAdmittedUnsentCaptureWithoutSubmitting() {
        grantWakePermissions()
        shadowOf(powerManager).setIsInteractive(true)

        val h = createHarness(onDeviceAvailable = true, seedVerifiedSession = true)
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

        // Held, but nothing was sent: screen-off still ends the capture.
        shadowOf(powerManager).setIsInteractive(false)
        app.sendBroadcast(Intent(Intent.ACTION_SCREEN_OFF))
        idle(100)

        assertEquals(VoicePhase.Off, h.backgroundOwner.chat.value.phase)
        assertFalse(h.recorder.recording)
        assertNoVoiceServiceStarted()
        assertTrue(h.userPrompts().isEmpty())

        activity.stop()
        idle()
    }

    private fun PhoneWakeService.standbyText(): String? =
        shadowOf(this).lastForegroundNotification?.extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString()

    @Suppress("DEPRECATION")
    @Test
    fun phoneAlwaysListenHearsWithTheScreenOffAndLockedAndScreenOffKeepsWhatItStarted() {
        grantWakePermissions()
        shadowOf(powerManager).setIsInteractive(true)
        recognitionService("com.example.speech", "com.example.speech.Recognizer")
        var locked = false
        val h = createHarness(onDeviceAvailable = true, seedVerifiedSession = true, locked = { locked })
        h.controller.start()
        idle()

        val activity = Robolectric.buildActivity(Activity::class.java).create().start()
        h.settings.update { it.copy(phoneWake = true, phoneWakeBackground = true, wakePhrases = "nova", wakeEndSilenceMs = 2_500) }
        idle(200)
        val startIntent = assertNotNull(shadowOf(app).nextStartedService)
        val service = Robolectric.buildService(PhoneWakeService::class.java, startIntent).create().startCommand(0, 0).get()
        assertTrue(h.controller.standbyArmed.value)
        assertEquals("Listening briefly when the screen turns on", service.standbyText())

        // Off until chosen: out of view, the screen off and the phone locked, nothing listens.
        activity.stop()
        shadowOf(powerManager).setIsInteractive(false)
        locked = true
        app.sendBroadcast(Intent(Intent.ACTION_SCREEN_OFF))
        idle(5 * 60_000L)
        assertNull(ShadowSpeechRecognizer.getLatestSpeechRecognizer(), "without the option nothing listens with the screen off")

        // Turned on: the standby notification (with its Stop) says how it listens, and the on-device recognizer listens.
        h.settings.update { it.copy(phoneWakeAlways = true) }
        idle(WAKE_PLAYBACK_COOLDOWN_MS + 500)
        assertEquals("Listening for the wake phrase, the screen on or off", service.standbyText())
        assertNotNull(shadowOf(service).lastForegroundNotification.actions?.firstOrNull { it.title?.toString() == "Stop" })
        val sr = assertNotNull(ShadowSpeechRecognizer.getLatestSpeechRecognizer(), "Always listen: it listens, the screen off and locked")

        // Heard (the utterance over), the selected chat's voice records what's said next; the heard words aren't sent.
        val shadowSr = shadowOf(sr)
        shadowSr.triggerOnReadyForSpeech(Bundle())
        shadowSr.triggerOnResults(Bundle().apply {
            putStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION, arrayListOf("nova what's on today"))
        })
        idle(300)
        assertNotEquals(VoicePhase.Off, h.backgroundOwner.chat.value.phase, "locked, the chat's voice starts")
        assertEquals(1, h.recorder.calls)
        assertTrue(h.recorder.recording)
        assertEquals(2_500L, h.recorder.lastActivity?.silenceMs)
        assertNull(shadowOf(app).nextStartedActivity, "no screen is opened")
        assertTrue(h.userPrompts().isEmpty(), "the words heard with the phrase are never sent")

        // The screen going off doesn't end what Always listen started: it was made for the screen off.
        app.sendBroadcast(Intent(Intent.ACTION_SCREEN_OFF))
        idle(1_000)
        assertTrue(h.recorder.recording, "screen-off keeps a capture Always listen started")
        assertNotEquals(VoicePhase.Off, h.backgroundOwner.chat.value.phase)

        // Turning the option off ends the capture that hasn't gone out, even with the charging one on: unplugged, it
        // isn't in effect.
        h.settings.update { it.copy(phoneWakeCharging = true) }
        idle(500)
        assertTrue(h.recorder.recording)
        h.settings.update { it.copy(phoneWakeAlways = false) }
        idle(500)
        assertEquals(VoicePhase.Off, h.backgroundOwner.chat.value.phase, "option off: the unsent capture ends")
        assertFalse(h.recorder.recording)
        assertTrue(h.userPrompts().isEmpty())
        assertEquals("Listening briefly when the screen turns on", service.standbyText())
    }

    @Test
    fun phoneAlwaysListenWithNoOnDeviceRecognizerSaysSoInsteadOfListening() {
        grantWakePermissions()
        shadowOf(powerManager).setIsInteractive(true)
        recognitionService("com.example.speech", "com.example.speech.Recognizer")
        val h = createHarness(onDeviceAvailable = false, seedVerifiedSession = true)
        h.controller.start()
        idle()

        val activity = Robolectric.buildActivity(Activity::class.java).create().start()
        h.settings.update { it.copy(phoneWake = true, phoneWakeBackground = true, phoneWakeAlways = true, wakePhrases = "nova") }
        idle(200)
        val startIntent = assertNotNull(shadowOf(app).nextStartedService)
        val service = Robolectric.buildService(PhoneWakeService::class.java, startIntent).create().startCommand(0, 0).get()
        activity.stop()
        shadowOf(powerManager).setIsInteractive(false)
        app.sendBroadcast(Intent(Intent.ACTION_SCREEN_OFF))
        idle(WAKE_PLAYBACK_COOLDOWN_MS + 1_000L)

        assertNull(ShadowSpeechRecognizer.getLatestSpeechRecognizer(), "never the network recognizer out of view")
        assertEquals("Can’t listen: on-device speech recognition isn’t available", service.standbyText())
        // Ordinary standby can't listen either, and keeps saying so rather than "listening briefly".
        h.settings.update { it.copy(phoneWakeAlways = false) }
        idle(200)
        assertEquals("Can’t listen: on-device speech recognition isn’t available", service.standbyText())
        shadowOf(powerManager).setIsInteractive(true)
        app.sendBroadcast(Intent(Intent.ACTION_SCREEN_ON))
        idle(1_000)
        assertNull(ShadowSpeechRecognizer.getLatestSpeechRecognizer())
        assertEquals("Can’t listen: on-device speech recognition isn’t available", service.standbyText())
        // Background wake phrase off: nothing out of view to say.
        h.settings.update { it.copy(phoneWakeBackground = false) }
        idle(200)
    }

    @Test
    fun phoneListenWhileChargingFollowsThePowerBroadcastsAndUnpluggedStopsListening() {
        grantWakePermissions()
        shadowOf(powerManager).setIsInteractive(true)
        recognitionService("com.example.speech", "com.example.speech.Recognizer")
        val h = createHarness(onDeviceAvailable = true, seedVerifiedSession = true, locked = { true })
        h.controller.start()
        idle()

        val activity = Robolectric.buildActivity(Activity::class.java).create().start()
        h.settings.update { it.copy(phoneWake = true, phoneWakeBackground = true, phoneWakeCharging = true, wakePhrases = "nova") }
        idle(200)
        val startIntent = assertNotNull(shadowOf(app).nextStartedService)
        val service = Robolectric.buildService(PhoneWakeService::class.java, startIntent).create().startCommand(0, 0).get()
        assertTrue(h.controller.standbyArmed.value)
        activity.stop()
        shadowOf(powerManager).setIsInteractive(false)
        app.sendBroadcast(Intent(Intent.ACTION_SCREEN_OFF))
        idle(5 * 60_000L)
        assertNull(ShadowSpeechRecognizer.getLatestSpeechRecognizer(), "not charging: nothing listens with the screen off")
        assertEquals("Listening briefly when the screen turns on", service.standbyText())

        app.sendBroadcast(Intent(Intent.ACTION_POWER_CONNECTED))
        idle(WAKE_PLAYBACK_COOLDOWN_MS + 500)
        val sr = assertNotNull(ShadowSpeechRecognizer.getLatestSpeechRecognizer(), "on the charger it listens, the screen off and locked")
        assertEquals("Listening for the wake phrase, the screen on or off", service.standbyText())

        app.sendBroadcast(Intent(Intent.ACTION_POWER_DISCONNECTED))
        idle(5 * 60_000L)
        assertSame(sr, ShadowSpeechRecognizer.getLatestSpeechRecognizer(), "unplugged: no window opens with the screen off")
        assertEquals("Listening briefly when the screen turns on", service.standbyText())

        // Always listen with Battery Saver on and unplugged: the standard standby's windows, and the notification says so.
        shadowOf(powerManager).setIsPowerSaveMode(true)
        app.sendBroadcast(Intent(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED))
        h.settings.update { it.copy(phoneWakeAlways = true) }
        idle(300)
        assertEquals("Battery Saver: listening up to 30 s at a time, with a minute between", service.standbyText())
        app.sendBroadcast(Intent(Intent.ACTION_POWER_CONNECTED))
        idle(300)
        assertEquals("Listening for the wake phrase, the screen on or off", service.standbyText(), "plugged in: continuous")
        shadowOf(powerManager).setIsPowerSaveMode(false)
        app.sendBroadcast(Intent(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED))
        app.sendBroadcast(Intent(Intent.ACTION_POWER_DISCONNECTED))
        idle(300)
        assertEquals("Listening for the wake phrase, the screen on or off", service.standbyText(), "Battery Saver off: continuous")
    }

    @Suppress("DEPRECATION")
    @Test
    fun phoneCaptureHeardUnderTheChargingOptionEndsUnpluggedEvenWithAlwaysListenTurnedOnMeanwhile() {
        grantWakePermissions()
        shadowOf(powerManager).setIsInteractive(true)
        recognitionService("com.example.speech", "com.example.speech.Recognizer")
        var plugged = false
        val h = createHarness(onDeviceAvailable = true, seedVerifiedSession = true, locked = { true }, ownerCharging = { plugged })
        h.controller.start()
        idle()
        val activity = Robolectric.buildActivity(Activity::class.java).create().start()
        h.settings.update { it.copy(phoneWake = true, phoneWakeBackground = true, phoneWakeCharging = true, wakePhrases = "nova") }
        idle(200)
        Robolectric.buildService(PhoneWakeService::class.java, assertNotNull(shadowOf(app).nextStartedService)).create().startCommand(0, 0)
        activity.stop()
        shadowOf(powerManager).setIsInteractive(false)
        app.sendBroadcast(Intent(Intent.ACTION_SCREEN_OFF))
        plugged = true
        app.sendBroadcast(Intent(Intent.ACTION_POWER_CONNECTED))
        idle(WAKE_PLAYBACK_COOLDOWN_MS + 500)
        val sr = assertNotNull(ShadowSpeechRecognizer.getLatestSpeechRecognizer())
        shadowOf(sr).triggerOnReadyForSpeech(Bundle())
        shadowOf(sr).triggerOnResults(Bundle().apply {
            putStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION, arrayListOf("nova remind me"))
        })
        idle(300)
        assertTrue(h.recorder.recording, "heard on the charger: the request records")
        // Always listen turned on meanwhile doesn't adopt it: it was heard under the charging option.
        h.settings.update { it.copy(phoneWakeAlways = true) }
        idle(300)
        assertTrue(h.recorder.recording)
        plugged = false
        app.sendBroadcast(Intent(Intent.ACTION_POWER_DISCONNECTED))
        idle(500)
        assertEquals(VoicePhase.Off, h.backgroundOwner.chat.value.phase, "unplugged: the option it was heard under is gone")
        assertFalse(h.recorder.recording)
        assertTrue(h.userPrompts().isEmpty())
    }

    @Test
    fun phoneOrdinaryStandbyWithNoOnDeviceRecognizerSaysSoFromTheStart() {
        grantWakePermissions()
        shadowOf(powerManager).setIsInteractive(true)
        val h = createHarness(onDeviceAvailable = false, seedVerifiedSession = true)
        h.controller.start()
        idle()
        Robolectric.buildActivity(Activity::class.java).create().start()
        h.settings.update { it.copy(phoneWake = true, phoneWakeBackground = true, wakePhrases = "nova") }
        idle(200)
        val service = Robolectric.buildService(PhoneWakeService::class.java, assertNotNull(shadowOf(app).nextStartedService))
            .create().startCommand(0, 0).get()
        idle(100)
        assertEquals("Can’t listen: on-device speech recognition isn’t available", service.standbyText(), "before any screen-on")
    }

    @Test
    fun phoneStandbyNotificationKeepsItsWordsCurrentThroughAHeldCall() {
        grantWakePermissions()
        shadowOf(powerManager).setIsInteractive(true)
        val h = createHarness(onDeviceAvailable = true, seedVerifiedSession = true)
        h.controller.start()
        idle()
        Robolectric.buildActivity(Activity::class.java).create().start()
        h.settings.update { it.copy(phoneWake = true, phoneWakeBackground = true, phoneWakeCharging = true, wakePhrases = "nova") }
        idle(200)
        val service = Robolectric.buildService(PhoneWakeService::class.java, assertNotNull(shadowOf(app).nextStartedService))
            .create().startCommand(0, 0).get()
        assertEquals("Listening briefly when the screen turns on", service.standbyText())
        // A wake call holds the standby service; plugged in and out during it, standby's notification follows.
        assertTrue(h.standby.retainCall("call-1", {}, {}))
        app.sendBroadcast(Intent(Intent.ACTION_POWER_CONNECTED))
        idle(200)
        assertEquals("Listening for the wake phrase, the screen on or off", service.standbyText())
        app.sendBroadcast(Intent(Intent.ACTION_POWER_DISCONNECTED))
        idle(200)
        assertEquals("Listening briefly when the screen turns on", service.standbyText())
        h.standby.releaseCall("call-1")
        idle()
        assertEquals("Listening briefly when the screen turns on", service.standbyText(), "after the call, the words are standby's, as they are now")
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
