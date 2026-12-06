package dev.hermeskotlin.android.wake

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.content.ContextCompat
import dev.hermeskotlin.android.notify.AppVisibility
import dev.hermeskotlin.core.settings.SettingsStore
import dev.hermeskotlin.core.wear.WatchRelay
import dev.hermeskotlin.ui.voice.PhoneWakeRunner
import dev.hermeskotlin.ui.voice.WakeTarget
import dev.hermeskotlin.ui.voice.VoiceMedia
import dev.hermeskotlin.wearlink.AndroidWakeRecognizer
import dev.hermeskotlin.wearlink.WakePhrases
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import java.util.UUID

/**
 * The phone's wake phrase on Android: the device's own recognizer and the screen's state, around
 * [PhoneWakeRunner], which decides when it listens (one short window as a chat comes on screen, with Settings › Phone
 * wake word on and the microphone already allowed) and what a phrase heard does (the chat in front,
 * [WakeTarget.wake]). It never listens out of the app and never asks for the microphone. Main thread.
 */
class PhoneWakeController(
    private val context: Context,
    private val settings: SettingsStore,
    private val visibility: AppVisibility,
    private val relay: WatchRelay,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val screenOn = MutableStateFlow(true)

    private fun korean(): Boolean = WakePhrases.korean(WakePhrases.parse(settings.settings.value?.wakePhrases.orEmpty()))

    private val runner = PhoneWakeRunner(
        recognizer = AndroidWakeRecognizer(context, korean = ::korean),
        settings = settings.settings,
        visible = visibility.visible,
        screenOn = screenOn,
        busy = VoiceMedia.busy,
        now = SystemClock::elapsedRealtime,
        allowed = ::allowed,
        chatInFront = { WakeTarget.canWake },
        // One utterance, one start: the phone's claim against the watch's.
        claim = { relay.wakeClaims.claim("phone-" + UUID.randomUUID()) },
        wake = WakeTarget::wake,
        busyNow = VoiceMedia::busyNow,
    )

    fun start() {
        screenOn.value = context.getSystemService(PowerManager::class.java)?.isInteractive != false
        ContextCompat.registerReceiver(context, object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                when (intent.action) {
                    Intent.ACTION_SCREEN_ON -> screenOn.value = true
                    Intent.ACTION_SCREEN_OFF -> screenOn.value = false
                }
            }
        }, IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
        }, ContextCompat.RECEIVER_NOT_EXPORTED)
        runner.start(scope)
    }

    private fun allowed(): Boolean = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
}
