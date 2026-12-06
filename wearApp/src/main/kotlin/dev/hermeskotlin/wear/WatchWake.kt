package dev.hermeskotlin.wear

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.content.ContextCompat
import dev.hermeskotlin.wearlink.AndroidWakeRecognizer
import dev.hermeskotlin.wearlink.WAKE_PLAYBACK_COOLDOWN_MS
import dev.hermeskotlin.wearlink.WAKE_SCREEN_WINDOW_MS
import dev.hermeskotlin.wearlink.WakeEndSilence
import dev.hermeskotlin.wearlink.WakeLoop
import dev.hermeskotlin.wearlink.WakePhrases
import dev.hermeskotlin.wearlink.WakeWindowEnd
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The watch's wake phrase, in the app only.
 *
 * With it on and at least one phrase set (the phone's Settings › Watch wake word, sent in its status), one [WAKE_SCREEN_WINDOW_MS] window opens each
 * time the screen actually turns on with the app showing; showing the app again within that window uses what's left of
 * it, but never opens a new one. The watch's own recognizer listens (never this app's), only with the microphone already
 * allowed (the window never asks for it), and never while it records, talks in a call or plays a reply, nor within
 * [WAKE_PLAYBACK_COOLDOWN_MS] after. Nothing listens out of the app, with the screen off, or after the window.
 *
 * Heard: the recognizer has let go of the microphone ([released]), the phone is asked ([WatchLink.claimWake]) so the
 * phone and the watch never both start on one utterance, then the app starts as its mic does ([inApp]): a live call
 * with Talk live on and the gateway live, else one recorded request that ends on the wake setting's quiet spell. Main
 * thread.
 */
class WatchWake(private val context: Context, private val app: HeraldWatch) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val store get() = app.store
    private val link get() = app.link

    private val recognizer = AndroidWakeRecognizer(context) { WakePhrases.korean(phrases()) }
    private val loop = WakeLoop(recognizer, ::phrases, SystemClock::elapsedRealtime)
    private fun phrases(): List<String> = WakePhrases.parse(store.wake.value.phrases)

    private val _listening = MutableStateFlow(false)

    /** The recognizer holds the microphone now, from before it opens until it has let go. */
    val listening: StateFlow<Boolean> = _listening.asStateFlow()

    private var appVisible = false
    private var screenOn = false
    private val busy = MutableStateFlow(false)
    private var idleSince = SystemClock.elapsedRealtime()
    private var window: Job? = null
    private var screenWindowUntil: Long? = null
    private var screenWindowUsed = false

    /** The app's own start while it shows; the end of the request's quiet spell given. Null: the app isn't showing. */
    var inApp: ((endMs: Int) -> Unit)? = null

    /** The app's recording, which the activity reports. */
    val appRecording = MutableStateFlow(false)

    fun start() {
        screenOn = interactive()
        ContextCompat.registerReceiver(context, object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                when (intent.action) {
                    Intent.ACTION_SCREEN_ON -> {
                        if (screenOn || !interactive()) return
                        screenOn = true
                        screenWindowUntil = if (store.wake.value.enabled) SystemClock.elapsedRealtime() + WAKE_SCREEN_WINDOW_MS else null
                        screenWindowUsed = false
                        startPendingWindow()
                    }
                    Intent.ACTION_SCREEN_OFF -> {
                        screenOn = false
                        clearWindow()
                    }
                }
            }
        }, IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
        }, ContextCompat.RECEIVER_NOT_EXPORTED)
        // Busy: recording, a call, a reply playing.
        scope.launch {
            combine(link.call, app.speech.speaking, appRecording) { call, speaking, recording ->
                call?.active == true || speaking || recording
            }.distinctUntilChanged().collect { now ->
                busy.value = now
                if (now) window?.cancel() else idleSince = SystemClock.elapsedRealtime()
            }
        }
        // Turned off on the phone: whatever listens stops at once.
        scope.launch { store.wake.collect { if (!it.enabled || WakePhrases.parse(it.phrases).isEmpty()) clearWindow() } }
    }

    /** The activity is in sight: what's left of a window the screen just opened is used; none is made up. */
    fun appShown() {
        appVisible = true
        startPendingWindow()
    }

    /** Leaving the app ends its window. */
    fun appHidden() {
        appVisible = false
        window?.cancel()
    }

    /**
     * Waits until the recognizer has let go of the microphone, so the app's own recording or call never opens it while
     * the recognizer still has it. Bounded, should it never say so.
     */
    suspend fun released() {
        withTimeoutOrNull(RELEASE_MS) { _listening.first { !it } }
    }

    private fun interactive(): Boolean = context.getSystemService(PowerManager::class.java)?.isInteractive == true

    private fun clearWindow() {
        screenWindowUntil = null
        window?.cancel()
    }

    private fun startPendingWindow() {
        val until = screenWindowUntil ?: return
        if (!screenOn || SystemClock.elapsedRealtime() >= until) {
            screenWindowUntil = null
            return
        }
        if (screenWindowUsed || !appVisible || !store.wake.value.enabled || phrases().isEmpty()) return
        screenWindowUsed = true
        if (!mayListen()) return
        window = scope.launch {
            val cooling = WAKE_PLAYBACK_COOLDOWN_MS - (SystemClock.elapsedRealtime() - idleSince)
            if (cooling > 0) delay(cooling)
            listen(until)
        }
    }

    private fun mayListen(): Boolean = screenOn && interactive() && appVisible && !busy.value && allowed() &&
        store.wake.value.enabled && phrases().isNotEmpty()

    /** The one window, up to [until]; heard and still allowed, claimed, then started. */
    private suspend fun listen(until: Long) {
        if (!mayListen()) return
        val ms = (until - SystemClock.elapsedRealtime()).takeIf { it > 0 } ?: return
        _listening.value = true
        val end = try {
            loop.window(ms)
        } finally {
            // The recognizer has let go by now: cancelled, timed out or heard.
            _listening.value = false
        }
        screenWindowUntil = null
        if (end == WakeWindowEnd.Matched && mayListen() && link.claimWake() && mayListen()) {
            inApp?.invoke(WakeEndSilence.clamp(store.wake.value.endSilenceMs))
        }
    }

    fun allowed(): Boolean = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private companion object {
        const val RELEASE_MS = 2_000L
    }
}
