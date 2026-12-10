package dev.hermeskotlin.ui.voice

import dev.hermeskotlin.core.settings.AppSettings
import dev.hermeskotlin.wearlink.PHONE_SUSTAINED_GAP_MS
import dev.hermeskotlin.wearlink.PHONE_SUSTAINED_WINDOW_MS
import dev.hermeskotlin.wearlink.WAKE_PLAYBACK_COOLDOWN_MS
import dev.hermeskotlin.wearlink.WAKE_SCREEN_WINDOW_MS
import dev.hermeskotlin.wearlink.WakeEndSilence
import dev.hermeskotlin.wearlink.WakeLoop
import dev.hermeskotlin.wearlink.WakePhrases
import dev.hermeskotlin.wearlink.WakeRecognizer
import dev.hermeskotlin.wearlink.WakeWindowEnd
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * When the phone's wake phrase listens, and what a phrase heard does. Platform-free: the app gives it the
 * recognizer, its state and what to do (PhoneWakeController on Android).
 *
 * One [WAKE_SCREEN_WINDOW_MS] window each time a chat can come on screen (the app shown, or the screen turned on while
 * it shows), only while the app shows, the screen is interactive, Settings › Phone wake phrase is on with at least one
 * phrase set, the microphone is already allowed (the window never asks for it) and every voice is idle ([busy] false).
 *
 * When Settings › Background wake phrase is also on and the platform's microphone standby service is actually armed
 * ([standbyArmed]), genuine non-interactive → interactive ([screenOn] false → true) edges while the app is out of sight
 * also open one bounded [WAKE_SCREEN_WINDOW_MS] window on [backgroundRecognizer] (strictly on-device on Android) and
 * dispatch to [backgroundWake] rather than requiring a screen ViewModel. Duplicate ON events, hidden entry, resume, or
 * setting churn never open a background window.
 *
 * The window runs only while its condition holds: the app going, a voice taking the microphone (a chat, the composer's
 * dictation, Read aloud), standby disarming, or the option turned off cancels it at once, and the recognizer lets go.
 * Heard, the recognizer has let go of the microphone before anything starts; the conditions are checked again, then
 * claimed ([claim]) so one utterance starts once across the phone and the watch. Never within
 * [WAKE_PLAYBACK_COOLDOWN_MS] of a voice going idle.
 *
 * Sustained: with standby armed and Settings › Always listen on (or Always listen while charging on and [charging]),
 * out of sight the phone listens continuously, the screen on or off and the phone locked or not, on
 * [backgroundRecognizer], session after session with no pause between ([continuously]). With [batterySaver] on and the
 * phone unplugged it keeps to the standard standby instead: windows of [PHONE_SUSTAINED_WINDOW_MS] with
 * [PHONE_SUSTAINED_GAP_MS] between, the screen turning on cutting a pause short; not continuous, a phrase said in a
 * pause isn't heard ([sustained]). Its checks are [sustainedAllowed] (no screen or lock condition), what it heard starts
 * through [sustainedWake]. Unplugged with only Always listen while charging on, it goes back to the screen-on window,
 * using what's left of one it stood in for. Out of sight with no on-device recognizer, or one that keeps failing,
 * [backgroundUnavailable] says it isn't listening.
 */
class PhoneWakeRunner(
    recognizer: WakeRecognizer,
    private val settings: StateFlow<AppSettings?>,
    private val visible: StateFlow<Boolean>,
    private val screenOn: StateFlow<Boolean>,
    private val busy: StateFlow<Boolean>,
    private val now: () -> Long,
    /** The microphone is allowed already. */
    private val allowed: () -> Boolean,
    /** A chat is in front to take the wake phrase ([WakeTarget.canWake]). */
    private val chatInFront: () -> Boolean,
    private val claim: () -> Boolean,
    /** Heard: the chat in front starts ([WakeTarget.wake]); false if it didn't take it. */
    private val wake: (endMs: Int) -> Boolean,
    /** Whether a voice has the microphone right now ([VoiceMedia.busyNow]), for the check just before a start. */
    private val busyNow: () -> Boolean = { busy.value },
    /** Recognizer for hidden background windows; strictly on-device on Android. */
    backgroundRecognizer: WakeRecognizer = recognizer,
    /** True only after the platform microphone foreground service has actually been admitted. */
    private val standbyArmed: StateFlow<Boolean> = MutableStateFlow(false),
    /** Heard while hidden: dispatches through the app/service-scoped voice owner without opening UI. */
    private val backgroundWake: (endMs: Int) -> Boolean = { false },
    /** Extra platform privacy/lock/permission guard for hidden background wake. */
    private val backgroundAllowed: () -> Boolean = { true },
    /** Whether [backgroundWake] could start now (a verified chat to take it, signed in and attached): asked before the
     * claim, so a phone that can't start doesn't take the utterance from the watch. */
    private val backgroundReady: suspend () -> Boolean = { true },
    /** The phone is charging, for Listen while charging. */
    private val charging: StateFlow<Boolean> = MutableStateFlow(false),
    /** The platform's checks for sustained listening: microphone allowed and not muted, the standby notification seen. */
    private val sustainedAllowed: () -> Boolean = backgroundAllowed,
    /** As [backgroundReady], for a start from sustained listening (the phone may be locked then). */
    private val sustainedReady: suspend () -> Boolean = backgroundReady,
    /** Heard in sustained listening: as [backgroundWake], the phone may be locked and its screen off. */
    private val sustainedWake: (endMs: Int) -> Boolean = backgroundWake,
    /** A start [sustainedWake] made is still on its way to the voice: false once that voice is up or it came to nothing. */
    private val sustainedStarting: () -> Boolean = { true },
    /** Android's Battery Saver is on: unplugged, sustained listening keeps to the standard standby's windows. */
    private val batterySaver: StateFlow<Boolean> = MutableStateFlow(false),
    /** Out of sight there's no recognizer to listen with, as far as can be told before trying (none on the device). */
    private val backgroundUnavailableNow: () -> Boolean = { false },
) {
    private fun phrases(): List<String> = WakePhrases.parse(settings.value?.wakePhrases.orEmpty())
    private val loop = WakeLoop(recognizer, ::phrases, now)
    private val backgroundLoop = WakeLoop(backgroundRecognizer, ::phrases, now)
    private var idleSince = now()
    /** The out-of-sight window a screen-on edge opened, if one runs. */
    private var edgeJob: Job? = null
    /** The last screen-on edge out of sight, while the screen stays on; [edgeUsed] once a window has listened for it. */
    private var edgeAt: Long? = null
    private var edgeUsed = false
    /** Sustained listening's next window opens no earlier than this, the pause after the last, unless the screen turns on. */
    private var sustainedPauseUntil = 0L
    /** The last time the screen turned on, in sight or not: a pause it came after is over. */
    private var screenOnAt = Long.MIN_VALUE

    private val _backgroundUnavailable = MutableStateFlow(false)

    /**
     * Out of sight the on-device recognizer can't run here (none, not for the language), or keeps failing: it isn't
     * listening, whatever the mode. Cleared once a session listens again.
     */
    val backgroundUnavailable: StateFlow<Boolean> = _backgroundUnavailable.asStateFlow()

    /** Sustained listening is continuous, not the standard standby's windows: unless Battery Saver is on and it's unplugged. */
    private val continuous: Flow<Boolean> = combine(batterySaver, charging) { saver, plugged -> !saver || plugged }

    private val allowedNow: Flow<Boolean> = combine(visible, screenOn, busy, settings) { shown, on, isBusy, s ->
        shown && on && !isBusy && s?.phoneWake == true && WakePhrases.parse(s.wakePhrases).isNotEmpty()
    }

    private val backgroundAllowedNow: Flow<Boolean> = combine(visible, screenOn, busy, settings, standbyArmed) { shown, on, isBusy, s, armed ->
        !shown && on && armed && !isBusy && s?.phoneWake == true && s.phoneWakeBackground &&
            WakePhrases.parse(s.wakePhrases).isNotEmpty()
    }

    /** Always listen, or Listen while charging and charging: the standby's mode, whatever the screen does. */
    private fun sustainedMode(s: AppSettings?, plugged: Boolean): Boolean =
        s != null && s.phoneWake && s.phoneWakeBackground && (s.phoneWakeAlways || s.phoneWakeCharging && plugged)

    private val sustainedNow: Flow<Boolean> = combine(visible, busy, settings, standbyArmed, charging) { shown, isBusy, s, armed, plugged ->
        !shown && armed && !isBusy && sustainedMode(s, plugged) && WakePhrases.parse(s?.wakePhrases.orEmpty()).isNotEmpty()
    }

    fun start(scope: CoroutineScope) {
        // Said at once, not first at a window: out of sight, nothing on this device to listen with.
        scope.launch { standbyArmed.collect { armed -> if (armed && backgroundUnavailableNow()) cantListen() } }
        scope.launch { busy.collect { if (!it) idleSince = now() } }
        // A window each time a chat could come on screen.
        scope.launch {
            combine(visible, screenOn) { shown, on -> shown && on }.distinctUntilChanged().filter { it }.collectLatest {
                // The chat screen binds itself a moment after the activity starts.
                delay(SHOW_SETTLE_MS)
                window()
            }
        }
        // Hidden background wake: only genuine non-interactive -> interactive screen edges while out of sight.
        scope.launch {
            var wasOn = screenOn.value
            screenOn.collect { on ->
                val rising = !wasOn && on
                wasOn = on
                if (rising) screenOnAt = now()
                if (!on) {
                    edgeJob?.cancel()
                    edgeJob = null
                    edgeAt = null
                } else if (rising && !visible.value) {
                    edgeAt = now()
                    edgeUsed = false
                    // In sustained listening the edge is its own: it ends a pause rather than opening a second window.
                    if (!sustainedMode(settings.value, charging.value)) {
                        edgeUsed = true
                        edgeJob?.cancel()
                        edgeJob = launch { backgroundWindow() }
                    }
                }
            }
        }
        // Always listen, or while charging: out of sight, the screen on or off, continuously, or in the standard standby's
        // windows with Battery Saver on and unplugged. When that ends (unplugged, say), what's left of a screen-on window
        // it stood in for is used as ever.
        scope.launch {
            combine(sustainedNow, continuous) { on, all -> if (on) all else null }.distinctUntilChanged().collectLatest { mode ->
                when (mode) {
                    true -> continuously()
                    false -> sustained()
                    null -> restOfScreenOnWindow()
                }
            }
        }
    }

    private fun mayListen(): Boolean = visible.value && screenOn.value && !busy.value && !busyNow() &&
        settings.value?.phoneWake == true && phrases().isNotEmpty() && chatInFront() && allowed() && cooled()

    private fun mayListenBackground(): Boolean = !visible.value && screenOn.value && standbyArmed.value &&
        !busy.value && !busyNow() && settings.value?.phoneWake == true &&
        settings.value?.phoneWakeBackground == true && phrases().isNotEmpty() &&
        allowed() && backgroundAllowed() && cooled()

    private fun mayListenSustained(): Boolean = !visible.value && standbyArmed.value && !busy.value && !busyNow() &&
        sustainedMode(settings.value, charging.value) && phrases().isNotEmpty() && sustainedAllowed() && cooled()

    private fun cooled(): Boolean = now() - idleSince >= WAKE_PLAYBACK_COOLDOWN_MS

    private suspend fun window() {
        if (!mayListen()) return
        val end = whileHolds(allowedNow) {
            // Held from before the recognizer opens until it has let go, which the voice's own start waits for.
            VoiceMedia.wakeHolds(true)
            try {
                loop.window(WAKE_SCREEN_WINDOW_MS)
            } finally {
                VoiceMedia.wakeHolds(false)
            }
        }
        // Checked again before anything starts: the chat may have taken the microphone, or the app gone, meanwhile.
        if (end == WakeWindowEnd.Matched && mayListen() && claim()) {
            wake(WakeEndSilence.clamp(settings.value?.wakeEndSilenceMs ?: WakeEndSilence.DEFAULT_MS))
        }
    }

    /** The platform's own checks (the standby notification seen, unlocked, microphone allowed), asked again and again. */
    private fun backgroundPolicy(): Flow<Boolean> = flow {
        while (true) {
            emit(backgroundAllowed())
            delay(POLICY_CHECK_MS)
        }
    }

    /** What's left of the last screen-on edge's window, if sustained listening stood in for it and has ended. */
    private suspend fun restOfScreenOnWindow() {
        val at = edgeAt ?: return
        val left = at + WAKE_SCREEN_WINDOW_MS - now()
        if (edgeUsed || left <= 0 || sustainedMode(settings.value, charging.value) || !mayListenBackground()) return
        edgeUsed = true
        try {
            backgroundWindow(left)
        } catch (e: CancellationException) {
            // Cut short again (plugged in once more, say): what's left is still the edge's.
            edgeUsed = false
            throw e
        }
    }

    private suspend fun backgroundWindow(windowMs: Long = WAKE_SCREEN_WINDOW_MS) {
        if (!mayListenBackground()) return
        // Out of view the window holds only while standby can be seen and stopped, checked throughout, not only at its start.
        val end = whileHolds(combine(backgroundAllowedNow, backgroundPolicy()) { now, policy -> now && policy }) {
            // Held from before the recognizer opens until it has let go, which the voice's own start waits for.
            VoiceMedia.wakeHolds(true)
            try {
                backgroundLoop.window(windowMs, onFailing = ::cantListen, onSessionReady = ::listens)
            } finally {
                VoiceMedia.wakeHolds(false)
            }
        }
        if (end == WakeWindowEnd.Unavailable) cantListen()
        // Checked again before anything starts: standby may have stopped, a voice started, or privacy/lock changed.
        if (end == WakeWindowEnd.Matched && mayListenBackground() && backgroundReady() && claim()) {
            backgroundWake(WakeEndSilence.clamp(settings.value?.wakeEndSilenceMs ?: WakeEndSilence.DEFAULT_MS))
        }
    }

    /**
     * The standard standby, for sustained listening with Battery Saver on and the phone unplugged: a window, then a pause
     * (cut short by the screen turning on), over and over, until its mode or a check stops it. The pause after a window
     * holds whatever comes between (the app in view, a voice), so windows are never closer than [PHONE_SUSTAINED_GAP_MS]
     * apart but for the screen turning on.
     */
    private suspend fun sustained() {
        giveWayToSustained()
        while (true) {
            val cooling = WAKE_PLAYBACK_COOLDOWN_MS - (now() - idleSince)
            if (cooling > 0) delay(cooling)
            // The screen turned on since the pause began (even with the app in view meanwhile): it's over.
            if (screenOnAt > sustainedPauseUntil - PHONE_SUSTAINED_GAP_MS) sustainedPauseUntil = 0
            val pause = sustainedPauseUntil - now()
            if (pause > 0) {
                // The pause, cut short when the screen turns on: what the screen-on window hears is heard in this mode too.
                val wasOn = screenOn.value
                withTimeoutOrNull(pause) {
                    if (wasOn) screenOn.first { !it }
                    screenOn.first { it }
                }
                sustainedPauseUntil = 0
                continue
            }
            if (mayListenSustained()) {
                val policy = policyChecks(sustainedAllowed)
                val end = try {
                    whileHolds(combine(sustainedNow, policy) { now, ok -> now && ok }) {
                        VoiceMedia.wakeHolds(true)
                        try {
                            backgroundLoop.window(PHONE_SUSTAINED_WINDOW_MS, onFailing = ::cantListen, onSessionReady = ::listens)
                        } finally {
                            VoiceMedia.wakeHolds(false)
                        }
                    }
                } finally {
                    // However the window ended, the next waits out the pause.
                    sustainedPauseUntil = now() + PHONE_SUSTAINED_GAP_MS
                }
                // No on-device recognizer here: the standby says so, and it's tried again after the pause, so one
                // installed meanwhile is taken up.
                if (end == WakeWindowEnd.Unavailable) cantListen()
                // Started, the voice is busy and this stops; it listens again once the voice is idle and the pause is over.
                if (end == WakeWindowEnd.Matched && mayListenSustained() && sustainedReady() && claim()) {
                    sustainedWake(WakeEndSilence.clamp(settings.value?.wakeEndSilenceMs ?: WakeEndSilence.DEFAULT_MS))
                }
            } else {
                sustainedPauseUntil = now() + PHONE_SUSTAINED_GAP_MS
            }
        }
    }

    /**
     * Continuous listening, for Always listen (or while charging) unless Battery Saver holds it to [sustained]'s
     * windows: the on-device recognizer's sessions one after another with no pause between, until the phrase is heard
     * or a check stops it. Heard, it claims and starts; the busy voice stops this, and it starts again once idle. A
     * session that hangs is replaced ([WakeRecognizer]); with no recognizer to listen with it says so and tries again
     * each [UNAVAILABLE_RETRY_MS].
     */
    private suspend fun continuously() {
        giveWayToSustained()
        while (true) {
            val cooling = WAKE_PLAYBACK_COOLDOWN_MS - (now() - idleSince)
            if (cooling > 0) delay(cooling)
            if (!mayListenSustained()) {
                delay(SUSTAINED_RETRY_MS)
                continue
            }
            val end = whileHolds(combine(sustainedNow, policyChecks(sustainedAllowed)) { now, ok -> now && ok }) {
                VoiceMedia.wakeHolds(true)
                try {
                    backgroundLoop.window(Long.MAX_VALUE, onFailing = ::cantListen, onSessionReady = ::listens)
                } finally {
                    VoiceMedia.wakeHolds(false)
                }
            }
            when (end) {
                WakeWindowEnd.Unavailable -> {
                    cantListen()
                    delay(UNAVAILABLE_RETRY_MS)
                }
                // Started, the voice is busy and this stops; it listens again once the voice is idle. Not started (refused,
                // or it couldn't), it listens again at once.
                WakeWindowEnd.Matched -> if (mayListenSustained() && sustainedReady() && claim()) {
                    // Taken: the voice it starts gets the microphone first (this stops once it's busy). One that comes to
                    // nothing on its way (no stored login, say) leaves it listening again at once.
                    if (sustainedWake(WakeEndSilence.clamp(settings.value?.wakeEndSilenceMs ?: WakeEndSilence.DEFAULT_MS))) {
                        withTimeoutOrNull(START_GRACE_MS) {
                            while (!busy.value && !busyNow() && sustainedStarting()) delay(START_CHECK_MS)
                        }
                    }
                }
                // Cut short by a check; never runs out.
                else -> delay(SUSTAINED_RETRY_MS)
            }
        }
    }

    /** One recognizer at a time: a screen-on window still open gives way, and what's left of it is kept for later. */
    private fun giveWayToSustained() {
        if (edgeJob?.isActive == true) edgeUsed = false
        edgeJob?.cancel()
        edgeJob = null
    }

    private fun cantListen() {
        _backgroundUnavailable.value = true
    }

    private fun listens() {
        _backgroundUnavailable.value = false
    }

    /** [check], asked again and again. */
    private fun policyChecks(check: () -> Boolean): Flow<Boolean> = flow {
        while (true) {
            emit(check())
            delay(POLICY_CHECK_MS)
        }
    }

    private companion object {
        const val SHOW_SETTLE_MS = 600L
        const val POLICY_CHECK_MS = 250L
        /** Continuous listening that couldn't listen just now looks again this soon. */
        const val SUSTAINED_RETRY_MS = 1_000L
        /** With no on-device recognizer to listen with, sustained listening tries again this often. */
        const val UNAVAILABLE_RETRY_MS = 60_000L
        /** A start just made is given this long to take the microphone before continuous listening opens again. */
        const val START_GRACE_MS = 2_000L
        /** How often a start on its way is looked at, within [START_GRACE_MS]. */
        const val START_CHECK_MS = 50L
    }
}

/**
 * Runs [block] while [condition] holds, cancelling it the moment it stops holding; null when it was cut short. The
 * condition is read as it is now first: already false, [block] doesn't run.
 */
internal suspend fun <T> whileHolds(condition: Flow<Boolean>, block: suspend () -> T): T? = coroutineScope {
    if (!condition.first()) return@coroutineScope null
    var stopped = false
    val work = async { block() }
    val watcher = launch {
        condition.first { !it }
        stopped = true
        work.cancel()
    }
    try {
        work.await()
    } catch (e: CancellationException) {
        if (!stopped || !isActive) throw e
        null
    } finally {
        watcher.cancel()
    }
}
