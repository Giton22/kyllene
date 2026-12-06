package dev.hermeskotlin.wear

import android.Manifest
import android.app.Application
import android.app.Notification
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.content.pm.ServiceInfo
import android.media.AudioManager
import android.os.Bundle
import android.os.Looper
import android.os.PowerManager
import android.speech.RecognitionService
import android.speech.SpeechRecognizer
import dev.hermeskotlin.wearlink.AndroidWakeRecognizer
import dev.hermeskotlin.wearlink.WAKE_PLAYBACK_COOLDOWN_MS
import dev.hermeskotlin.wearlink.WAKE_SCREEN_WINDOW_MS
import dev.hermeskotlin.wearlink.WatchScope
import dev.hermeskotlin.wearlink.WatchWakeSettings
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSpeechRecognizer
import java.time.Duration
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * Wear OS Watch background wake phrase tests at the real manifest, [WatchStore], [WatchWakeService],
 * [WatchWake], [AndroidWakeRecognizer], and [WatchBackgroundCommandOwner] entry boundaries on Robolectric.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = WatchBackgroundWakeRedTest.TestWatchApplication::class)
class WatchBackgroundWakeRedTest {

    class TestWatchApplication : Application(), WatchWakeStandbyOwner {
        override val wakeStandby: WatchWakeStandbyKeeper by lazy { WatchWakeStandbyKeeper(this) }
    }

    private val app: TestWatchApplication = RuntimeEnvironment.getApplication() as TestWatchApplication
    private val powerManager: PowerManager = app.getSystemService(PowerManager::class.java)
    private val audioManager: AudioManager = app.getSystemService(AudioManager::class.java)

    private val activeWakes = mutableListOf<WatchWake>()

    @After
    fun tearDown() {
        audioManager.isMicrophoneMute = false
        activeWakes.forEach { it.stop() }
        activeWakes.clear()
        idle()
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

    private fun screenOffThenOn() {
        shadowOf(powerManager).setIsInteractive(false)
        app.sendBroadcast(Intent(Intent.ACTION_SCREEN_OFF))
        idle(200)
        shadowOf(powerManager).setIsInteractive(true)
        app.sendBroadcast(Intent(Intent.ACTION_SCREEN_ON))
        idle(300)
    }

    @Suppress("DEPRECATION")
    @Test
    fun watchManifestDeclaresMicrophoneFgsPermissionsAndDedicatedNonExportedServiceWithoutBootStart() {
        val pkgInfo = app.packageManager.getPackageInfo(
            app.packageName,
            PackageManager.GET_SERVICES or PackageManager.GET_PERMISSIONS,
        )
        val permissions = pkgInfo.requestedPermissions.orEmpty().toSet()
        assertTrue(
            Manifest.permission.FOREGROUND_SERVICE in permissions,
            "wearApp manifest must declare FOREGROUND_SERVICE permission",
        )
        assertTrue(
            Manifest.permission.FOREGROUND_SERVICE_MICROPHONE in permissions,
            "wearApp manifest must declare FOREGROUND_SERVICE_MICROPHONE permission",
        )

        val service = pkgInfo.services.orEmpty().firstOrNull { it.name == WatchWakeService::class.java.name }
        assertNotNull(service, "wearApp manifest must declare WatchWakeService")
        assertFalse(service.exported, "WatchWakeService must be non-exported")
        assertTrue(
            (service.foregroundServiceType and ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE) != 0,
            "WatchWakeService must declare foregroundServiceType=\"microphone\"",
        )

        val bootReceivers = app.packageManager.queryBroadcastReceivers(
            Intent(Intent.ACTION_BOOT_COMPLETED).setPackage(app.packageName),
            0,
        )
        assertTrue(bootReceivers.isEmpty(), "wearApp must not auto-start background wake on BOOT_COMPLETED")
    }

    @Test
    fun watchStoreBackgroundWakeDefaultsOffPersistsLocallyAndNeverEnablesMasterWake() {
        val store = WatchStore(app)
        assertEquals(WatchWakeSettings(), store.wake.value)
        assertFalse(store.backgroundWake.value, "Watch backgroundWake must default to false")

        // Enabling Watch-local backgroundWake persists across reload and never turns on master watchWake.
        store.setBackgroundWake(true)
        val reloaded = WatchStore(app)
        assertTrue(reloaded.backgroundWake.value)
        assertFalse(reloaded.wake.value.enabled, "toggling Watch backgroundWake must never enable master watch wake")
    }

    @Test
    fun watchObsoleteStandbyStartDrainsOnceWithoutArmingOrStoppingTheReplacement() {
        grantWakePermissions()
        val keeper = app.wakeStandby
        assertTrue(keeper.requestStart())
        assertTrue(keeper.requestStart())
        val first = assertNotNull(shadowOf(app).nextStartedService)
        assertNull(shadowOf(app).nextStartedService, "pending start must be requested only once")
        keeper.release()
        assertTrue(keeper.requestStart())
        val next = assertNotNull(shadowOf(app).nextStartedService)
        var promotions = 0
        val old = Robolectric.buildService(WatchWakeService::class.java, first).create()
        old.get().foregroundAdmitter = { _, _, _, _ -> promotions++ }
        old.startCommand(0, 1)
        assertEquals(1, promotions, "obsolete but legitimate FGS request must drain")
        assertFalse(keeper.armed.value)
        assertFalse(shadowOf(old.get()).isStoppedBySelf, "replacement delivery is still pending")
        val current = Robolectric.buildService(WatchWakeService::class.java, next).create()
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
    fun watchPublicStandbyStopKeepsTheExactRetainedCallAndReplacesItsNotification() {
        grantWakePermissions()
        val standby = app.wakeStandby
        assertTrue(standby.requestStart())
        val intent = assertNotNull(shadowOf(app).nextStartedService)
        val service = Robolectric.buildService(WatchWakeService::class.java, intent).create().startCommand(0, 1).get()
        var ended = 0
        assertTrue(standby.retainCall("owned-call") { ended++ })
        service.onStartCommand(Intent(app, WatchWakeService::class.java).setAction(WatchWakeService.ACTION_STOP), 0, 2)
        assertFalse(standby.armed.value)
        assertFalse(shadowOf(service).isStoppedBySelf)
        assertEquals(0, ended)
        standby.endRetainedCall("wrong-id")
        assertEquals(0, ended)
        val end = assertNotNull(shadowOf(service).lastForegroundNotification.actions.single().actionIntent)
        val endIntent = shadowOf(end).savedIntent
        service.onStartCommand(endIntent, 0, 3)
        assertEquals(1, ended)
        standby.releaseCall("owned-call")
    }

    @Test
    fun watchStandbyAdmissionIsTruthfulHandlesDenialSafelyAndStopsPromptlyFromNotification() {
        shadowOf(powerManager).setIsInteractive(true)
        val store = WatchStore(app)
        val standby = app.wakeStandby

        var stopCaptures = 0
        val wake = WatchWake(
            context = app,
            store = store,
            standby = standby,
            speaking = MutableStateFlow(false),
            callActiveFlow = MutableStateFlow(false),
            claimWake = { true },
            backgroundCommand = { _, _ -> false },
            onStopBackgroundCapture = { stopCaptures++ },
        ).also { activeWakes += it }

        // Even with settings enabled, starting while hidden must never request WatchWakeService.
        grantWakePermissions()
        store.setWake(WatchWakeSettings(enabled = true, phrases = "nova"))
        store.setBackgroundWake(true)
        wake.start()
        idle(200)
        assertNull(shadowOf(app).nextStartedService, "WatchWake must never start microphone FGS while hidden")

        // Showing the Watch app requests WatchWakeService, but standbyArmed stays false until native admission.
        wake.appShown()
        idle(200)
        val startIntent = shadowOf(app).nextStartedService
        assertNotNull(startIntent, "visible opt-in must request WatchWakeService")
        assertEquals(WatchWakeService::class.java.name, startIntent.component?.className)
        assertFalse(wake.standbyArmed.value, "requesting FGS alone must not publish standbyArmed")

        // Denial during startForeground is safe and never marks standby armed.
        val deniedController = Robolectric.buildService(WatchWakeService::class.java, startIntent).create()
        deniedController.get().foregroundAdmitter = { _, _, _, _ -> throw SecurityException("denied") }
        val deniedService = deniedController.startCommand(0, 0).get()
        assertFalse(wake.standbyArmed.value)
        assertTrue(shadowOf(deniedService).isStoppedBySelf)

        // Genuine admission sets standbyArmed=true and posts ongoing "Wake phrase standby" with Stop action.
        assertTrue(standby.requestStart())
        val retryIntent = shadowOf(app).nextStartedService
        assertNotNull(retryIntent)
        val admittedService = Robolectric.buildService(WatchWakeService::class.java, retryIntent).create().startCommand(0, 0).get()
        assertTrue(wake.standbyArmed.value)

        val notification = shadowOf(admittedService).lastForegroundNotification
        assertNotNull(notification)
        assertEquals(WatchWakeService.NOTIFICATION_ID, shadowOf(admittedService).lastForegroundNotificationId)
        assertEquals("Wake phrase standby", notification.extras.getString(Notification.EXTRA_TITLE))
        assertTrue((notification.flags and Notification.FLAG_ONGOING_EVENT) != 0)
        assertNotNull(notification.actions?.firstOrNull { it.title?.toString() == "Stop" })

        // Stop action disables Watch backgroundWake persistently, disarms standby, cancels unsent capture, stops service.
        val stopIntent = Intent(app, WatchWakeService::class.java).setAction(WatchWakeService.ACTION_STOP)
        admittedService.onStartCommand(stopIntent, 0, 0)
        idle(100)

        assertFalse(wake.standbyArmed.value)
        assertFalse(store.backgroundWake.value, "Stop must persistently disable Watch backgroundWake")
        assertFalse(WatchStore(app).backgroundWake.value)
        assertTrue(store.wake.value.enabled, "Stop must not alter phone-owned WatchWakeSettings.enabled")
        assertEquals(1, stopCaptures)
        assertTrue(shadowOf(admittedService).isStoppedBySelf)
        assertNull(shadowOf(app).nextStartedActivity, "Stop must never reopen MainActivity")
    }

    @Test
    fun watchHiddenOffToOnEnforcesOnDeviceOnlyAndDispatchesToRealBackgroundOwner() {
        grantWakePermissions()
        shadowOf(powerManager).setIsInteractive(true)
        recognitionService("com.example.speech", "com.example.speech.Recognizer")

        // Strictly on-device-only negative check: without on-device recognition, never falls back to off-device service.
        assertEquals(
            AndroidWakeRecognizer.NO_ON_DEVICE_RECOGNIZER,
            AndroidWakeRecognizer(app, onDeviceAvailable = { false }, onDeviceOnly = true) { false }.unavailable(),
        )

        val scope = WatchScope(gateway = "https://hermes.example", profile = "default")
        val store = WatchStore(app)
        store.phoneScope = scope
        store.setChat("chat-1", "Work", scope = scope)
        store.setLive(false)
        store.setWake(WatchWakeSettings(enabled = true, phrases = "nova", endSilenceMs = 2_500))
        store.setBackgroundWake(true)

        val standby = app.wakeStandby

        var syncResult = true
        val profileResetGen = 0L
        var liveVoice = false
        var liveCallsStarted = 0
        var submittedWorkActive = false
        var onProfileSync: () -> Unit = {}
        var stallProfile = false
        var profileWaitEntered = false
        var recordedSilenceMs: Long? = null
        val submittedAudio = mutableListOf<ByteArray>()
        var recordScript: suspend (Long) -> ByteArray? = { ms ->
            recordedSilenceMs = ms
            byteArrayOf(1, 2, 3, 4)
        }
        lateinit var wake: WatchWake
        val owner = WatchBackgroundCommandOwner(
            store = store,
            synchronizeProfile = {
                onProfileSync()
                if (stallProfile) {
                    profileWaitEntered = true
                    awaitCancellation()
                }
                syncResult
            },
            profileReset = { profileResetGen },
            liveVoice = { liveVoice },
            callActive = { false },
            startLiveCall = { liveCallsStarted++; true },
            busy = { submittedWorkActive },
            recordAudio = { ms -> recordScript(ms) },
            submitAsk = { audio, current, commit -> if (current()) { commit(); submittedAudio += audio } },
            canRecord = { true },
            deviceLocked = { false },
            standbyArmed = { standby.armed.value },
        )

        var claimResult = true
        var listeningAtClaim: Boolean? = null
        wake = WatchWake(
            context = app,
            store = store,
            standby = standby,
            speaking = MutableStateFlow(false),
            callActiveFlow = MutableStateFlow(false),
            claimWake = {
                listeningAtClaim = wake.listening.value
                claimResult
            },
            backgroundCommand = { commandScope, endMs -> owner.dispatch(commandScope, endMs) },
            onStopBackgroundCapture = { owner.cancelUnsentCapture() },
            backgroundBusy = owner.pending,
            awaitBackgroundRelease = owner::awaitUnsentRelease,
            backgroundRecognizer = AndroidWakeRecognizer(
                context = app,
                onDeviceAvailable = { true },
                onDeviceOnly = true,
                createOnDevice = { SpeechRecognizer.createSpeechRecognizer(it) },
                korean = { false },
            ),
        ).also { activeWakes += it }

        wake.start()
        wake.appShown()
        idle(200)
        val startIntent = shadowOf(app).nextStartedService
        assertNotNull(startIntent)
        val admittedService = Robolectric.buildService(WatchWakeService::class.java, startIntent).create().startCommand(0, 0).get()
        assertTrue(wake.standbyArmed.value)

        // Leave app (no MainActivity / inApp = null), pass cooldown, then screen OFF -> ON.
        wake.appHidden()
        wake.inApp = null
        idle(WAKE_PLAYBACK_COOLDOWN_MS + 1_000L)
        screenOffThenOn()

        val sr = ShadowSpeechRecognizer.getLatestSpeechRecognizer()
        assertNotNull(sr, "admitted hidden screen OFF->ON with on-device support must open recognizer")
        shadowOf(sr).triggerOnReadyForSpeech(Bundle())
        shadowOf(sr).triggerOnPartialResults(Bundle().apply {
            putStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION, arrayListOf("nova"))
        })
        idle(300)

        assertEquals(false, listeningAtClaim, "wake recognizer must release microphone before claiming and handing off")
        assertEquals(2_500L, recordedSilenceMs)
        assertEquals(1, submittedAudio.size, "real WatchBackgroundCommandOwner must submit recorded ask for verified target")
        assertNull(shadowOf(app).nextStartedActivity, "background wake must never launch MainActivity")

        // With liveVoice + store.live enabled, dispatches to startLiveCall without launching MainActivity.
        liveVoice = true
        store.setLive(true)
        idle(WAKE_PLAYBACK_COOLDOWN_MS + 1_000L)
        screenOffThenOn()
        val srLive = ShadowSpeechRecognizer.getLatestSpeechRecognizer()
        assertNotNull(srLive)
        shadowOf(srLive).triggerOnReadyForSpeech(Bundle())
        shadowOf(srLive).triggerOnPartialResults(Bundle().apply {
            putStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION, arrayListOf("nova"))
        })
        idle(300)
        assertEquals(1, liveCallsStarted, "Watch Live selection must start Live call on verified target")
        assertNull(shadowOf(app).nextStartedActivity)
        liveVoice = false
        store.setLive(false)

        // Counterpart phone claims first: watch dispatches nothing.
        claimResult = false
        idle(WAKE_PLAYBACK_COOLDOWN_MS + 1_000L)
        screenOffThenOn()
        val sr2 = ShadowSpeechRecognizer.getLatestSpeechRecognizer()
        assertNotNull(sr2)
        shadowOf(sr2).triggerOnReadyForSpeech(Bundle())
        shadowOf(sr2).triggerOnPartialResults(Bundle().apply {
            putStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION, arrayListOf("nova"))
        })
        idle(300)
        assertEquals(1, submittedAudio.size, "denied paired WakeClaim must prevent watch background dispatch")

        // Failed profile sync or unselected target (null id & botProfile) must refuse without inventing a session.
        claimResult = true
        syncResult = false
        idle(WAKE_PLAYBACK_COOLDOWN_MS + 1_000L)
        screenOffThenOn()
        val srUnsynced = ShadowSpeechRecognizer.getLatestSpeechRecognizer()
        assertNotNull(srUnsynced)
        shadowOf(srUnsynced).triggerOnReadyForSpeech(Bundle())
        shadowOf(srUnsynced).triggerOnPartialResults(Bundle().apply {
            putStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION, arrayListOf("nova"))
        })
        idle(300)
        assertEquals(1, submittedAudio.size, "failed profile sync must refuse background dispatch")

        syncResult = true
        store.setChat(null, null, scope = scope)
        idle(WAKE_PLAYBACK_COOLDOWN_MS + 1_000L)
        screenOffThenOn()
        val sr3 = ShadowSpeechRecognizer.getLatestSpeechRecognizer()
        assertNotNull(sr3)
        shadowOf(sr3).triggerOnReadyForSpeech(Bundle())
        shadowOf(sr3).triggerOnPartialResults(Bundle().apply {
            putStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION, arrayListOf("nova"))
        })
        idle(300)
        assertEquals(1, submittedAudio.size, "unselected chat target must not invent a new session in background")
        assertEquals(1, liveCallsStarted)

        fun matchHiddenWake() {
            idle(WAKE_PLAYBACK_COOLDOWN_MS + 1_000L)
            screenOffThenOn()
            val recognizer = assertNotNull(ShadowSpeechRecognizer.getLatestSpeechRecognizer())
            shadowOf(recognizer).triggerOnPartialResults(Bundle().apply {
                putStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION, arrayListOf("nova"))
            })
            idle(200)
        }

        // A same-gateway explicitly selected bot can differ from the phone's browsing profile.
        store.setChat(null, "Coder", "coder", scope.copy(profile = "coder"))
        matchHiddenWake()
        assertEquals(2, submittedAudio.size)
        store.setChat(null, "Coder", "coder", WatchScope("https://other.example", "coder"))
        matchHiddenWake()
        assertEquals(2, submittedAudio.size)
        store.setChat("chat-foreign-profile", "Work", scope = scope.copy(profile = "coder"))
        matchHiddenWake()
        assertEquals(2, submittedAudio.size)

        // A turn becoming busy during status sync must not be replaced by wake capture.
        store.setChat("chat-1", "Work", scope = scope)
        onProfileSync = { submittedWorkActive = true }
        matchHiddenWake()
        assertEquals(2, submittedAudio.size)
        onProfileSync = {}
        submittedWorkActive = false

        // Showing the app while status is suspended cancels the hidden handoff, not merely the recognizer.
        stallProfile = true
        matchHiddenWake()
        assertTrue(profileWaitEntered)
        wake.appShown()
        idle()
        assertFalse(owner.capturing.value)
        stallProfile = false
        wake.appHidden()

        // Assist/foreground acquisition shares the same lease. A cancelled recorder may still be closing natively.
        val nativeRelease = CompletableDeferred<Unit>()
        recordScript = {
            try {
                awaitCancellation()
            } finally {
                withContext(NonCancellable) { nativeRelease.await() }
            }
        }
        matchHiddenWake()
        assertTrue(owner.capturing.value)
        var foregroundLease: AutoCloseable? = null
        val assist = Any()
        wake.assistShown(assist)
        val foregroundJob = CoroutineScope(Dispatchers.Main.immediate).launch {
            foregroundLease = wake.acquireForegroundMic()
        }
        idle()
        assertNull(foregroundLease, "foreground mic is not admitted while the cancelled recorder still owns it")
        assertTrue(owner.capturing.value)
        nativeRelease.complete(Unit)
        idle()
        assertNotNull(foregroundLease, "release of the original native recorder admits foreground microphone")
        assertFalse(owner.capturing.value)
        assertTrue(foregroundJob.isCompleted)
        foregroundLease?.close()
        wake.assistHidden(assist)
        assertEquals(2, submittedAudio.size)

        // Stop cancels an unsent feature-owned recording before submission.
        store.setChat("chat-1", "Work", scope = scope)
        recordScript = { awaitCancellation() }
        idle(WAKE_PLAYBACK_COOLDOWN_MS + 1_000L)
        screenOffThenOn()
        val sr4 = ShadowSpeechRecognizer.getLatestSpeechRecognizer()
        assertNotNull(sr4)
        shadowOf(sr4).triggerOnReadyForSpeech(Bundle())
        shadowOf(sr4).triggerOnPartialResults(Bundle().apply {
            putStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION, arrayListOf("nova"))
        })
        idle(200)
        assertTrue(owner.capturing.value, "feature-owned unsent recording is active")

        admittedService.onStartCommand(Intent(app, WatchWakeService::class.java).setAction(WatchWakeService.ACTION_STOP), 0, 0)
        idle(100)
        assertFalse(owner.capturing.value, "Stop must cancel unsent feature-owned recording immediately")
        assertEquals(2, submittedAudio.size, "cancelled unsent recording must never be submitted")
    }

    @Test
    fun watchForegroundScreenOnWindowDefaultOffAndNegativeControlsHold() {
        grantWakePermissions()
        shadowOf(powerManager).setIsInteractive(true)
        recognitionService("com.example.speech", "com.example.speech.Recognizer")

        val store = WatchStore(app)
        val standby = app.wakeStandby
        val wake = WatchWake(
            context = app,
            store = store,
            standby = standby,
            speaking = MutableStateFlow(false),
            callActiveFlow = MutableStateFlow(false),
            claimWake = { true },
            backgroundCommand = { _, _ -> false },
        ).also { activeWakes += it }
        wake.start()

        // Default OFF background wake: visible -> hidden -> screen OFF -> ON starts no FGS and opens no recognizer.
        store.setWake(WatchWakeSettings(enabled = true, phrases = "nova", endSilenceMs = 2_500))
        wake.appShown()
        idle(100)
        wake.appHidden()
        wake.inApp = null
        idle(WAKE_PLAYBACK_COOLDOWN_MS + 1_000L)
        screenOffThenOn()
        assertNull(shadowOf(app).nextStartedService, "default OFF Watch backgroundWake must not start FGS")
        assertNull(ShadowSpeechRecognizer.getLatestSpeechRecognizer(), "default OFF Watch backgroundWake must not listen while hidden")

        // Foreground screen-on wake window works and rejects duplicate ACTION_SCREEN_ON / resume without OFF->ON edge.
        wake.appShown()
        idle(WAKE_PLAYBACK_COOLDOWN_MS + 1_000L)
        screenOffThenOn()
        val first = ShadowSpeechRecognizer.getLatestSpeechRecognizer()
        assertNotNull(first, "existing Watch foreground screen-on wake window must be preserved")

        app.sendBroadcast(Intent(Intent.ACTION_SCREEN_ON))
        idle(300)
        assertSame(first, ShadowSpeechRecognizer.getLatestSpeechRecognizer(), "duplicate ACTION_SCREEN_ON must not mint a fresh budget")

        idle(WAKE_SCREEN_WINDOW_MS + 1_000L)
        assertFalse(wake.listening.value, "5-second screen-on window must release recognizer when expired")

        wake.appHidden()
        idle(100)
        wake.appShown()
        idle(1_000L)
        assertSame(first, ShadowSpeechRecognizer.getLatestSpeechRecognizer(), "resume without screen OFF->ON must not mint a fresh budget")

        // Negative controls: empty phrases, active recording, and disabled wake setting.
        store.setWake(WatchWakeSettings(enabled = true, phrases = ""))
        screenOffThenOn()
        assertSame(first, ShadowSpeechRecognizer.getLatestSpeechRecognizer(), "empty phrases must not open recognizer")

        store.setWake(WatchWakeSettings(enabled = true, phrases = "nova"))
        wake.appRecording.value = true
        screenOffThenOn()
        assertSame(first, ShadowSpeechRecognizer.getLatestSpeechRecognizer(), "active recording must prevent wake window")

        wake.appRecording.value = false
        store.setWake(WatchWakeSettings(enabled = false, phrases = "nova"))
        idle(WAKE_PLAYBACK_COOLDOWN_MS + 1_000L)
        screenOffThenOn()
        assertSame(first, ShadowSpeechRecognizer.getLatestSpeechRecognizer(), "disabled watch wake must not open recognizer")
    }
}
