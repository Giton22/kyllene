package dev.hermeskotlin.wear

import android.Manifest
import android.annotation.SuppressLint
import android.app.KeyguardManager
import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.media.AudioManager
import android.os.BatteryManager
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
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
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
    /** The watch is plugged in, for Always listen while charging. */
    private val pluggedNow: () -> Boolean = { false },
) {
    private val _capturing = MutableStateFlow(false)

    /** True while this owner holds the microphone for an unsent background wake request. */
    val capturing: StateFlow<Boolean> = _capturing.asStateFlow()
    private val _pending = MutableStateFlow(false)
    val pending: StateFlow<Boolean> = _pending.asStateFlow()

    private var unsentJob: Job? = null

    /**
     * Dispatches one background wake command on [scope]. Returns true if a verified Live call or ask was started.
     * [claim] (one start per utterance across the phone and the watch) is asked, for the chat selected as the phrase was
     * heard, only once the target is verified, so a watch that can't start never takes the utterance from the phone.
     */
    suspend fun dispatch(scope: CoroutineScope, endMs: Int, claim: suspend (WatchChatChoice) -> Boolean = { true }, sustained: Boolean = false): Boolean {
        if (unsentJob != null || _capturing.value || callActive()) return false
        // The chat selected as the phrase was heard: the start is for it, not for one chosen while the phone is asked.
        val choice = store.chat.value
        // Heard in Always listen (or while charging): it goes on with the screen off and the watch locked, while the
        // option it was heard under still holds.
        this.sustained = sustained
        underAlways = store.alwaysWake.value
        if (!passesSyncGates()) return false
        val genBefore = profileReset()
        if (!synchronizeProfile()) return false
        if (profileReset() != genBefore) return false
        val phoneScope = store.phoneScope ?: return false
        if (!choice.isVerifiedWakeTarget(phoneScope)) return false
        fun ownsTarget(): Boolean = profileReset() == genBefore && store.phoneScope == phoneScope && store.chat.value == choice
        if (!passesSyncGates() || !ownsTarget()) return false
        if (!claim(choice) || !passesSyncGates() || !ownsTarget()) return false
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

    /** The wake now being dispatched, or its capture, came from Always listen (or while charging). */
    internal var sustained = false
        private set

    /** That sustained wake was heard under Always listen (else under Always listen while charging). */
    private var underAlways = false

    /** The option a sustained wake was heard under still holds: Always listen, or charging on and plugged in. */
    internal fun sustainedOptionHolds(): Boolean =
        if (underAlways) store.alwaysWake.value else store.chargingWake.value && pluggedNow()

    private fun hasWakeAuthority(): Boolean = canRecord() &&
        (if (sustained) sustainedOptionHolds() else !deviceLocked()) && standbyArmed() && !busy() &&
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
 *
 * Sustained: with standby armed and [WatchStore.alwaysWake] on (or [WatchStore.chargingWake] on and the watch charging),
 * out of the app the watch listens all along on the same on-device recognizer, session after session with no pause
 * between, the screen on or off and the watch locked or not; what it heard starts through [sustainedCommand], and the
 * screen going off doesn't end that, but the mode ending does. Unplugged with only Always listen while charging on, it
 * goes back to the screen-on window, using what's left of one it stood in for.
 */
class WatchWake(
    private val context: Context,
    private val store: WatchStore,
    private val standby: WatchWakeStandbyKeeper,
    private val speaking: StateFlow<Boolean>,
    private val callActiveFlow: StateFlow<Boolean>,
    /**
     * May it start on the utterance just heard, in the chat selected as it was heard? One start per utterance across the
     * phone and the watch.
     */
    private val claimWake: suspend (WatchChatChoice) -> Boolean,
    /** Heard while hidden: verifies its target, then claims it (the last argument) and starts. */
    private val backgroundCommand: suspend (CoroutineScope, Int, suspend (WatchChatChoice) -> Boolean) -> Boolean,
    /** Heard in Always listen (or while charging): as [backgroundCommand], with the screen off or the watch locked. */
    private val sustainedCommand: suspend (CoroutineScope, Int, suspend (WatchChatChoice) -> Boolean) -> Boolean = backgroundCommand,
    /** The capture or call now out of the app was started by [sustainedCommand]. */
    private val captureIsSustained: () -> Boolean = { false },
    /** The option that capture was heard under still holds; null: whichever option ([sustainedMode]). */
    private val captureOptionHolds: (() -> Boolean)? = null,
    /** The claim this watch won is let go at the phone: what it started is over, or nothing [started]. */
    private val releaseClaim: (started: Boolean) -> Unit = {},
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
    private val backgroundRecognizer: WakeRecognizer = AndroidWakeRecognizer(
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
    private val chargingCheck: () -> Boolean = { defaultCharging(context) },
    /** The standby notification, with its Stop, is posted now (not swiped away or taken down meanwhile). */
    private val standbyPosted: () -> Boolean = { defaultStandbyPosted(context) },
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val charging = MutableStateFlow(false)
    private val visibleNow = MutableStateFlow(false)
    /**
     * Out of the app the on-device recognizer can't run here (none, not for the language), or keeps failing: it isn't
     * listening, whatever the mode, and the standby says so. Cleared once a session listens again.
     */
    private val backgroundUnavailable = MutableStateFlow(false)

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

    /**
     * The app's own start while it shows; the end of the request's quiet spell given, and the chat selected as the phrase
     * was heard (it starts only in that one). Its setup (true once it records or calls, false or cancelled when it
     * couldn't), or null when it didn't start. Null: the app isn't showing.
     */
    var inApp: ((endMs: Int, chat: WatchChatChoice) -> Deferred<Boolean>?)? = null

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
        claimWake = { chat -> app.link.claimWake(chat) },
        backgroundCommand = { commandScope, endMs, claim -> owner.owner.dispatch(commandScope, endMs, claim) },
        sustainedCommand = { commandScope, endMs, claim -> owner.owner.dispatch(commandScope, endMs, claim, sustained = true) },
        captureIsSustained = { owner.owner.sustained },
        captureOptionHolds = { owner.owner.sustainedOptionHolds() },
        releaseClaim = { started -> app.link.releaseWakeClaim(started) },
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
        owner.blocked = {
            !(if (owner.owner.sustained) sustainedAccessAllowed() else backgroundAccessAllowed()) || speaking.value || submittedBusy()
        }
        owner.plugged = { charging.value }
    }

    fun start() {
        standby.setStopHandler {
            store.setBackgroundWake(false)
            clearWindow()
            onStopBackgroundCapture()
        }
        standby.setLossHandler { if (windowIsBackground || backgroundBusy.value || pendingBackgroundCall()) clearWindow(revoke = true) }
        screenOn = interactiveCheck()
        charging.value = chargingCheck()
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
                    // The standby notification's channel or the app's notifications turned off: standby goes at once.
                    AudioManager.ACTION_MICROPHONE_MUTE_CHANGED, Intent.ACTION_USER_PRESENT,
                    NotificationManager.ACTION_NOTIFICATION_CHANNEL_BLOCK_STATE_CHANGED, NotificationManager.ACTION_APP_BLOCK_STATE_CHANGED,
                    -> checkRuntimePolicy()
                    Intent.ACTION_SCREEN_OFF -> {
                        screenOn = false
                        // Always listen (or while charging) listens with the screen off: what it started goes on.
                        clearWindow(revoke = !(sustainedMode() && captureIsSustained()))
                    }
                    Intent.ACTION_POWER_CONNECTED, Intent.ACTION_POWER_DISCONNECTED ->
                        charging.value = intent.action == Intent.ACTION_POWER_CONNECTED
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
                addAction(NotificationManager.ACTION_NOTIFICATION_CHANNEL_BLOCK_STATE_CHANGED)
                addAction(NotificationManager.ACTION_APP_BLOCK_STATE_CHANGED)
                addAction(Intent.ACTION_USER_PRESENT)
                addAction(Intent.ACTION_POWER_CONNECTED)
                addAction(Intent.ACTION_POWER_DISCONNECTED)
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
        // Always listen, or while charging: listening all along out of the app, the screen on or off. When that
        // ends (unplugged, say), what's left of a screen-on window it stood in for is used as ever.
        val mode = combine(store.alwaysWake, store.chargingWake, charging) { always, onCharger, plugged -> always || onCharger && plugged }
        scope.launch {
            val ready = combine(standby.armed, visibleNow, busy, store.backgroundWake, store.wake) { armed, shown, isBusy, bg, w ->
                armed && !shown && !isBusy && bg && w.enabled && WakePhrases.parse(w.phrases).isNotEmpty()
            }
            combine(mode, ready) { m, r -> m && r }.distinctUntilChanged().collectLatest { if (it) sustained() else startPendingWindow() }
        }
        // The option a sustained capture was heard under no longer holds (Always listen off, or unplugged under the
        // charging one): what it started and hasn't sent goes.
        scope.launch {
            combine(store.alwaysWake, store.chargingWake, charging) { _, _, _ -> }.collect {
                if (captureIsSustained() && !(captureOptionHolds ?: ::sustainedMode)() && (backgroundBusy.value || pendingBackgroundCall())) {
                    onStopBackgroundCapture()
                }
            }
        }
        // Said at once, not first at a window: out of the app, nothing on this watch to listen with.
        scope.launch {
            standby.armed.collect { armed ->
                if (armed && (backgroundRecognizer as? AndroidWakeRecognizer)?.unavailable() != null) backgroundUnavailable.value = true
            }
        }
        // The standby's notification says how it listens, or that it can't.
        scope.launch {
            combine(store.backgroundWake, mode, backgroundUnavailable) { bg, on, unavailable ->
                when {
                    !bg -> WatchStandbyWords.ScreenOn
                    unavailable -> WatchStandbyWords.CantListen
                    on -> WatchStandbyWords.Continuous
                    else -> WatchStandbyWords.ScreenOn
                }
            }.collect { standby.setWords(it) }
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
        visibleNow.value = true
        if (windowIsBackground || backgroundBusy.value || pendingBackgroundCall()) clearWindow(revoke = true)
        syncStandby()
        startPendingWindow()
    }

    /** Leaving the app ends its foreground window; standby (if already admitted) stays armed without opening a new window. */
    fun appHidden() {
        appVisible = false
        visibleNow.value = false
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
        !deviceLocked() && notificationsAllowed() && standbyPosted()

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
            windowIsBackground = false
            window = scope.launch {
                // Sustained listening out of the app may still be letting go of the microphone: it hands over first.
                withTimeoutOrNull(RELEASE_MS) { released() }
                val cooling = WAKE_PLAYBACK_COOLDOWN_MS - (now() - idleSince)
                if (cooling > 0) delay(cooling)
                listenForeground(until)
            }
        } else if (!sustainedMode() && mayListenBackground()) {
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

    private fun mayListenForeground(): Boolean = screenOn && interactiveCheck() && appVisible && !deviceLocked() && !busy.value &&
        !_listening.value && foregroundMic == null && assistOwner == null && allowed() &&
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
        // The chat selected as the phrase was heard: claimed for it, and started only in it.
        val chat = store.chat.value
        if (end == WakeWindowEnd.Matched && mayListenForeground() && claimWake(chat)) {
            val start = inApp?.takeIf { mayListenForeground() }
            val setup = start?.invoke(WakeEndSilence.clamp(store.wake.value.endSilenceMs), chat)
            startedOrReleased(setup != null, setup)
        }
    }

    /** The one background window, strictly on-device, up to [until]; heard and still allowed, claimed, then dispatched. */
    private suspend fun listenBackground(until: Long) {
        if (!mayListenBackground()) return
        val ms = (until - now()).takeIf { it > 0 } ?: return
        _listening.value = true
        val end = try {
            backgroundLoop.window(ms, onFailing = { backgroundUnavailable.value = true }, onSessionReady = { backgroundUnavailable.value = false })
        } finally {
            _listening.value = false
        }
        screenWindowUntil = null
        if (end == WakeWindowEnd.Unavailable) backgroundUnavailable.value = true
        if (end == WakeWindowEnd.Matched && mayListenBackground()) {
            val endMs = WakeEndSilence.clamp(store.wake.value.endSilenceMs)
            // Claimed once the target is verified, not before: a watch that can't start doesn't win the utterance.
            startedOrReleased(backgroundCommand(scope, endMs) { chat -> claimWake(chat) && mayListenBackground() })
        }
    }

    fun allowed(): Boolean = micPermissionCheck()

    /** Always listen, or Listen while charging and charging. */
    private fun sustainedMode(): Boolean = store.alwaysWake.value || store.chargingWake.value && charging.value

    /** Out of the app, the screen on or off, locked or not: what sustained listening needs of the platform. */
    private fun sustainedAccessAllowed(): Boolean = !appVisible && assistOwner == null && foregroundMic == null &&
        !appRecording.value && allowed() && micPrivacyAllowed() && notificationsAllowed() && standbyPosted()

    private fun mayListenSustained(): Boolean = sustainedAccessAllowed() && standby.armed.value && store.backgroundWake.value &&
        sustainedMode() && !busy.value && !_listening.value && !submittedBusy() && !speaking.value && !callBusyNow() &&
        store.wake.value.enabled && phrases().isNotEmpty()

    /**
     * Sustained listening: the on-device recognizer's sessions one after another with no pause between, until the phrase
     * is heard or a check stops it; a session that hangs is replaced ([AndroidWakeRecognizer]), one hearing speech is
     * never cut. Heard, it claims once its target is verified and starts; the busy watch stops this (listening pauses
     * while a heard phrase is checked), and it starts again once the watch is idle. No on-device recognizer, or one that
     * keeps failing: it says so, and tries again each [UNAVAILABLE_RETRY_MS] (or as the recognizer recovers).
     */
    private suspend fun sustained() {
        // One recognizer at a time: a screen-on window still open gives way, and what's left of it is kept for when this
        // ends (unplugged within it, say).
        if (windowIsBackground) {
            val until = screenWindowUntil
            clearWindow(revoke = false)
            screenWindowUntil = until
            screenWindowUsed = false
        }
        while (true) {
            val cooling = WAKE_PLAYBACK_COOLDOWN_MS - (now() - idleSince)
            if (cooling > 0) delay(cooling)
            if (!mayListenSustained()) {
                delay(SUSTAINED_RETRY_MS)
                continue
            }
            _listening.value = true
            val end = try {
                whileAllowed({ sustainedAccessAllowed() && sustainedMode() && !submittedBusy() && !speaking.value }) {
                    backgroundLoop.window(
                        Long.MAX_VALUE,
                        onFailing = { backgroundUnavailable.value = true },
                        onSessionReady = { backgroundUnavailable.value = false },
                    )
                }
            } finally {
                // The recognizer has let go by now.
                _listening.value = false
            }
            when (end) {
                // Never runs out.
                WakeWindowEnd.TimedOut -> Unit
                // Nothing to listen with (no on-device recognizer, or none for the language): said so, and tried
                // again now and then, so one installed meanwhile is taken up.
                WakeWindowEnd.Unavailable -> {
                    backgroundUnavailable.value = true
                    delay(UNAVAILABLE_RETRY_MS)
                }
                // Started, the watch is busy and this stops; it listens again once the watch is idle. Not started, it
                // listens again at once.
                WakeWindowEnd.Matched -> if (mayListenSustained()) {
                    val endMs = WakeEndSilence.clamp(store.wake.value.endSilenceMs)
                    startedOrReleased(sustainedCommand(scope, endMs) { chat -> claimWake(chat) && mayListenSustained() })
                }
                // Cut short by a check.
                null -> delay(SUSTAINED_RETRY_MS)
            }
        }
    }

    /**
     * A claim this watch won holds at the phone while what it started goes on (one voice at a time across the two): let
     * go once that's over (its [setup], capture, request, reply and any call), or at once if nothing started.
     */
    private fun startedOrReleased(started: Boolean, setup: Deferred<Boolean>? = null) {
        if (!started) return releaseClaim(false)
        scope.launch {
            // The app's start checks the profile before it records or calls, which can take a while; one that then
            // couldn't (or whose activity went meanwhile) started nothing.
            if (setup != null) {
                val began = try {
                    setup.await()
                } catch (e: CancellationException) {
                    ensureActive()
                    false
                }
                if (!began) return@launch releaseClaim(false)
            }
            val going = combine(backgroundBusy, speaking, appRecording, callActiveFlow) { a, b, c, d -> a || b || c || d }
            withTimeoutOrNull(RELEASE_MS) { going.first { it } }
            while (true) {
                going.first { !it }
                delay(CLAIM_SETTLE_MS)
                if (!going.first() && !submittedBusy() && !pendingBackgroundCall()) break
            }
            releaseClaim(true)
        }
    }

    /** Runs [block] while [check] holds, looked at every [AUTHORITY_CHECK_MS]; null when it was cut short. */
    private suspend fun <T> whileAllowed(check: () -> Boolean, block: suspend () -> T): T? = coroutineScope {
        val work = async { block() }
        val monitor = launch {
            while (true) {
                delay(AUTHORITY_CHECK_MS)
                if (!check()) {
                    work.cancel()
                    break
                }
            }
        }
        try {
            work.await()
        } catch (e: CancellationException) {
            if (!work.isCancelled || !isActive) throw e
            null
        } finally {
            monitor.cancel()
        }
    }

    private class WatchBackgroundCommandOwnerHolder(val callActive: StateFlow<Boolean>) {
        lateinit var owner: WatchBackgroundCommandOwner
        var blocked: () -> Boolean = { true }
        var plugged: () -> Boolean = { false }
    }

    companion object {
        private const val RELEASE_MS = 2_000L
        private const val AUTHORITY_CHECK_MS = 250L
        /** Sustained listening that couldn't listen just now looks again this soon. */
        private const val SUSTAINED_RETRY_MS = 1_000L
        /** What a won claim started is looked at again this often once it seems over, before the claim is let go. */
        private const val CLAIM_SETTLE_MS = 500L
        /** With no on-device recognizer to listen with, sustained listening tries again this often. */
        private const val UNAVAILABLE_RETRY_MS = 60_000L

        /** The standby notification is among this app's posted ones. */
        internal fun defaultStandbyPosted(context: Context): Boolean =
            context.getSystemService(NotificationManager::class.java)?.activeNotifications.orEmpty()
                .any { it.id == WatchWakeService.NOTIFICATION_ID }

        /** Plugged in, from the battery's last sticky broadcast. */
        internal fun defaultCharging(context: Context): Boolean {
            val battery = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            return (battery?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0) != 0
        }

        internal fun defaultNotificationsAllowed(context: Context): Boolean {
            if (!NotificationManagerCompat.from(context).areNotificationsEnabled()) return false
            // The standby notification's own channel turned off: standby would listen with no notification and no Stop.
            val channel = context.getSystemService(NotificationManager::class.java)?.getNotificationChannel(WatchWakeService.CHANNEL_ID)
            if (channel?.importance == NotificationManager.IMPORTANCE_NONE) return false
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
                pluggedNow = { holder.plugged() },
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
