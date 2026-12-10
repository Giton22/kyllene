package dev.hermeskotlin.android.wake

import android.Manifest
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
import dev.hermeskotlin.android.notify.AppVisibility
import dev.hermeskotlin.android.notify.ChatNotifications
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
    /** Whether [backgroundWake] could start now; asked before the phone claims the utterance. */
    private val backgroundReady: suspend () -> Boolean = { true },
    /** Heard in Always listen (or while charging) out of sight: as [backgroundWake], the phone may be locked. */
    private val sustainedWake: (endMs: Int) -> Boolean = backgroundWake,
    private val sustainedReady: suspend () -> Boolean = backgroundReady,
    /** A start [sustainedWake] made is still on its way to the voice (not up yet, and not given up). */
    private val sustainedStarting: () -> Boolean = { true },
    private val onStopBackgroundCapture: () -> Unit = {},
    /** The screen turned off: an unsent capture a screen-on window started goes; one from Always listen doesn't. */
    private val onScreenOffCapture: () -> Unit = onStopBackgroundCapture,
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
    private val chargingCheck: () -> Boolean = { pluggedIn(context) },
    /** Android's Battery Saver is on. */
    private val powerSaveCheck: () -> Boolean = { context.getSystemService(PowerManager::class.java)?.isPowerSaveMode == true },
    /** The standby notification, with its Stop, is posted now (not swiped away or taken down meanwhile). */
    private val standbyPosted: () -> Boolean = { defaultStandbyPosted(context) },
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val screenOn = MutableStateFlow(true)
    private val charging = MutableStateFlow(false)
    private val batterySaver = MutableStateFlow(false)
    private var receiver: BroadcastReceiver? = null

    /** Truthful standby state: true only after [PhoneWakeService] has entered microphone foreground admission. */
    val standbyArmed: StateFlow<Boolean> = standby.armed

    /** Out of view: strictly on-device. */
    private val backgroundRecognizer = recognizerFactory(true)

    private val runner = PhoneWakeRunner(
        recognizer = recognizerFactory(false),
        settings = settings.settings,
        visible = visibility.visible,
        screenOn = screenOn,
        busy = VoiceMedia.busy,
        now = now,
        // Never on a locked phone, in view or not.
        allowed = { micPermissionCheck() && !deviceLocked() },
        chatInFront = chatInFront,
        // One utterance, one start: the phone's claim against the watch's.
        claim = { relay.wakeClaims.claim(WatchRelay.PHONE_CLAIM_PREFIX + UUID.randomUUID()) },
        wake = foregroundWake,
        busyNow = VoiceMedia::busyNow,
        backgroundRecognizer = backgroundRecognizer,
        standbyArmed = standby.armed,
        backgroundWake = backgroundWake,
        backgroundAllowed = ::backgroundPolicyAllowed,
        backgroundReady = backgroundReady,
        charging = charging,
        batterySaver = batterySaver,
        // Always listen goes on with the screen off and the phone locked: its own checks leave those out.
        sustainedAllowed = { micPermissionCheck() && micPrivacyAllowed() && notificationsAllowed() && standbyPosted() },
        sustainedReady = sustainedReady,
        sustainedWake = sustainedWake,
        sustainedStarting = sustainedStarting,
        backgroundUnavailableNow = { (backgroundRecognizer as? AndroidWakeRecognizer)?.unavailable() != null },
    )

    fun start() {
        // A claim the phone won holds while its voice goes on: the watch doesn't start beside it.
        relay.phoneVoiceGoing = { VoiceMedia.busy.value || VoiceMedia.busyNow() }
        standby.setStopHandler {
            settings.update { it.copy(phoneWakeBackground = false) }
            onStopBackgroundCapture()
        }
        standby.setLossHandler {
            onStopBackgroundCapture()
        }
        screenOn.value = interactiveCheck()
        charging.value = chargingCheck()
        batterySaver.value = powerSaveCheck()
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
                    // The standby notification's channel or the app's notifications turned off: standby goes at once.
                    AudioManager.ACTION_MICROPHONE_MUTE_CHANGED, Intent.ACTION_USER_PRESENT,
                    NotificationManager.ACTION_NOTIFICATION_CHANNEL_BLOCK_STATE_CHANGED, NotificationManager.ACTION_APP_BLOCK_STATE_CHANGED ->
                        syncStandby(visibility.visible.value, settings.settings.value)
                    Intent.ACTION_SCREEN_OFF -> {
                        screenOn.value = false
                        // Screen turning off revokes pending/unsent background wake capture without affecting user Live/submitted turns,
                        // unless Always listen (or while charging) started it: that listens with the screen off.
                        onScreenOffCapture()
                    }
                    PowerManager.ACTION_POWER_SAVE_MODE_CHANGED -> batterySaver.value = powerSaveCheck()
                    Intent.ACTION_POWER_CONNECTED, Intent.ACTION_POWER_DISCONNECTED -> {
                        charging.value = intent.action == Intent.ACTION_POWER_CONNECTED
                        syncStandby(visibility.visible.value, settings.settings.value)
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
                    addAction(NotificationManager.ACTION_NOTIFICATION_CHANNEL_BLOCK_STATE_CHANGED)
                    addAction(NotificationManager.ACTION_APP_BLOCK_STATE_CHANGED)
                }
                addAction(Intent.ACTION_USER_PRESENT)
                addAction(Intent.ACTION_POWER_CONNECTED)
                addAction(Intent.ACTION_POWER_DISCONNECTED)
                addAction(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED)
            },
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        scope.launch {
            combine(visibility.visible, settings.settings) { shown, prefs -> shown to prefs }
                .collect { (shown, prefs) -> syncStandby(shown, prefs) }
        }
        // The standby's notification says how it listens: at screen-on, all along, in the standard standby's windows (Battery
        // Saver on, unplugged), or that it can't.
        scope.launch {
            combine(settings.settings, charging, batterySaver, runner.backgroundUnavailable) { prefs, plugged, saver, unavailable ->
                val background = prefs?.takeIf { it.phoneWakeBackground }
                when {
                    background == null -> StandbyWords.ScreenOn
                    unavailable -> StandbyWords.CantListen
                    background.phoneWakeAlways || background.phoneWakeCharging && plugged ->
                        if (!saver || plugged) StandbyWords.Continuous else StandbyWords.Windows
                    else -> StandbyWords.ScreenOn
                }
            }.collect { standby.setWords(it) }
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

    /** Out of view the microphone listens only while standby's notification and its Stop can be seen. */
    private fun backgroundPolicyAllowed(): Boolean =
        micPermissionCheck() && micPrivacyAllowed() && !deviceLocked() && notificationsAllowed() && standbyPosted()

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
        /** The standby notification is among this app's posted ones. */
        fun defaultStandbyPosted(context: Context): Boolean =
            context.getSystemService(NotificationManager::class.java)?.activeNotifications.orEmpty()
                .any { it.id == ChatNotifications.WAKE_STANDBY_ID }

        fun defaultNotificationsAllowed(context: Context): Boolean {
            if (!NotificationManagerCompat.from(context).areNotificationsEnabled()) return false
            // The standby notification's own channel turned off: standby would listen with no notification and no Stop.
            val channel = context.getSystemService(NotificationManager::class.java)?.getNotificationChannel(ChatNotifications.WAKE_STANDBY_CHANNEL)
            if (channel?.importance == NotificationManager.IMPORTANCE_NONE) return false
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                return ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
            }
            return true
        }
    }
}

/** Plugged in, from the battery's last sticky broadcast. */
internal fun pluggedIn(context: Context): Boolean {
    val battery = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
    return (battery?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0) != 0
}
