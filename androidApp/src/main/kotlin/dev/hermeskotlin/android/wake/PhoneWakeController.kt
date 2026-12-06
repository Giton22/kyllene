package dev.hermeskotlin.android.wake

import android.Manifest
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
import dev.hermeskotlin.android.notify.AppVisibility
import dev.hermeskotlin.core.settings.AppSettings
import dev.hermeskotlin.core.settings.SettingsStore
import dev.hermeskotlin.core.wear.WatchRelay
import dev.hermeskotlin.ui.voice.PhoneWakeRunner
import dev.hermeskotlin.ui.voice.VoiceMedia
import dev.hermeskotlin.ui.voice.WakeTarget
import dev.hermeskotlin.wearlink.AndroidWakeRecognizer
import dev.hermeskotlin.wearlink.WakePhrases
import dev.hermeskotlin.wearlink.WakeRecognizer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import java.util.UUID

/**
 * The phone's wake phrase on Android: coordinates foreground wake windows (when a chat is in front) and optional
 * background wake standby (when Settings › Background wake phrase is on and [PhoneWakeService] is genuinely admitted).
 *
 * Background standby starts its microphone foreground service ONLY while the app has an eligible visible activity and
 * all policy/permission/privacy/notification checks pass — never on boot, background broadcasts, or force-stop restart.
 * Hidden windows strictly use an on-device recognizer (`onDeviceOnly = true`) on genuine non-interactive → interactive
 * screen edges and dispatch through the app/service-scoped [backgroundWake] owner without requiring a running Activity.
 */
class PhoneWakeController(
    private val context: Context,
    private val settings: SettingsStore,
    private val visibility: AppVisibility,
    private val relay: WatchRelay,
    private val standby: PhoneWakeStandbyKeeper = PhoneWakeStandbyKeeper(context),
    private val backgroundWake: (endMs: Int) -> Boolean = { false },
    private val onStopBackgroundCapture: () -> Unit = {},
    private val recognizerFactory: (onDeviceOnly: Boolean) -> WakeRecognizer = { onDeviceOnly ->
        AndroidWakeRecognizer(
            context = context,
            onDeviceOnly = onDeviceOnly,
            korean = { WakePhrases.korean(WakePhrases.parse(settings.settings.value?.wakePhrases.orEmpty())) },
        )
    },
    private val now: () -> Long = SystemClock::elapsedRealtime,
    private val interactiveCheck: () -> Boolean = {
        context.getSystemService(PowerManager::class.java)?.isInteractive != false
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
    private val chatInFront: () -> Boolean = { WakeTarget.canWake },
    private val foregroundWake: (endMs: Int) -> Boolean = WakeTarget::wake,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val screenOn = MutableStateFlow(true)
    private var receiver: BroadcastReceiver? = null

    /** Truthful standby state: true only after [PhoneWakeService] has entered microphone foreground admission. */
    val standbyArmed: StateFlow<Boolean> = standby.armed

    private val runner = PhoneWakeRunner(
        recognizer = recognizerFactory(false),
        settings = settings.settings,
        visible = visibility.visible,
        screenOn = screenOn,
        busy = VoiceMedia.busy,
        now = now,
        allowed = micPermissionCheck,
        chatInFront = chatInFront,
        // One utterance, one start: the phone's claim against the watch's.
        claim = { relay.wakeClaims.claim("phone-" + UUID.randomUUID()) },
        wake = foregroundWake,
        busyNow = VoiceMedia::busyNow,
        backgroundRecognizer = recognizerFactory(true),
        standbyArmed = standby.armed,
        backgroundWake = backgroundWake,
        backgroundAllowed = ::backgroundPolicyAllowed,
    )

    fun start() {
        standby.setStopHandler {
            settings.update { it.copy(phoneWakeBackground = false) }
            onStopBackgroundCapture()
        }
        standby.setLossHandler {
            onStopBackgroundCapture()
        }
        screenOn.value = interactiveCheck()
        val screenReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                when (intent.action) {
                    Intent.ACTION_SCREEN_ON -> {
                        // Re-check runtime permission/privacy/notification gates on every wake edge.
                        syncStandby(visibility.visible.value, settings.settings.value)
                        if (!screenOn.value && interactiveCheck()) {
                            screenOn.value = true
                        }
                    }
                    AudioManager.ACTION_MICROPHONE_MUTE_CHANGED, Intent.ACTION_USER_PRESENT ->
                        syncStandby(visibility.visible.value, settings.settings.value)
                    Intent.ACTION_SCREEN_OFF -> {
                        screenOn.value = false
                        // Screen turning off revokes pending/unsent background wake capture without affecting user Live/submitted turns.
                        onStopBackgroundCapture()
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
                // The mute broadcast exists from API 28. On 26/27 the screen-on and user-present edges still
                // re-check isMicrophoneMute (API 1), so standby stays fail-closed there.
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    addAction(AudioManager.ACTION_MICROPHONE_MUTE_CHANGED)
                }
                addAction(Intent.ACTION_USER_PRESENT)
            },
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        scope.launch {
            combine(visibility.visible, settings.settings) { shown, prefs -> shown to prefs }
                .collect { (shown, prefs) -> syncStandby(shown, prefs) }
        }
        runner.start(scope)
    }

    /** Unregisters receivers, releases standby, and cancels background coroutines (for teardown/tests). */
    fun stop() {
        receiver?.let { runCatching { context.unregisterReceiver(it) } }
        receiver = null
        standby.release()
        scope.cancel()
    }

    private fun backgroundPolicyAllowed(): Boolean =
        micPermissionCheck() && micPrivacyAllowed() && !deviceLocked() && notificationsAllowed()

    private fun syncStandby(shown: Boolean, prefs: AppSettings?) {
        val eligibleConfig = prefs?.phoneWake == true &&
            prefs.phoneWakeBackground &&
            WakePhrases.parse(prefs.wakePhrases).isNotEmpty()
        val policyOk = eligibleConfig && micPermissionCheck() && micPrivacyAllowed() && notificationsAllowed()
        if (!policyOk) {
            standby.release()
            return
        }
        // Start microphone FGS ONLY while the user has a visible eligible app activity.
        if (shown && !standby.armed.value) {
            standby.requestStart()
        }
    }

    private companion object {
        fun defaultNotificationsAllowed(context: Context): Boolean {
            if (!NotificationManagerCompat.from(context).areNotificationsEnabled()) return false
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                return ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
            }
            return true
        }
    }
}
