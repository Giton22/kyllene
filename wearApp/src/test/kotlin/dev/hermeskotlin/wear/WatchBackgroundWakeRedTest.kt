package dev.hermeskotlin.wear

import android.Manifest
import android.app.Application
import android.app.NotificationManager
import android.app.NotificationChannel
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
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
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
            claimWake = { _ -> true },
            backgroundCommand = { _, _, _ -> false },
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
        var profileDelayMs = 0L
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
                if (profileDelayMs > 0) delay(profileDelayMs)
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
        var claims = 0
        val claimedFor = mutableListOf<WatchChatChoice>()
        var onClaim: () -> Unit = {}
        var listeningAtClaim: Boolean? = null
        wake = WatchWake(
            context = app,
            store = store,
            standby = standby,
            speaking = MutableStateFlow(false),
            callActiveFlow = MutableStateFlow(false),
            claimWake = { chat ->
                claims++
                claimedFor += chat
                listeningAtClaim = wake.listening.value
                onClaim()
                claimResult
            },
            backgroundCommand = { commandScope, endMs, claim -> owner.dispatch(commandScope, endMs, claim) },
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
        // The phrase heard mid-utterance starts nothing yet: what follows it in the same breath isn't the request.
        shadowOf(sr).triggerOnPartialResults(Bundle().apply {
            putStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION, arrayListOf("nova"))
        })
        idle(300)
        assertEquals(null, recordedSilenceMs, "nothing records while the utterance with the phrase goes on")
        assertTrue(submittedAudio.isEmpty())
        // Once the utterance has ended (the final hypothesis), the request records anew.
        shadowOf(sr).triggerOnResults(Bundle().apply {
            putStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION, arrayListOf("nova check the weather"))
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
        shadowOf(srLive).triggerOnResults(Bundle().apply {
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
        shadowOf(sr2).triggerOnResults(Bundle().apply {
            putStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION, arrayListOf("nova"))
        })
        idle(300)
        assertEquals(1, submittedAudio.size, "denied paired WakeClaim must prevent watch background dispatch")

        // Failed profile sync or unselected target (null id & botProfile) must refuse without inventing a session.
        claimResult = true
        val claimsBeforeUnverified = claims
        syncResult = false
        idle(WAKE_PLAYBACK_COOLDOWN_MS + 1_000L)
        screenOffThenOn()
        val srUnsynced = ShadowSpeechRecognizer.getLatestSpeechRecognizer()
        assertNotNull(srUnsynced)
        shadowOf(srUnsynced).triggerOnReadyForSpeech(Bundle())
        shadowOf(srUnsynced).triggerOnResults(Bundle().apply {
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
        shadowOf(sr3).triggerOnResults(Bundle().apply {
            putStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION, arrayListOf("nova"))
        })
        idle(300)
        assertEquals(1, submittedAudio.size, "unselected chat target must not invent a new session in background")
        assertEquals(1, liveCallsStarted)
        // Neither the failed sync nor the unselected target claimed the utterance: the phone may still take it.
        assertEquals(claimsBeforeUnverified, claims, "a watch that can't start never claims")

        fun matchHiddenWake() {
            idle(WAKE_PLAYBACK_COOLDOWN_MS + 1_000L)
            screenOffThenOn()
            val recognizer = assertNotNull(ShadowSpeechRecognizer.getLatestSpeechRecognizer())
            shadowOf(recognizer).triggerOnResults(Bundle().apply {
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

        // Another chat chosen while the phone confirms the profile: the start was for the chat the phrase was heard in,
        // which isn't selected now, so nothing is claimed or started.
        val claimsBeforeSwitch = claims
        onProfileSync = { store.setChat("chat-2", "Other", scope = scope) }
        profileDelayMs = 2_000L
        matchHiddenWake()
        idle(3_000L)
        assertEquals(claimsBeforeSwitch, claims, "nothing claimed for a chat no longer selected")
        assertEquals(2, submittedAudio.size)
        onProfileSync = {}
        profileDelayMs = 0L
        // Chosen while the claim is out: claimed for the chat heard in, and nothing starts.
        store.setChat("chat-1", "Work", scope = scope)
        onClaim = { store.setChat("chat-2", "Other", scope = scope) }
        matchHiddenWake()
        assertEquals("chat-1", claimedFor.last().id, "claimed for the chat the phrase was heard in")
        assertEquals(2, submittedAudio.size)
        onClaim = {}
        store.setChat("chat-1", "Work", scope = scope)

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
        shadowOf(sr4).triggerOnResults(Bundle().apply {
            putStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION, arrayListOf("nova"))
        })
        idle(200)
        assertTrue(owner.capturing.value, "feature-owned unsent recording is active")

        admittedService.onStartCommand(Intent(app, WatchWakeService::class.java).setAction(WatchWakeService.ACTION_STOP), 0, 0)
        idle(100)
        assertFalse(owner.capturing.value, "Stop must cancel unsent feature-owned recording immediately")
        assertEquals(2, submittedAudio.size, "cancelled unsent recording must never be submitted")
    }

    private fun WatchWakeService.standbyText(): String? =
        shadowOf(this).lastForegroundNotification?.extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString()

    @Suppress("DEPRECATION")
    @Test
    fun watchAlwaysListenListensOnScreenOffAndLockedAndWhileChargingFollowsThePlug() {
        grantWakePermissions()
        shadowOf(powerManager).setIsInteractive(true)
        recognitionService("com.example.speech", "com.example.speech.Recognizer")

        val scope = WatchScope(gateway = "https://hermes.example", profile = "default")
        val store = WatchStore(app)
        assertFalse(store.alwaysWake.value, "Always listen is off until chosen")
        assertFalse(store.chargingWake.value, "Listen while charging is off until chosen")
        store.phoneScope = scope
        store.setChat("chat-1", "Work", scope = scope)
        store.setLive(false)
        store.setWake(WatchWakeSettings(enabled = true, phrases = "nova", endSilenceMs = 2_500))
        store.setBackgroundWake(true)
        val standby = app.wakeStandby

        var locked = false
        var recordGate = CompletableDeferred<ByteArray?>()
        var recordings = 0
        val submittedAudio = mutableListOf<ByteArray>()
        val owner = WatchBackgroundCommandOwner(
            store = store,
            synchronizeProfile = { true },
            profileReset = { 0L },
            liveVoice = { false },
            callActive = { false },
            startLiveCall = { error("no call: Talk live is off") },
            busy = { false },
            recordAudio = { recordings++; recordGate.await() },
            submitAsk = { audio, current, commit -> if (current()) { commit(); submittedAudio += audio } },
            canRecord = { true },
            deviceLocked = { locked },
            standbyArmed = { standby.armed.value },
        )
        var claims = 0
        var releases = 0
        var releasedStarted: Boolean? = null
        val wake = WatchWake(
            context = app,
            store = store,
            standby = standby,
            speaking = MutableStateFlow(false),
            callActiveFlow = MutableStateFlow(false),
            claimWake = { claims++; true },
            backgroundCommand = { commandScope, endMs, claim -> owner.dispatch(commandScope, endMs, claim) },
            sustainedCommand = { commandScope, endMs, claim -> owner.dispatch(commandScope, endMs, claim, sustained = true) },
            captureIsSustained = { owner.sustained },
            captureOptionHolds = { owner.sustainedOptionHolds() },
            releaseClaim = { started -> releases++; releasedStarted = started },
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
            deviceLocked = { locked },
        ).also { activeWakes += it }

        wake.start()
        wake.appShown()
        idle(200)
        val service = Robolectric.buildService(WatchWakeService::class.java, assertNotNull(shadowOf(app).nextStartedService))
            .create().startCommand(0, 0).get()
        assertTrue(wake.standbyArmed.value)
        assertEquals("Listening briefly when the screen turns on", service.standbyText())

        // Out of the app, the screen off and the watch locked: without the option nothing listens.
        wake.appHidden()
        wake.inApp = null
        shadowOf(powerManager).setIsInteractive(false)
        locked = true
        app.sendBroadcast(Intent(Intent.ACTION_SCREEN_OFF))
        idle(5 * 60_000L)
        assertNull(ShadowSpeechRecognizer.getLatestSpeechRecognizer(), "without the option nothing listens with the screen off")

        // Always listen: the on-device recognizer listens on and on, session after session; the notification says so.
        store.setAlwaysWake(true)
        idle(WAKE_PLAYBACK_COOLDOWN_MS + 500)
        assertEquals("Listening for the wake phrase, screen on or off", service.standbyText())
        assertNotNull(shadowOf(service).lastForegroundNotification.actions?.firstOrNull { it.title?.toString() == "Stop" })
        val sr = assertNotNull(ShadowSpeechRecognizer.getLatestSpeechRecognizer(), "Always listen: it listens, the screen off and locked")
        assertTrue(wake.listening.value)
        // A recognizer that hangs (not a word from it for 30 s) is replaced; one that hears anything never is.
        idle(31_000L)
        assertTrue(wake.listening.value, "it listens on")
        val renewed = assertNotNull(ShadowSpeechRecognizer.getLatestSpeechRecognizer())
        assertTrue(renewed !== sr, "a hung recognizer is replaced")
        // A session that ends without the phrase is followed by the next.
        shadowOf(renewed).triggerOnReadyForSpeech(Bundle())
        shadowOf(renewed).triggerOnResults(Bundle().apply {
            putStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION, arrayListOf("what a day"))
        })
        idle(3_000)
        val sr2 = assertNotNull(ShadowSpeechRecognizer.getLatestSpeechRecognizer())
        assertTrue(sr2 !== renewed, "the next session follows")
        assertEquals(0, claims, "words without the phrase start nothing")

        // Heard (the utterance over): claimed once, the request records anew; the heard words aren't the request.
        shadowOf(sr2).triggerOnReadyForSpeech(Bundle())
        shadowOf(sr2).triggerOnResults(Bundle().apply {
            putStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION, arrayListOf("nova what's the time"))
        })
        idle(300)
        assertEquals(1, claims)
        assertEquals(1, recordings, "locked and screen off, the request records")
        assertFalse(wake.listening.value, "the recognizer has let go")

        // The screen going off doesn't end what Always listen started.
        app.sendBroadcast(Intent(Intent.ACTION_SCREEN_OFF))
        idle(500)
        assertTrue(owner.pending.value, "screen-off keeps a capture Always listen started")
        recordGate.complete(byteArrayOf(7, 7))
        idle(300)
        assertEquals(1, submittedAudio.size, "what was said after the phrase goes to the selected chat")
        assertEquals(listOf<Byte>(7, 7), submittedAudio.single().toList())

        // Idle again, it listens again after the cooldown; its won claim was let go at the phone once all that was over.
        idle(WAKE_PLAYBACK_COOLDOWN_MS + 500)
        assertTrue(wake.listening.value, "listening again once the watch is idle")
        assertEquals(1, releases, "the claim is let go once what it started is over")
        assertEquals(true, releasedStarted, "as one that started: the same words heard late on the phone stay turned down")

        // Heard again; Always listen turned off while that request records, with the charging switch on but the watch
        // unplugged: the mode it started under is gone, so the request ends unsent.
        recordGate = CompletableDeferred()
        val sr3 = assertNotNull(ShadowSpeechRecognizer.getLatestSpeechRecognizer())
        shadowOf(sr3).triggerOnReadyForSpeech(Bundle())
        shadowOf(sr3).triggerOnResults(Bundle().apply {
            putStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION, arrayListOf("nova remind me later"))
        })
        idle(300)
        assertEquals(2, recordings)
        assertTrue(owner.pending.value)
        store.setChargingWake(true)
        idle(300)
        assertTrue(owner.pending.value, "Always listen still on")
        store.setAlwaysWake(false)
        idle(300)
        assertFalse(owner.pending.value, "the mode gone: the unsent request ends")
        recordGate.complete(byteArrayOf(9))
        idle(300)
        assertEquals(1, submittedAudio.size, "nothing of it is sent")
        assertEquals(2, releases, "and its claim is let go")
        assertFalse(wake.listening.value, "option off: listening stops")
        idle(5 * 60_000L)
        assertFalse(wake.listening.value, "not charging: nothing listens with the screen off")
        assertEquals("Listening briefly when the screen turns on", service.standbyText())

        // Always listen while charging: only on the charger, and unplugged it stops at once.
        app.sendBroadcast(Intent(Intent.ACTION_POWER_CONNECTED))
        idle(WAKE_PLAYBACK_COOLDOWN_MS + 500)
        assertTrue(wake.listening.value, "on the charger it listens, the screen off and locked")
        assertEquals("Listening for the wake phrase, screen on or off", service.standbyText())
        app.sendBroadcast(Intent(Intent.ACTION_POWER_DISCONNECTED))
        idle(300)
        assertFalse(wake.listening.value, "unplugged: listening stops")
        idle(5 * 60_000L)
        assertFalse(wake.listening.value)
        assertEquals("Listening briefly when the screen turns on", service.standbyText())

        // Unplugged just after the screen turned on (unlocked): what's left of that screen-on window is used.
        app.sendBroadcast(Intent(Intent.ACTION_POWER_CONNECTED))
        idle(WAKE_PLAYBACK_COOLDOWN_MS + 500)
        assertTrue(wake.listening.value)
        locked = false
        shadowOf(powerManager).setIsInteractive(true)
        app.sendBroadcast(Intent(Intent.ACTION_SCREEN_ON))
        idle(1_000)
        app.sendBroadcast(Intent(Intent.ACTION_POWER_DISCONNECTED))
        idle(300)
        assertTrue(wake.listening.value, "unplugged: the rest of the screen-on window")
        idle(WAKE_SCREEN_WINDOW_MS)
        assertFalse(wake.listening.value, "no more than the five seconds from the screen turning on")
        assertEquals(2, recordings)
    }

    @Test
    fun watchAlwaysListenWithNoOnDeviceRecognizerSaysSoTriesNowAndThenAndTakesOneUpOnceThere() {
        var onDevice = false
        grantWakePermissions()
        shadowOf(powerManager).setIsInteractive(true)
        recognitionService("com.example.speech", "com.example.speech.Recognizer")
        val store = WatchStore(app)
        store.setWake(WatchWakeSettings(enabled = true, phrases = "nova"))
        store.setBackgroundWake(true)
        store.setAlwaysWake(true)
        val standby = app.wakeStandby
        val wake = WatchWake(
            context = app,
            store = store,
            standby = standby,
            speaking = MutableStateFlow(false),
            callActiveFlow = MutableStateFlow(false),
            claimWake = { error("nothing is heard") },
            backgroundCommand = { _, _, _ -> error("nothing is heard") },
            backgroundRecognizer = AndroidWakeRecognizer(
                context = app,
                onDeviceAvailable = { onDevice },
                onDeviceOnly = true,
                createOnDevice = { SpeechRecognizer.createSpeechRecognizer(it) },
                korean = { false },
            ),
        ).also { activeWakes += it }
        wake.start()
        wake.appShown()
        idle(200)
        val service = Robolectric.buildService(WatchWakeService::class.java, assertNotNull(shadowOf(app).nextStartedService))
            .create().startCommand(0, 0).get()
        wake.appHidden()
        shadowOf(powerManager).setIsInteractive(false)
        app.sendBroadcast(Intent(Intent.ACTION_SCREEN_OFF))
        idle(WAKE_PLAYBACK_COOLDOWN_MS + 1_000L)

        assertNull(ShadowSpeechRecognizer.getLatestSpeechRecognizer(), "never the network recognizer out of the app")
        assertFalse(wake.listening.value)
        assertEquals("Can’t listen: on-device speech recognition isn’t available", service.standbyText())

        // An on-device recognizer installed meanwhile is taken up at the next try, and it says so.
        onDevice = true
        idle(61_000L)
        assertTrue(wake.listening.value)
        val sr = assertNotNull(ShadowSpeechRecognizer.getLatestSpeechRecognizer())
        shadowOf(sr).triggerOnReadyForSpeech(Bundle())
        idle(100)
        assertEquals("Listening for the wake phrase, screen on or off", service.standbyText())
    }

    @Test
    fun watchStandbyNotificationGoneOrItsChannelBlockedEndsListeningAtOnce() {
        grantWakePermissions()
        shadowOf(powerManager).setIsInteractive(true)
        recognitionService("com.example.speech", "com.example.speech.Recognizer")
        val store = WatchStore(app)
        store.setWake(WatchWakeSettings(enabled = true, phrases = "nova"))
        store.setBackgroundWake(true)
        store.setAlwaysWake(true)
        val standby = app.wakeStandby
        val wake = WatchWake(
            context = app,
            store = store,
            standby = standby,
            speaking = MutableStateFlow(false),
            callActiveFlow = MutableStateFlow(false),
            claimWake = { error("nothing is heard") },
            backgroundCommand = { _, _, _ -> error("nothing is heard") },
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
        Robolectric.buildService(WatchWakeService::class.java, assertNotNull(shadowOf(app).nextStartedService)).create().startCommand(0, 0)
        wake.appHidden()
        idle(WAKE_PLAYBACK_COOLDOWN_MS + 1_000L)
        assertTrue(wake.listening.value, "Always listen: listening out of the app")

        // The notification goes (swiped away; its dismissal not delivered yet): listening ends within a check.
        val notifications = app.getSystemService(NotificationManager::class.java)
        notifications.cancel(WatchWakeService.NOTIFICATION_ID)
        idle(300)
        assertFalse(wake.listening.value, "nothing listens once standby can't be seen")
        idle(60_000L)
        assertFalse(wake.listening.value)

        // Its channel blocked: the broadcast lets standby go at once.
        val channel = notifications.getNotificationChannel(WatchWakeService.CHANNEL_ID)
        if (channel != null) channel.importance = NotificationManager.IMPORTANCE_NONE
        else notifications.createNotificationChannel(NotificationChannel(WatchWakeService.CHANNEL_ID, "Standby", NotificationManager.IMPORTANCE_NONE))
        app.sendBroadcast(Intent(NotificationManager.ACTION_NOTIFICATION_CHANNEL_BLOCK_STATE_CHANGED))
        idle()
        assertFalse(wake.standbyArmed.value, "a blocked channel lets standby go at once")
    }

    @Test
    fun watchChargingOptionTakesOverAScreenOnWindowAndUnpluggedUsesWhatsLeftOfItAndItsWordsFollowThroughACall() {
        grantWakePermissions()
        shadowOf(powerManager).setIsInteractive(true)
        recognitionService("com.example.speech", "com.example.speech.Recognizer")
        val store = WatchStore(app)
        store.setWake(WatchWakeSettings(enabled = true, phrases = "nova"))
        store.setBackgroundWake(true)
        store.setChargingWake(true)
        val standby = app.wakeStandby
        val wake = WatchWake(
            context = app,
            store = store,
            standby = standby,
            speaking = MutableStateFlow(false),
            callActiveFlow = MutableStateFlow(false),
            claimWake = { error("nothing is heard") },
            backgroundCommand = { _, _, _ -> error("nothing is heard") },
            backgroundRecognizer = AndroidWakeRecognizer(
                context = app,
                onDeviceAvailable = { true },
                onDeviceOnly = true,
                createOnDevice = { SpeechRecognizer.createSpeechRecognizer(it) },
                korean = { false },
            ),
            deviceLocked = { false },
        ).also { activeWakes += it }
        wake.start()
        wake.appShown()
        idle(200)
        val service = Robolectric.buildService(WatchWakeService::class.java, assertNotNull(shadowOf(app).nextStartedService))
            .create().startCommand(0, 0).get()
        wake.appHidden()
        idle(WAKE_PLAYBACK_COOLDOWN_MS + 1_000L)
        assertFalse(wake.listening.value, "unplugged: only at screen-on")

        // The ordinary screen-on window opens; plugged in a second later, continuous listening takes over; unplugged a
        // second after that, what's left of the screen-on window is used.
        screenOffThenOn()
        assertTrue(wake.listening.value, "the screen-on window")
        app.sendBroadcast(Intent(Intent.ACTION_POWER_CONNECTED))
        idle(1_000)
        assertTrue(wake.listening.value)
        assertEquals("Listening for the wake phrase, screen on or off", service.standbyText())
        app.sendBroadcast(Intent(Intent.ACTION_POWER_DISCONNECTED))
        idle(300)
        assertTrue(wake.listening.value, "unplugged within it: the rest of the screen-on window")
        idle(WAKE_SCREEN_WINDOW_MS)
        assertFalse(wake.listening.value, "no more than the five seconds from the screen turning on")
        assertEquals("Listening briefly when the screen turns on", service.standbyText())

        // A call holds the standby service; plugged in and out during it, standby's notification follows.
        assertTrue(standby.retainCall("call-1") {})
        app.sendBroadcast(Intent(Intent.ACTION_POWER_CONNECTED))
        idle(300)
        assertEquals("Listening for the wake phrase, screen on or off", service.standbyText())
        app.sendBroadcast(Intent(Intent.ACTION_POWER_DISCONNECTED))
        idle(300)
        assertEquals("Listening briefly when the screen turns on", service.standbyText())
        standby.releaseCall("call-1")
        idle(100)
        assertEquals("Listening briefly when the screen turns on", service.standbyText())
    }

    @Test
    fun watchOrdinaryStandbyWithNoOnDeviceRecognizerSaysSoFromTheStart() {
        grantWakePermissions()
        shadowOf(powerManager).setIsInteractive(true)
        val store = WatchStore(app)
        store.setWake(WatchWakeSettings(enabled = true, phrases = "nova"))
        store.setBackgroundWake(true)
        val wake = WatchWake(
            context = app,
            store = store,
            standby = app.wakeStandby,
            speaking = MutableStateFlow(false),
            callActiveFlow = MutableStateFlow(false),
            claimWake = { error("nothing is heard") },
            backgroundCommand = { _, _, _ -> error("nothing is heard") },
            backgroundRecognizer = AndroidWakeRecognizer(
                context = app,
                onDeviceAvailable = { false },
                onDeviceOnly = true,
                createOnDevice = { SpeechRecognizer.createSpeechRecognizer(it) },
                korean = { false },
            ),
        ).also { activeWakes += it }
        wake.start()
        wake.appShown()
        idle(200)
        val service = Robolectric.buildService(WatchWakeService::class.java, assertNotNull(shadowOf(app).nextStartedService))
            .create().startCommand(0, 0).get()
        idle(100)
        assertEquals("Can’t listen: on-device speech recognition isn’t available", service.standbyText(), "before any screen-on")
    }

    @Test
    fun watchStandbyWithItsNotificationChannelTurnedOffNeverListensOutOfView() {
        grantWakePermissions()
        shadowOf(powerManager).setIsInteractive(true)
        recognitionService("com.example.speech", "com.example.speech.Recognizer")
        val scope = WatchScope(gateway = "https://hermes.example", profile = "default")
        val store = WatchStore(app)
        store.phoneScope = scope
        store.setChat("chat-1", "Work", scope = scope)
        store.setWake(WatchWakeSettings(enabled = true, phrases = "nova", endSilenceMs = 2_500))
        store.setBackgroundWake(true)
        val standby = app.wakeStandby
        var dispatched = 0
        val wake = WatchWake(
            context = app,
            store = store,
            standby = standby,
            speaking = MutableStateFlow(false),
            callActiveFlow = MutableStateFlow(false),
            claimWake = { _ -> true },
            backgroundCommand = { _, _, _ -> dispatched++; true },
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
        val startIntent = assertNotNull(shadowOf(app).nextStartedService)
        Robolectric.buildService(WatchWakeService::class.java, startIntent).create().startCommand(0, 0)
        assertTrue(wake.standbyArmed.value)

        // The user turns the standby notification's channel off: there would be no notification and no Stop.
        val notifications = app.getSystemService(NotificationManager::class.java)
        val channel = notifications.getNotificationChannel(WatchWakeService.CHANNEL_ID)
        if (channel != null) channel.importance = NotificationManager.IMPORTANCE_NONE
        else notifications.createNotificationChannel(NotificationChannel(WatchWakeService.CHANNEL_ID, "Wake", NotificationManager.IMPORTANCE_NONE))
        assertEquals(NotificationManager.IMPORTANCE_NONE, notifications.getNotificationChannel(WatchWakeService.CHANNEL_ID).importance)

        wake.appHidden()
        idle(WAKE_PLAYBACK_COOLDOWN_MS + 1_000L)
        screenOffThenOn()
        assertFalse(wake.standbyArmed.value, "standby lets go when its notification can't be seen")
        assertNull(ShadowSpeechRecognizer.getLatestSpeechRecognizer(), "nothing listens out of view without it")
        assertEquals(0, dispatched)
    }

    @Test
    fun watchStandbyNotificationSwipedAwayLetsStandbyGoUntilTheAppShowsAgain() {
        grantWakePermissions()
        shadowOf(powerManager).setIsInteractive(true)
        recognitionService("com.example.speech", "com.example.speech.Recognizer")
        val scope = WatchScope(gateway = "https://hermes.example", profile = "default")
        val store = WatchStore(app)
        store.phoneScope = scope
        store.setChat("chat-1", "Work", scope = scope)
        store.setWake(WatchWakeSettings(enabled = true, phrases = "nova", endSilenceMs = 2_500))
        store.setBackgroundWake(true)
        var dispatched = 0
        val wake = WatchWake(
            context = app,
            store = store,
            standby = app.wakeStandby,
            speaking = MutableStateFlow(false),
            callActiveFlow = MutableStateFlow(false),
            claimWake = { _ -> true },
            backgroundCommand = { _, _, _ -> dispatched++; true },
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
        val startIntent = assertNotNull(shadowOf(app).nextStartedService)
        val service = Robolectric.buildService(WatchWakeService::class.java, startIntent).create().startCommand(0, 0).get()
        assertTrue(wake.standbyArmed.value)
        assertNotNull(shadowOf(service).lastForegroundNotification?.deleteIntent, "the standby notification says when it's swiped away")

        // Swiped away: nothing shows standby or its Stop, so standby lets go. The switch stays on.
        service.onStartCommand(Intent(app, WatchWakeService::class.java).setAction(WatchWakeService.ACTION_DISMISSED), 0, 0)
        idle(100)
        assertFalse(wake.standbyArmed.value)
        assertTrue(store.backgroundWake.value)
        wake.appHidden()
        idle(WAKE_PLAYBACK_COOLDOWN_MS + 1_000L)
        screenOffThenOn()
        assertNull(ShadowSpeechRecognizer.getLatestSpeechRecognizer(), "nothing listens out of view once it's gone")
        assertEquals(0, dispatched)

        // In view again, standby is asked for again, and with it its notification.
        wake.appShown()
        idle(200)
        assertNotNull(shadowOf(app).nextStartedService)
    }

    @Test
    fun watchForegroundStartHoldsItsClaimThroughItsProfileCheckAndSaysWhetherItStarted() {
        grantWakePermissions()
        shadowOf(powerManager).setIsInteractive(true)
        recognitionService("com.example.speech", "com.example.speech.Recognizer")

        val store = WatchStore(app)
        val releases = mutableListOf<Boolean>()
        val claimedFor = mutableListOf<WatchChatChoice>()
        var onClaim: () -> Unit = {}
        val wake = WatchWake(
            context = app,
            store = store,
            standby = app.wakeStandby,
            speaking = MutableStateFlow(false),
            callActiveFlow = MutableStateFlow(false),
            claimWake = { chat -> claimedFor += chat; onClaim(); true },
            backgroundCommand = { _, _, _ -> false },
            releaseClaim = { started -> releases += started },
        ).also { activeWakes += it }
        wake.start()
        store.setWake(WatchWakeSettings(enabled = true, phrases = "nova", endSilenceMs = 2_500))
        val activityScope = CoroutineScope(Dispatchers.Main.immediate)
        var starts = 0
        // The app's start: it checks the profile first (15 s here), then records the request (3 s).
        var setup: () -> Deferred<Boolean> = {
            activityScope.async {
                delay(15_000)
                activityScope.launch {
                    wake.appRecording.value = true
                    delay(3_000)
                    wake.appRecording.value = false
                }
                true
            }
        }
        val startedIn = mutableListOf<WatchChatChoice>()
        wake.inApp = { _, chat -> starts++; startedIn += chat; setup() }
        wake.appShown()
        fun heard() {
            idle(WAKE_PLAYBACK_COOLDOWN_MS + 1_000L)
            screenOffThenOn()
            val sr = assertNotNull(ShadowSpeechRecognizer.getLatestSpeechRecognizer())
            shadowOf(sr).triggerOnReadyForSpeech(Bundle())
            shadowOf(sr).triggerOnResults(Bundle().apply {
                putStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION, arrayListOf("nova what's the time"))
            })
            idle(300)
        }
        heard()
        assertEquals(1, starts)
        idle(10_000)
        assertTrue(releases.isEmpty(), "still checking the profile: the claim holds at the phone")
        idle(5_000)
        assertTrue(releases.isEmpty(), "recording")
        idle(4_000)
        assertEquals(listOf(true), releases, "over: let go, as one that started")

        // The activity goes while its start still checks the profile: nothing started, so the claim is withdrawn.
        var pending: Deferred<Boolean>? = null
        setup = { activityScope.async { delay(15_000); true }.also { pending = it } }
        heard()
        assertEquals(2, starts)
        idle(2_000)
        assertNotNull(pending).cancel()
        idle(100)
        assertEquals(listOf(true, false), releases, "gone before it started: withdrawn, so the phone may start")

        // Its check found it couldn't start (no profile): withdrawn too.
        setup = { activityScope.async { delay(5_000); false } }
        heard()
        assertEquals(3, starts)
        idle(5_100)
        assertEquals(listOf(true, false, false), releases)

        // Another chat chosen while the claim is out: claimed for, and handed to the app's start as, the chat the phrase
        // was heard in, which the app's start then finds isn't selected any more.
        val workScope = WatchScope("https://hermes.example")
        store.setChat("chat-a", "A", scope = workScope)
        onClaim = { store.setChat("chat-b", "B", scope = workScope) }
        setup = { activityScope.async { false } }
        heard()
        assertEquals(4, starts)
        assertEquals("chat-a", claimedFor.last().id)
        assertEquals("chat-a", startedIn.last().id, "the start is for the chat heard in, not the one chosen meanwhile")
        activityScope.cancel()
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
            claimWake = { _ -> true },
            backgroundCommand = { _, _, _ -> false },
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
