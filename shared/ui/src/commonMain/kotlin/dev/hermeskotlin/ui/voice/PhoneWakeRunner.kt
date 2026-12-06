package dev.hermeskotlin.ui.voice

import dev.hermeskotlin.core.settings.AppSettings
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
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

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
) {
    private fun phrases(): List<String> = WakePhrases.parse(settings.value?.wakePhrases.orEmpty())
    private val loop = WakeLoop(recognizer, ::phrases, now)
    private val backgroundLoop = WakeLoop(backgroundRecognizer, ::phrases, now)
    private var idleSince = now()

    private val allowedNow: Flow<Boolean> = combine(visible, screenOn, busy, settings) { shown, on, isBusy, s ->
        shown && on && !isBusy && s?.phoneWake == true && WakePhrases.parse(s.wakePhrases).isNotEmpty()
    }

    private val backgroundAllowedNow: Flow<Boolean> = combine(visible, screenOn, busy, settings, standbyArmed) { shown, on, isBusy, s, armed ->
        !shown && on && armed && !isBusy && s?.phoneWake == true && s.phoneWakeBackground &&
            WakePhrases.parse(s.wakePhrases).isNotEmpty()
    }

    fun start(scope: CoroutineScope) {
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
            var bgJob: Job? = null
            screenOn.collect { on ->
                val rising = !wasOn && on
                wasOn = on
                if (!on) {
                    bgJob?.cancel()
                    bgJob = null
                } else if (rising && !visible.value) {
                    bgJob?.cancel()
                    bgJob = launch { backgroundWindow() }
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

    private suspend fun backgroundWindow() {
        if (!mayListenBackground()) return
        val end = whileHolds(backgroundAllowedNow) {
            // Held from before the recognizer opens until it has let go, which the voice's own start waits for.
            VoiceMedia.wakeHolds(true)
            try {
                backgroundLoop.window(WAKE_SCREEN_WINDOW_MS)
            } finally {
                VoiceMedia.wakeHolds(false)
            }
        }
        // Checked again before anything starts: standby may have stopped, a voice started, or privacy/lock changed.
        if (end == WakeWindowEnd.Matched && mayListenBackground() && claim()) {
            backgroundWake(WakeEndSilence.clamp(settings.value?.wakeEndSilenceMs ?: WakeEndSilence.DEFAULT_MS))
        }
    }

    private companion object {
        const val SHOW_SETTLE_MS = 600L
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
