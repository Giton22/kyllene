package dev.hermeskotlin.android

import android.Manifest
import android.app.Application
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.view.KeyEvent
import dev.hermeskotlin.android.notify.ChatNotifications
import dev.hermeskotlin.android.notify.VoiceCallKeeper
import dev.hermeskotlin.android.notify.VoiceCallService
import dev.hermeskotlin.core.auth.AuthApi
import dev.hermeskotlin.core.auth.PersistentCookiesStorage
import dev.hermeskotlin.core.chat.ChatSession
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
import dev.hermeskotlin.core.voice.VoiceRecorder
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
 * Phase 1 RED + Android boundary tests for #646: headphones' Talk button on Android while Kyllene's UI is hidden or
 * the screen is locked.
 *
 * Uses the real merged `AndroidManifest.xml`, [VoiceCallService], [VoiceCallKeeper], and Android [KeyEvent] delivery
 * (`voiceKeyEvent`) under Robolectric SDK 35 without inventing unbuilt Phase 2 symbols.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class HeadsetBackgroundTalkAndroidTest {

    private val gateway = GatewayUrl.parse("https://hermes.example.ts.net")
    private val json = headersOf(HttpHeaders.ContentType, "application/json")
    private val boundOwners = mutableListOf<Any>()

    private lateinit var app: Application
    private lateinit var keeper: VoiceCallKeeper

    @Before
    fun setUp() {
        if (GlobalContext.getOrNull() != null) stopKoin()
        app = RuntimeEnvironment.getApplication()
        Shadows.shadowOf(app).grantPermissions(
            Manifest.permission.RECORD_AUDIO,
            Manifest.permission.FOREGROUND_SERVICE_MICROPHONE,
        )
        keeper = VoiceCallKeeper(app)
        startKoin {
            modules(
                module {
                    single { ChatNotifications(app) }
                    single { keeper }
                },
            )
        }
    }

    @After
    fun tearDown() {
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

    private fun TestScope.eligibleSession(): ChatSession {
        val cookies = PersistentCookiesStorage(InMemoryKeyValueStore())
        val http = createHttpClient(MockEngine { error("no REST in this test") }, cookies)
        val connection = GatewayConnection(AuthApi(http, cookies), { _, _ -> error("not connecting") }, backgroundScope)
        return ChatSession(gateway, "session-eligible", "Eligible chat", connection, SessionsApi(http), backgroundScope)
    }

    private fun keyEvent(action: Int, downTime: Long, deviceId: Int, repeat: Int = 0): KeyEvent =
        KeyEvent(downTime, downTime, action, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, repeat, 0, deviceId, 0)

    /**
     * RED (#646) — static assertion at the actual Android entry boundary (`AndroidManifest.xml`):
     * Kyllene must declare a sanctioned Android `ACTION_MEDIA_BUTTON` entry component (receiver or service) for
     * hidden/locked-screen media-button delivery and must NOT declare accessibility or device-admin takeover hooks.
     *
     * Note: if Phase 2 uses a purely runtime-registered `MediaSession` without a manifest `ACTION_MEDIA_BUTTON`
     * filter, replace the final assertion with a delivery test against that Phase 2 `MediaSession` owner.
     */
    @Test
    fun androidEntryBoundaryDeclaresSanctionedMediaButtonEntryWithoutForbiddenTakeover() {
        val pm = app.packageManager
        val pkgInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getPackageInfo(app.packageName, PackageManager.PackageInfoFlags.of(PackageManager.GET_SERVICES.toLong()))
        } else {
            @Suppress("DEPRECATION")
            pm.getPackageInfo(app.packageName, PackageManager.GET_SERVICES)
        }
        val voiceService = pkgInfo.services?.firstOrNull { it.name == VoiceCallService::class.java.name }
        assertNotNull(voiceService, "VoiceCallService must be declared in AndroidManifest.xml")
        assertTrue(
            (voiceService.foregroundServiceType and ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE) != 0,
            "VoiceCallService must declare foregroundServiceType=microphone",
        )

        // Forbidden Android-wide takeover surfaces must never exist.
        val accessibilityServices = queryServices(pm, Intent("android.accessibilityservice.AccessibilityService").setPackage(app.packageName))
        val deviceAdmins = queryReceivers(pm, Intent("android.app.action.DEVICE_ADMIN_ENABLED").setPackage(app.packageName))
        assertTrue(accessibilityServices.isEmpty(), "Must not declare an AccessibilityService for media buttons")
        assertTrue(deviceAdmins.isEmpty(), "Must not declare a DeviceAdminReceiver for media buttons")

        val mediaButtonIntent = Intent(Intent.ACTION_MEDIA_BUTTON).setPackage(app.packageName)
        val mediaReceivers = queryReceivers(pm, mediaButtonIntent)
        val mediaServices = queryServices(pm, mediaButtonIntent)
        assertTrue(
            mediaReceivers.isNotEmpty() || mediaServices.isNotEmpty(),
            "AndroidManifest.xml lacks an Android-delivered ACTION_MEDIA_BUTTON entry point for hidden/locked-screen Talk (#646)",
        )
    }

    /**
     * RED (#646) — discriminating Android production-path test: while the activity is stopped, Kyllene's Android
     * headphone play/pause key path (`voiceKeyEvent` + [VoiceCallKeeper] + [VoiceCallService]) must start Talk
     * recording, finish and submit on the second press, and never launch an Activity or unlock screen.
     */
    @Test
    fun stoppedActivityHeadphoneMediaKeyStartsAndFinishesTalkWithoutLaunchingActivity() = runTest {
        val transcribes = mutableListOf<String>()
        val recorder = QuietRecorder()
        val voice = VoiceController(
            audioApi("Stop.", transcribes, StandardTestDispatcher(testScheduler)),
            recorder,
            SilentPlayer(),
            backgroundScope,
            backgroundScope,
            keepAlive = keeper,
        )
        val session = eligibleSession()
        val owner = Any().also { boundOwners += it }
        VoiceButton.bind(owner, voice, canStart = { true }) {
            voice.startChat(session, gateway, profile = null, mode = VoiceMode.Manual)
        }
        // Activity was resumed, then stopped/hidden.
        VoiceButton.resumed(owner, true)
        VoiceButton.resumed(owner, false)
        voice.onBackground()

        val firstDown = voiceKeyEvent(keyEvent(KeyEvent.ACTION_DOWN, downTime = 10_000L, deviceId = 11))
        val firstUp = voiceKeyEvent(keyEvent(KeyEvent.ACTION_UP, downTime = 10_000L, deviceId = 11))

        assertTrue(firstDown, "Hidden Android media-button press must start Talk when UI is stopped (#646)")
        assertTrue(firstUp)
        assertEquals(1, recorder.started.receive())
        assertEquals(VoicePhase.Listening, voice.chat.value.phase)
        assertTrue(keeper.holding)
        assertEquals(VoiceCallService::class.java.name, Shadows.shadowOf(app).nextStartedService?.component?.className)
        assertNull(Shadows.shadowOf(app).nextStartedActivity, "Hidden Talk must never launch an activity or unlock UI")

        val secondDown = voiceKeyEvent(keyEvent(KeyEvent.ACTION_DOWN, downTime = 11_000L, deviceId = 11))
        val secondUp = voiceKeyEvent(keyEvent(KeyEvent.ACTION_UP, downTime = 11_000L, deviceId = 11))

        assertTrue(secondDown, "Second hidden media-button press must finish and submit Talk (#646)")
        assertTrue(secondUp)
        voice.chat.first { it.phase == VoicePhase.Off }
        testScheduler.runCurrent()
        assertEquals(1, recorder.finishes)
        assertEquals(1, transcribes.size)
        assertNull(Shadows.shadowOf(app).nextStartedActivity)
    }

    /**
     * Control: foreground `voiceKeyEvent` deduplicates repeats/ups and [VoiceCallService] enters microphone foreground
     * mode, handles explicit End, and fails closed if the OS refuses/revokes the microphone foreground service away.
     */
    @Test
    fun foregroundKeyDeduplicationAndVoiceCallServiceFailClosedControl() = runTest {
        val transcribes = mutableListOf<String>()
        val recorder = QuietRecorder()
        val voice = VoiceController(
            audioApi("Stop.", transcribes, StandardTestDispatcher(testScheduler)),
            recorder,
            SilentPlayer(),
            backgroundScope,
            backgroundScope,
            keepAlive = keeper,
        )
        val session = eligibleSession()
        val owner = Any().also { boundOwners += it }
        VoiceButton.bind(owner, voice, canStart = { true }) {
            voice.startChat(session, gateway, profile = null, mode = VoiceMode.Manual)
        }
        VoiceButton.resumed(owner, true)

        assertTrue(voiceKeyEvent(keyEvent(KeyEvent.ACTION_DOWN, downTime = 20_000L, deviceId = 12, repeat = 0)))
        assertEquals(1, recorder.started.receive())
        assertTrue(voiceKeyEvent(keyEvent(KeyEvent.ACTION_DOWN, downTime = 20_000L, deviceId = 12, repeat = 1)))
        assertTrue(voiceKeyEvent(keyEvent(KeyEvent.ACTION_UP, downTime = 20_000L, deviceId = 12, repeat = 0)))
        assertEquals(0, recorder.finishes)
        assertEquals(VoiceCallService::class.java.name, Shadows.shadowOf(app).nextStartedService?.component?.className)

        // Start the real VoiceCallService into microphone foreground mode and verify no activity is launched.
        val serviceController = Robolectric.buildService(VoiceCallService::class.java).create().startCommand(0, 1)
        val serviceShadow = Shadows.shadowOf(serviceController.get())
        assertEquals(ChatNotifications.VOICE_ID, serviceShadow.lastForegroundNotificationId)
        assertFalse(serviceShadow.isStoppedBySelf)
        assertNull(Shadows.shadowOf(app).nextStartedActivity)

        // Simulating OS refusal/revocation of the background microphone FGS while away must fail closed.
        voice.onBackground()
        keeper.lost()
        voice.chat.first { it.phase == VoicePhase.Off }
        testScheduler.runCurrent()
        assertEquals(1, recorder.cancelled)
        assertFalse(keeper.holding)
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
