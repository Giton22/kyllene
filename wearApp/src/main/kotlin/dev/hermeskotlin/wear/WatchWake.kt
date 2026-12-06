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
import dev.hermeskotlin.wearlink.WatchScope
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
    private val startLiveCall: (current: () -> Boolean) -> Boolean,
    private val recordAudio: suspend (endMs: Long) -> ByteArray?,
    private val submitAsk: suspend (ByteArray, current: () -> Boolean, committed: () -> Unit) -> Unit,
    private val canRecord: () -> Boolean,
    private val deviceLocked: () -> Boolean,
    private val standbyArmed: () -> Boolean,
    private val busy: () -> Boolean = { false },
) {
    private val _capturing = MutableStateFlow(false)

    /** True while this owner holds the microphone for an unsent background wake request. */
    val capturing: StateFlow<Boolean> = _capturing.asStateFlow()
    private val _pending = MutableStateFlow(false)
    val pending: StateFlow<Boolean> = _pending.asStateFlow()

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
        if (!choice.isVerifiedWakeTarget(phoneScope)) return false
        fun ownsTarget(): Boolean = profileReset() == genBefore && store.phoneScope == phoneScope && store.chat.value == choice
        if (!passesSyncGates() || !ownsTarget()) return false
        if (liveVoice() && store.live.value) {
            // Once the link reserves this call, its own call state is no longer a competing owner.
            return startLiveCall { hasWakeAuthority() && ownsTarget() && liveVoice() && store.live.value }
        }
        fun stillOwnsCapture(job: Job?): Boolean = job != null && job.isActive && unsentJob === job &&
            passesSyncGates() && ownsTarget()

        val job = scope.launch(start = CoroutineStart.LAZY) {
            val owner = coroutineContext[Job]
            try {
                if (!stillOwnsCapture(owner)) return@launch
                _capturing.value = true
                val audio = recordAudio(endMs.toLong())
                if (audio == null || audio.isEmpty()) return@launch
                if (!stillOwnsCapture(owner)) return@launch
                _capturing.value = false // The recorder has released its native microphone before link dispatch.
                submitAsk(audio, { stillOwnsCapture(owner) }) {
                    // The transfer can now have an effect. Do not cancel it on standby loss.
                    if (unsentJob === owner) {
                        unsentJob = null
                        _pending.value = false
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Recorder unavailable or revoked mid-capture: stay silent, never invent or open UI.
            } finally {
                if (unsentJob === owner) {
                    _capturing.value = false
                    unsentJob = null
                    _pending.value = false
                }
            }
        }
        unsentJob = job
        _pending.value = true
        if (!job.start()) {
            if (unsentJob === job) {
                unsentJob = null
                _pending.value = false
            }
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
    }

    suspend fun awaitUnsentRelease() {
        unsentJob?.join()
    }

    private fun hasWakeAuthority(): Boolean = canRecord() && !deviceLocked() && standbyArmed() && !busy() &&
        store.backgroundWake.value && store.wake.value.enabled && WakePhrases.parse(store.wake.value.phrases).isNotEmpty()

    private fun passesSyncGates(): Boolean = hasWakeAuthority() && !callActive()
}

/** Mirrors the link/relay contract: a selected bot belongs to the confirmed gateway, not its browsing profile. */
internal fun WatchChatChoice.isVerifiedWakeTarget(phoneScope: WatchScope): Boolean {
    val target = scope ?: return false
    val bot = botProfile
    return if (bot == null) !id.isNullOrBlank() && target == phoneScope
    else bot.isNotBlank() && target.gateway == phoneScope.gateway && target.profile == bot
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
    private val awaitBackgroundRelease: suspend () -> Unit = {},
    private val profileResetFlow: StateFlow<Long> = MutableStateFlow(0L),
    private val submittedBusy: () -> Boolean = { false },
    private val callBusyNow: () -> Boolean = { callActiveFlow.value },
    private val pendingBackgroundCall: () -> Boolean = { false },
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
    private var foregroundMic: Any? = null
    private var externalRecognizerMic: AutoCloseable? = null
    private var assistOwner: Any? = null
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
        onStopBackgroundCapture = {
            owner.owner.cancelUnsentCapture()
            app.link.cancelUnsentWakeCall()
        },
        awaitBackgroundRelease = { owner.owner.awaitUnsentRelease() },
        profileResetFlow = app.link.profileReset,
        submittedBusy = { app.link.wakeTurnBusy() },
        callBusyNow = { app.link.call.value?.active == true },
        pendingBackgroundCall = { app.link.hasUnsentWakeCall },
        backgroundBusy = owner.owner.pending,
    ) {
        owner.blocked = { !backgroundAccessAllowed() || speaking.value || submittedBusy() }
    }

    fun start() {
        standby.setStopHandler {
            store.setBackgroundWake(false)
            clearWindow()
            onStopBackgroundCapture()
        }
        standby.setLossHandler { if (windowIsBackground || backgroundBusy.value || pendingBackgroundCall()) clearWindow(revoke = true) }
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
                    AudioManager.ACTION_MICROPHONE_MUTE_CHANGED, Intent.ACTION_USER_PRESENT -> checkRuntimePolicy()
                    Intent.ACTION_SCREEN_OFF -> {
                        screenOn = false
                        clearWindow(revoke = true)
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
                addAction(AudioManager.ACTION_MICROPHONE_MUTE_CHANGED)
                addAction(Intent.ACTION_USER_PRESENT)
            },
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        // Don't mistake the hidden standby's own dispatch/recorder/call for a new competing mic owner.
        scope.launch {
            combine(callActiveFlow, speaking, appRecording, backgroundBusy) { call, isSpeaking, recording, bg ->
                call || isSpeaking || recording || bg
            }.distinctUntilChanged().collect { isBusy ->
                busy.value = isBusy
                if (!isBusy) idleSince = now()
                else if (windowIsBackground && (speaking.value || appRecording.value)) clearWindow(revoke = true)
                else if (!windowIsBackground) window?.cancel()
            }
        }
        // FGS admission callbacks must not themselves trigger another start. Only current visible policy may request it.
        scope.launch {
            combine(store.wake, store.backgroundWake) { wakeSettings, bgOptIn -> wakeSettings to bgOptIn }
                .collect { (wakeSettings, bgOptIn) ->
                    if (!wakeSettings.enabled || phrases().isEmpty()) clearWindow(revoke = true)
                    else if (!bgOptIn && windowIsBackground) clearWindow(revoke = true)
                    syncStandby()
                }
        }
        scope.launch {
            var prior = profileResetFlow.value
            profileResetFlow.collect { current ->
                if (current != prior) {
                    prior = current
                    clearWindow(revoke = true)
                }
            }
        }
    }

    /** Unregisters receivers, releases standby, and cancels background coroutines (for teardown/tests). */
    fun stop() {
        receiver?.let { runCatching { context.unregisterReceiver(it) } }
        receiver = null
        clearWindow(revoke = true)
        standby.release()
        scope.cancel()
    }

    /** The activity is in sight: arm standby if eligible, and use what's left of a screen-on window without making one up. */
    fun appShown() {
        appVisible = true
        if (windowIsBackground || backgroundBusy.value || pendingBackgroundCall()) clearWindow(revoke = true)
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

    /** Fence hidden ownership before launching any foreground/Assist mic; timeout is a refusal. */
    internal suspend fun acquireForegroundMic(): AutoCloseable? {
        if (foregroundMic != null) return null
        val token = Any()
        foregroundMic = token
        val lease = AutoCloseable { if (foregroundMic === token) foregroundMic = null }
        var acquired = false
        try {
            window?.cancel()
            onStopBackgroundCapture()
            acquired = withTimeoutOrNull(RELEASE_MS) {
                released()
                awaitBackgroundRelease()
                !callBusyNow()
            } == true
            return lease.takeIf { acquired }
        } finally {
            if (!acquired) lease.close()
        }
    }

    // The system recognition Activity can outlive this Activity's onStop or configuration change.
    internal fun externalRecognizerStarted(lease: AutoCloseable) {
        externalRecognizerMic = lease
    }

    internal fun externalRecognizerFinished() {
        val lease = externalRecognizerMic
        externalRecognizerMic = null
        lease?.close()
    }

    internal fun assistShown(owner: Any) {
        assistOwner = owner
        clearWindow(revoke = true)
    }

    internal fun assistHidden(owner: Any) {
        if (assistOwner === owner) assistOwner = null
    }

    suspend fun released() {
        _listening.first { !it }
    }

    private fun clearWindow(revoke: Boolean = false) {
        val hadWork = windowIsBackground || backgroundBusy.value || pendingBackgroundCall()
        screenWindowUntil = null
        window?.cancel()
        window = null
        windowIsBackground = false
        if (revoke && hadWork) onStopBackgroundCapture()
    }

    private fun checkRuntimePolicy() {
        syncStandby()
        if (windowIsBackground && !backgroundAccessAllowed()) clearWindow(revoke = true)
    }

    private fun backgroundAccessAllowed(): Boolean = screenOn && interactiveCheck() && !appVisible &&
        assistOwner == null && foregroundMic == null && !appRecording.value && allowed() && micPrivacyAllowed() &&
        !deviceLocked() && notificationsAllowed()

    private fun syncStandby() {
        val eligibleConfig = store.wake.value.enabled &&
            store.backgroundWake.value &&
            phrases().isNotEmpty()
        val policyOk = eligibleConfig && micPermissionCheck() && micPrivacyAllowed() && notificationsAllowed()
        if (!policyOk) {
            if (windowIsBackground || backgroundBusy.value || pendingBackgroundCall()) clearWindow(revoke = true)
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
            val job = scope.launch(start = CoroutineStart.LAZY) {
                val monitor = launch {
                    while (true) {
                        delay(AUTHORITY_CHECK_MS)
                        if (!backgroundAccessAllowed() || submittedBusy() || speaking.value) {
                            clearWindow(revoke = true)
                            break
                        }
                    }
                }
                try {
                    val cooling = WAKE_PLAYBACK_COOLDOWN_MS - (now() - idleSince)
                    if (cooling > 0) delay(cooling)
                    listenBackground(until)
                    while (backgroundBusy.value || pendingBackgroundCall()) delay(AUTHORITY_CHECK_MS)
                } finally {
                    monitor.cancel()
                    if (window === coroutineContext[Job]) windowIsBackground = false
                }
            }
            window = job
            job.start()
        }
    }

    private fun mayListenForeground(): Boolean = screenOn && interactiveCheck() && appVisible && !busy.value && !_listening.value &&
        foregroundMic == null && assistOwner == null && allowed() &&
        store.wake.value.enabled && phrases().isNotEmpty()

    private fun mayListenBackground(): Boolean = backgroundAccessAllowed() && standby.armed.value &&
        store.backgroundWake.value && !busy.value && !_listening.value && !submittedBusy() &&
        !speaking.value && !callBusyNow() && store.wake.value.enabled && phrases().isNotEmpty()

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
        }
        screenWindowUntil = null
        if (end == WakeWindowEnd.Matched && mayListenBackground() && claimWake() && mayListenBackground()) {
            val endMs = WakeEndSilence.clamp(store.wake.value.endSilenceMs)
            backgroundCommand(scope, endMs)
        }
    }

    fun allowed(): Boolean = micPermissionCheck()

    private class WatchBackgroundCommandOwnerHolder(val callActive: StateFlow<Boolean>) {
        lateinit var owner: WatchBackgroundCommandOwner
        var blocked: () -> Boolean = { true }
    }

    companion object {
        private const val RELEASE_MS = 2_000L
        private const val AUTHORITY_CHECK_MS = 250L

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
            val recorder = WatchRecorder()
            val callActive = MutableStateFlow(app.link.call.value?.active == true)
            app.scope.launch(Dispatchers.Main.immediate) {
                app.link.call.map { it?.active == true }.distinctUntilChanged().collect { callActive.value = it }
            }
            val holder = WatchBackgroundCommandOwnerHolder(callActive)
            holder.owner = WatchBackgroundCommandOwner(
                store = app.store,
                synchronizeProfile = app.link::synchronizeWakeProfile,
                profileReset = { app.link.profileReset.value },
                liveVoice = { app.link.liveVoice.value },
                callActive = { app.link.call.value?.active == true },
                startLiveCall = app.link::startWakeCall,
                recordAudio = { endMs -> recordWithPermission(recorder, endMs) },
                submitAsk = app.link::submitWakeAsk,
                busy = { holder.blocked() },
                canRecord = {
                    ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED &&
                        context.getSystemService(AudioManager::class.java)?.isMicrophoneMute != true
                },
                deviceLocked = {
                    context.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked == true
                },
                standbyArmed = { app.wakeStandby.armed.value },
            )
            return holder
        }
    }
}
