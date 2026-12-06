package dev.hermeskotlin.wear

import android.Manifest
import android.annotation.SuppressLint
import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.media.AudioManager
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import dev.hermeskotlin.wearlink.AndroidWakeRecognizer
import dev.hermeskotlin.wearlink.WAKE_PLAYBACK_COOLDOWN_MS
import dev.hermeskotlin.wearlink.WAKE_SCREEN_WINDOW_MS
import dev.hermeskotlin.wearlink.WakeEndSilence
import dev.hermeskotlin.wearlink.WakeLoop
import dev.hermeskotlin.wearlink.WakePhrases
import dev.hermeskotlin.wearlink.WakeRecognizer
import dev.hermeskotlin.wearlink.WakeWindowEnd
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * App/service-scoped owner for a watch wake phrase detected while [MainActivity] is not open.
 *
 * Verifies phone profile sync ([synchronizeProfile]) and refuses unknown/stale provenance or unselected targets
 * without inventing a new session or launching visible UI. Preserves Talk live selection (`liveVoice && store.live`)
 * vs one recorded request ending on the wake quiet spell, and cancels only unsent feature-owned capture on standby Stop
 * without stopping an already user-owned live call or submitted ask.
 */
class WatchBackgroundCommandOwner(
    private val store: WatchStore,
    private val synchronizeProfile: suspend () -> Boolean,
    private val profileReset: () -> Long,
    private val liveVoice: () -> Boolean,
    private val callActive: () -> Boolean,
    private val startLiveCall: () -> Unit,
    private val quiet: () -> Unit,
    private val recordAudio: suspend (endMs: Long) -> ByteArray?,
    private val submitAsk: (ByteArray) -> Unit,
    private val awaitWakeReleased: suspend () -> Unit,
    private val canRecord: () -> Boolean,
    private val deviceLocked: () -> Boolean,
    private val standbyArmed: () -> Boolean,
    private val busy: () -> Boolean = { false },
) {
    private val _capturing = MutableStateFlow(false)

    /** True while this owner holds the microphone for an unsent background wake request. */
    val capturing: StateFlow<Boolean> = _capturing.asStateFlow()

    private var unsentJob: Job? = null

    /**
     * Dispatches one background wake command on [scope]. Returns true if a verified Live call or ask was started.
     */
    suspend fun dispatch(scope: CoroutineScope, endMs: Int): Boolean {
        if (unsentJob != null || _capturing.value || !passesSyncGates()) return false
        val genBefore = profileReset()
        if (!synchronizeProfile()) return false
        if (profileReset() != genBefore) return false
        val phoneScope = store.phoneScope ?: return false
        val choice = store.chat.value
        val hasVerifiedTarget = !choice.id.isNullOrBlank() || !choice.botProfile.isNullOrBlank()
        if (!hasVerifiedTarget || choice.scope == null || choice.scope != phoneScope) return false
        if (!passesSyncGates()) return false
        awaitWakeReleased()
        if (unsentJob != null || _capturing.value || !passesSyncGates() || profileReset() != genBefore ||
            store.phoneScope != phoneScope || store.chat.value != choice
        ) {
            return false
        }
        if (liveVoice() && store.live.value) {
            startLiveCall()
            return true
        }
        quiet()
        fun stillOwnsCapture(job: Job?): Boolean = job != null && unsentJob === job && passesSyncGates() &&
            profileReset() == genBefore && store.phoneScope == phoneScope && store.chat.value == choice
        val job = scope.launch(start = CoroutineStart.LAZY) {
            val owner = coroutineContext[Job]
            try {
                if (!stillOwnsCapture(owner)) return@launch
                _capturing.value = true
                val audio = recordAudio(endMs.toLong())
                if (audio == null || audio.isEmpty()) return@launch
                if (!stillOwnsCapture(owner)) return@launch
                submitAsk(audio)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Recorder unavailable or revoked mid-capture: stay silent, never invent or open UI.
            } finally {
                _capturing.value = false
                if (unsentJob === owner) unsentJob = null
            }
        }
        unsentJob = job
        if (!job.start()) {
            if (unsentJob === job) unsentJob = null
            return false
        }
        return true
    }

    /**
     * Cancels an in-flight unsent feature-owned capture (before submission) without touching an already user-owned
     * live call or submitted ask.
     */
    fun cancelUnsentCapture() {
        unsentJob?.cancel()
        unsentJob = null
    }

    private fun passesSyncGates(): Boolean =
        canRecord() && !deviceLocked() && standbyArmed() && !callActive() && !busy()
}

/**
 * The watch's wake phrase, supporting both foreground in-app listening and optional Watch-local background standby.
 *
 * With background standby off (default), listening works only while the watch app is open (unchanged).
 * When the user enables Watch Background wake phrase locally (never modifying phone-owned [WatchStore.wake]),
 * [WatchWakeService] is requested ONLY while the watch app is visible and policy/permission/privacy/notification checks
 * pass. Once truthfully admitted ([standbyArmed]), genuine non-interactive → interactive screen edges while the watch
 * app is absent open one bounded [WAKE_SCREEN_WINDOW_MS] window strictly on an on-device recognizer (`onDeviceOnly = true`)
 * and dispatch through the app/service-scoped owner without opening UI or inventing a session.
 */
class WatchWake(
    private val context: Context,
    private val store: WatchStore,
    private val standby: WatchWakeStandbyKeeper,
    private val speaking: StateFlow<Boolean>,
    private val callActiveFlow: StateFlow<Boolean>,
    private val claimWake: suspend () -> Boolean,
    private val backgroundCommand: suspend (CoroutineScope, Int) -> Boolean,
    private val onStopBackgroundCapture: () -> Unit = {},
    private val backgroundBusy: StateFlow<Boolean> = MutableStateFlow(false),
    foregroundRecognizer: WakeRecognizer = AndroidWakeRecognizer(
        context = context,
        onDeviceOnly = false,
        korean = { WakePhrases.korean(WakePhrases.parse(store.wake.value.phrases)) },
    ),
    backgroundRecognizer: WakeRecognizer = AndroidWakeRecognizer(
        context = context,
        onDeviceOnly = true,
        korean = { WakePhrases.korean(WakePhrases.parse(store.wake.value.phrases)) },
    ),
    private val now: () -> Long = SystemClock::elapsedRealtime,
    private val interactiveCheck: () -> Boolean = {
        context.getSystemService(PowerManager::class.java)?.isInteractive == true
    },
    private val micPermissionCheck: () -> Boolean = {
        ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
    },
    private val micPrivacyAllowed: () -> Boolean = {
        context.getSystemService(AudioManager::class.java)?.isMicrophoneMute != true
    },
    private val deviceLocked: () -> Boolean = {
        context.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked == true
    },
    private val notificationsAllowed: () -> Boolean = { defaultNotificationsAllowed(context) },
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val foregroundLoop = WakeLoop(foregroundRecognizer, ::phrases, now)
    private val backgroundLoop = WakeLoop(backgroundRecognizer, ::phrases, now)
    private fun phrases(): List<String> = WakePhrases.parse(store.wake.value.phrases)

    private val _listening = MutableStateFlow(false)

    /** The recognizer holds the microphone now, from before it opens until it has let go. */
    val listening: StateFlow<Boolean> = _listening.asStateFlow()

    /** Truthful standby state: true only after [WatchWakeService] has entered microphone foreground admission. */
    val standbyArmed: StateFlow<Boolean> = standby.armed

    private var appVisible = false
    private var screenOn = false
    private val busy = MutableStateFlow(false)
    private var idleSince = now()
    private var window: Job? = null
    private var windowIsBackground = false
    private var screenWindowUntil: Long? = null
    private var screenWindowUsed = false
    private var receiver: BroadcastReceiver? = null

    /** The app's own start while it shows; the end of the request's quiet spell given. Null: the app isn't showing. */
    var inApp: ((endMs: Int) -> Unit)? = null

    /** The app's recording, which the activity reports. */
    val appRecording = MutableStateFlow(false)

    constructor(context: Context, app: HeraldWatch) : this(
        context = context,
        app = app,
        owner = createAppBackgroundOwner(context, app),
    )

    private constructor(context: Context, app: HeraldWatch, owner: WatchBackgroundCommandOwnerHolder) : this(
        context = context,
        store = app.store,
        standby = app.wakeStandby,
        speaking = app.speech.speaking,
        callActiveFlow = owner.callActive,
        claimWake = { app.link.claimWake() },
        backgroundCommand = { commandScope, endMs -> owner.owner.dispatch(commandScope, endMs) },
        onStopBackgroundCapture = { owner.owner.cancelUnsentCapture() },
        backgroundBusy = owner.owner.capturing,
    ) {
        owner.bindRelease { released() }
    }

    fun start() {
        standby.setStopHandler {
            store.setBackgroundWake(false)
            clearWindow()
            onStopBackgroundCapture()
        }
        screenOn = interactiveCheck()
        val screenReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                when (intent.action) {
                    Intent.ACTION_SCREEN_ON -> {
                        syncStandby()
                        if (screenOn || !interactiveCheck()) return
                        screenOn = true
                        screenWindowUntil = if (store.wake.value.enabled) now() + WAKE_SCREEN_WINDOW_MS else null
                        screenWindowUsed = false
                        startPendingWindow()
                    }
                    Intent.ACTION_SCREEN_OFF -> {
                        screenOn = false
                        clearWindow()
                    }
                }
            }
        }
        receiver = screenReceiver
        ContextCompat.registerReceiver(
            context,
            screenReceiver,
            IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_SCREEN_OFF)
            },
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        // Busy: recording, a call, a reply playing, or an unsent background capture.
        scope.launch {
            combine(callActiveFlow, speaking, appRecording, backgroundBusy) { call, isSpeaking, recording, bgCapturing ->
                call || isSpeaking || recording || bgCapturing
            }.distinctUntilChanged().collect { isBusy ->
                busy.value = isBusy
                if (isBusy) window?.cancel() else idleSince = now()
            }
        }
        // Watch settings or standby changes: enforce immediate cancellation and FGS release on opt-out/revocation.
        scope.launch {
            combine(store.wake, store.backgroundWake, standby.armed) { wakeSettings, bgOptIn, armed ->
                Triple(wakeSettings, bgOptIn, armed)
            }.collect { (wakeSettings, bgOptIn, armed) ->
                if (!wakeSettings.enabled || WakePhrases.parse(wakeSettings.phrases).isEmpty()) {
                    clearWindow()
                } else if (windowIsBackground && (!bgOptIn || !armed)) {
                    clearWindow()
                }
                syncStandby()
            }
        }
    }

    /** Unregisters receivers, releases standby, and cancels background coroutines (for teardown/tests). */
    fun stop() {
        receiver?.let { runCatching { context.unregisterReceiver(it) } }
        receiver = null
        clearWindow()
        standby.release()
        scope.cancel()
    }

    /** The activity is in sight: arm standby if eligible, and use what's left of a screen-on window without making one up. */
    fun appShown() {
        appVisible = true
        if (windowIsBackground) {
            window?.cancel()
            windowIsBackground = false
        }
        syncStandby()
        startPendingWindow()
    }

    /** Leaving the app ends its foreground window; standby (if already admitted) stays armed without opening a new window. */
    fun appHidden() {
        appVisible = false
        if (!windowIsBackground) {
            window?.cancel()
        }
        syncStandby()
    }

    /**
     * Waits until the recognizer has let go of the microphone, so the app's own recording or call never opens it while
     * the recognizer still has it. Bounded, should it never say so.
     */
    suspend fun released() {
        withTimeoutOrNull(RELEASE_MS) { _listening.first { !it } }
    }

    private fun clearWindow() {
        screenWindowUntil = null
        window?.cancel()
        window = null
        windowIsBackground = false
    }

    private fun syncStandby() {
        val eligibleConfig = store.wake.value.enabled &&
            store.backgroundWake.value &&
            phrases().isNotEmpty()
        val policyOk = eligibleConfig && micPermissionCheck() && micPrivacyAllowed() && notificationsAllowed()
        if (!policyOk) {
            standby.release()
            return
        }
        // Request starting microphone FGS ONLY while the Watch app has a visible eligible activity.
        if (appVisible && !standby.armed.value) {
            standby.requestStart()
        }
    }

    private fun startPendingWindow() {
        val until = screenWindowUntil ?: return
        if (!screenOn || now() >= until) {
            screenWindowUntil = null
            return
        }
        if (screenWindowUsed || !store.wake.value.enabled || phrases().isEmpty()) return
        if (appVisible) {
            screenWindowUsed = true
            if (!mayListenForeground()) return
            windowIsBackground = false
            window = scope.launch {
                val cooling = WAKE_PLAYBACK_COOLDOWN_MS - (now() - idleSince)
                if (cooling > 0) delay(cooling)
                listenForeground(until)
            }
        } else if (mayListenBackground()) {
            screenWindowUsed = true
            windowIsBackground = true
            window = scope.launch {
                val cooling = WAKE_PLAYBACK_COOLDOWN_MS - (now() - idleSince)
                if (cooling > 0) delay(cooling)
                listenBackground(until)
            }
        }
    }

    private fun mayListenForeground(): Boolean = screenOn && interactiveCheck() && appVisible && !busy.value && allowed() &&
        store.wake.value.enabled && phrases().isNotEmpty()

    private fun mayListenBackground(): Boolean = screenOn && interactiveCheck() && !appVisible &&
        standby.armed.value && store.backgroundWake.value && !busy.value &&
        allowed() && micPrivacyAllowed() && !deviceLocked() && notificationsAllowed() &&
        store.wake.value.enabled && phrases().isNotEmpty()

    /** The one foreground window, up to [until]; heard and still allowed, claimed, then started. */
    private suspend fun listenForeground(until: Long) {
        if (!mayListenForeground()) return
        val ms = (until - now()).takeIf { it > 0 } ?: return
        _listening.value = true
        val end = try {
            foregroundLoop.window(ms)
        } finally {
            // The recognizer has let go by now: cancelled, timed out or heard.
            _listening.value = false
        }
        screenWindowUntil = null
        if (end == WakeWindowEnd.Matched && mayListenForeground() && claimWake() && mayListenForeground()) {
            inApp?.invoke(WakeEndSilence.clamp(store.wake.value.endSilenceMs))
        }
    }

    /** The one background window, strictly on-device, up to [until]; heard and still allowed, claimed, then dispatched. */
    private suspend fun listenBackground(until: Long) {
        if (!mayListenBackground()) return
        val ms = (until - now()).takeIf { it > 0 } ?: return
        _listening.value = true
        val end = try {
            backgroundLoop.window(ms)
        } finally {
            _listening.value = false
            windowIsBackground = false
        }
        screenWindowUntil = null
        if (end == WakeWindowEnd.Matched && mayListenBackground() && claimWake() && mayListenBackground()) {
            val endMs = WakeEndSilence.clamp(store.wake.value.endSilenceMs)
            backgroundCommand(scope, endMs)
        }
    }

    fun allowed(): Boolean = micPermissionCheck()

    private class WatchBackgroundCommandOwnerHolder(
        val owner: WatchBackgroundCommandOwner,
        val callActive: StateFlow<Boolean>,
        private val releaseRef: Array<(suspend () -> Unit)?>,
    ) {
        fun bindRelease(fn: suspend () -> Unit) {
            releaseRef[0] = fn
        }
    }

    companion object {
        private const val RELEASE_MS = 2_000L

        internal fun defaultNotificationsAllowed(context: Context): Boolean {
            if (!NotificationManagerCompat.from(context).areNotificationsEnabled()) return false
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                return ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
            }
            return true
        }

        @SuppressLint("MissingPermission") // Checked by canRecord() before recording starts.
        private suspend fun recordWithPermission(recorder: WatchRecorder, endMs: Long): ByteArray? =
            recorder.record({}, endMs)

        private fun createAppBackgroundOwner(context: Context, app: HeraldWatch): WatchBackgroundCommandOwnerHolder {
            val releaseRef = arrayOfNulls<suspend () -> Unit>(1)
            val recorder = WatchRecorder()
            val callActive = MutableStateFlow(app.link.call.value?.active == true)
            app.scope.launch {
                app.link.call.map { it?.active == true }.distinctUntilChanged().collect { callActive.value = it }
            }
            val owner = WatchBackgroundCommandOwner(
                store = app.store,
                synchronizeProfile = { app.link.synchronizeProfile() },
                profileReset = { app.link.profileReset.value },
                liveVoice = { app.link.liveVoice.value },
                callActive = { app.link.call.value?.active == true },
                startLiveCall = {
                    app.link.dismissCall()
                    app.link.startCall()
                },
                quiet = { app.link.quiet() },
                recordAudio = { endMs -> recordWithPermission(recorder, endMs) },
                submitAsk = { audio -> app.link.ask(null, audio, WatchRecorder.MIME_TYPE) },
                awaitWakeReleased = { releaseRef[0]?.invoke() },
                canRecord = {
                    ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED &&
                        context.getSystemService(AudioManager::class.java)?.isMicrophoneMute != true
                },
                deviceLocked = {
                    context.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked == true
                },
                standbyArmed = { app.wakeStandby.armed.value },
            )
            return WatchBackgroundCommandOwnerHolder(owner, callActive, releaseRef)
        }
    }
}
