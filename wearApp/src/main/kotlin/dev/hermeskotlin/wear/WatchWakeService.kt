package dev.hermeskotlin.wear

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Implemented by the Wear [android.app.Application] that owns [WatchWakeStandbyKeeper]. */
interface WatchWakeStandbyOwner {
    val wakeStandby: WatchWakeStandbyKeeper
}

/**
 * Non-exported microphone foreground service for Watch Background wake phrase standby.
 *
 * Started only while the app has an eligible visible activity and the user has opted in. Records truthful standby
 * ([WatchWakeStandbyKeeper.armed]) only after [ServiceCompat.startForeground] with
 * [ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE] actually succeeds for the current correlated start token.
 * Legitimately queued starts that became obsolete before [onStartCommand] ran are drained with the platform-required
 * foreground promotion and immediately stopped without ever arming standby. Never restarts after force-stop or system
 * kill ([START_NOT_STICKY]). Stop disarms standby, while a retained Live call keeps this same service with its own End.
 */
class WatchWakeService : Service() {

    internal var foregroundAdmitter: ((Service, Int, Notification, Int) -> Unit)? = null
    private var admittedToken: Long? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val keeper = resolveKeeper()
        if (intent?.action == ACTION_STOP) {
            keeper?.onStopAction()
            if (keeper?.shouldKeepService != true) stopSelf()
            return START_NOT_STICKY
        }
        if (intent?.action == ACTION_DISMISSED) {
            // The standby notification was swiped away: with nothing to show it and its Stop, standby lets go.
            keeper?.release()
            if (keeper?.shouldKeepService != true) stopSelf()
            return START_NOT_STICKY
        }
        if (intent?.action == ACTION_END_CALL) {
            keeper?.endRetainedCall(intent.getStringExtra(EXTRA_CALL_ID))
            if (keeper?.shouldKeepService != true) stopSelf()
            return START_NOT_STICKY
        }
        if (intent == null || keeper == null) {
            stopSelf()
            return START_NOT_STICKY
        }
        val token = intent.getLongExtra(EXTRA_START_TOKEN, NO_TOKEN)
        val queued = keeper.consumeQueuedStart(token)
        if (!queued && (token <= 0L || keeper.shouldKeepService)) {
            // An invalid or duplicate delivery must not stop a newer admitted/pending instance.
            if (!keeper.shouldKeepService) stopSelf()
            return START_NOT_STICKY
        }
        try {
            keeper.createChannel()
            showForegroundNotification(keeper.retainedCallId.takeIf { !keeper.wantsStart(token) })
        } catch (e: Exception) {
            Log.w(TAG, "Couldn't arm background wake phrase standby", e)
            if (queued) keeper.onForegroundDenied(token)
            if (!keeper.shouldKeepService) stopSelf()
            return START_NOT_STICKY
        }
        if (queued && keeper.onForegroundAdmitted(token, ::showForegroundNotification)) admittedToken = token
        // Obsolete starts still satisfy the platform promotion contract, but cannot publish mic authority.
        if (!keeper.shouldKeepService) stopSelf()
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        val token = admittedToken
        admittedToken = null
        resolveKeeper()?.onServiceDestroyed(token)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun showForegroundNotification(callId: String?) {
        val action = if (callId == null) ACTION_STOP else ACTION_END_CALL
        val button = PendingIntent.getService(
            this, 0, Intent(this, WatchWakeService::class.java).setAction(action).apply {
                if (callId != null) {
                    data = android.net.Uri.fromParts("wake-call", callId, null)
                    putExtra(EXTRA_CALL_ID, callId)
                }
            }, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_call)
            .setContentTitle(getString(if (callId == null) R.string.wear_wake_standby_title else R.string.wear_call_hermes))
            .setContentText(
                getString(
                    when {
                        callId != null -> R.string.wear_talk_live_detail
                        else -> when (resolveKeeper()?.words ?: WatchStandbyWords.ScreenOn) {
                            WatchStandbyWords.ScreenOn -> R.string.wear_wake_standby_text
                            WatchStandbyWords.Continuous -> R.string.wear_wake_standby_text_sustained
                            WatchStandbyWords.CantListen -> R.string.wear_wake_standby_text_unavailable
                        }
                    },
                ),
            )
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setOngoing(true)
            .setAutoCancel(false)
            .setSilent(true)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .addAction(0, getString(if (callId == null) R.string.wear_stop else R.string.wear_end_call), button)
            .apply {
                if (callId == null) {
                    setDeleteIntent(
                        PendingIntent.getService(
                            this@WatchWakeService, 1, Intent(this@WatchWakeService, WatchWakeService::class.java).setAction(ACTION_DISMISSED),
                            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                        ),
                    )
                }
            }
            .build()
        promoteToForeground(notification)
    }

    private fun promoteToForeground(notification: Notification) {
        val type = ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        val override = foregroundAdmitter
        if (override != null) {
            override(this, NOTIFICATION_ID, notification, type)
        } else {
            ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, type)
        }
    }

    private fun resolveKeeper(): WatchWakeStandbyKeeper? =
        (applicationContext as? WatchWakeStandbyOwner)?.wakeStandby

    companion object {
        const val CHANNEL_ID = "wake_standby"
        const val NOTIFICATION_ID = 42
        const val ACTION_STOP = "dev.hermeskotlin.wear.wake.STOP"
        internal const val EXTRA_START_TOKEN = "dev.hermeskotlin.wear.wake.START_TOKEN"
        private const val ACTION_END_CALL = "dev.hermeskotlin.wear.wake.END_CALL"
        internal const val ACTION_DISMISSED = "dev.hermeskotlin.wear.wake.DISMISSED"
        private const val EXTRA_CALL_ID = "dev.hermeskotlin.wear.wake.CALL_ID"
        private const val NO_TOKEN = -1L
        private const val TAG = "WatchWakeService"
    }
}

/** How the watch's standby notification says it listens out of the app. */
enum class WatchStandbyWords {
    /** Background wake phrase only: briefly when the screen turns on. */
    ScreenOn,

    /** Always listen (or while charging): all along, the screen on or off. */
    Continuous,

    /** No on-device recognizer to listen with (or one that keeps failing): it isn't listening. */
    CantListen,
}

/**
 * Coordinates [WatchWakeService] admission and publishes truthful standby state ([armed]).
 *
 * [requestStart] is idempotent while a start is already pending or admitted. Every start carries a monotonic
 * correlation token so cancel/re-enable sequences and late callbacks cannot arm standby from an obsolete start or
 * clobber a newer start.
 */
class WatchWakeStandbyKeeper(
    private val context: Context,
    private val startServiceCall: (Context, Intent) -> Unit = { ctx, intent ->
        ContextCompat.startForegroundService(ctx, intent)
    },
    private val stopServiceCall: (Context, Intent) -> Unit = { ctx, intent ->
        ctx.stopService(intent)
    },
) {
    private val manager = NotificationManagerCompat.from(context)
    private val _armed = MutableStateFlow(false)

    /** True only while [WatchWakeService] is actively admitted as a microphone foreground service. */
    val armed: StateFlow<Boolean> = _armed.asStateFlow()

    private var nextToken = 0L
    private var activeToken = 0L
    private var pendingStartToken: Long? = null
    private var foregroundToken: Long? = null
    private val queuedTokens = mutableSetOf<Long>()
    private var wanted = false
    private var stopHandler: (() -> Unit)? = null
    private var lossHandler: (() -> Unit)? = null
    private var updateNotification: ((String?) -> Unit)? = null
    private var retainedCall: Pair<String, () -> Unit>? = null

    internal val retainedCallId: String? get() = retainedCall?.first

    /** What the standby notification says of how it listens. */
    internal var words = WatchStandbyWords.ScreenOn
        private set

    fun setWords(words: WatchStandbyWords) {
        if (this.words == words) return
        this.words = words
        // The admitted standby's own notification, said again in its new words. A call kept on after standby stopped has
        // its own notification, which stays as it is; while standby is still wanted, standby's is the one shown.
        if (_armed.value && (retainedCall == null || wanted)) runCatching { updateNotification?.invoke(null) }
    }
    internal val shouldKeepService: Boolean get() = queuedTokens.isNotEmpty() || foregroundToken != null
    internal fun wantsStart(token: Long): Boolean = wanted && activeToken == token

    /** Keeps the *already admitted* service for the exact call, independently of passive standby. */
    fun retainCall(id: String, endCall: () -> Unit): Boolean {
        if (foregroundToken == null || !_armed.value || retainedCall != null) return false
        retainedCall = id to endCall
        return true
    }

    fun releaseCall(id: String) {
        if (retainedCallId != id) return
        retainedCall = null
        // Standby still wanted: its notification says how it listens now (the mode may have changed during the call).
        if (wanted && _armed.value) runCatching { updateNotification?.invoke(null) }
        stopOrUpdateService()
    }

    internal fun endRetainedCall(id: String?) {
        retainedCall?.takeIf { it.first == id }?.second?.invoke()
    }

    private fun stopOrUpdateService() {
        if (foregroundToken == null) return
        val callId = retainedCallId
        if (wanted) return
        if (callId != null) {
            // Update the notification on the admitted instance; never request a new background FGS.
            runCatching { updateNotification?.invoke(callId) }.onFailure { Log.w("WatchWakeStandbyKeeper", "Call notification update refused", it) }
        } else {
            foregroundToken = null
            updateNotification = null
            if (queuedTokens.isEmpty()) stopServiceCall(context, Intent(context, WatchWakeService::class.java))
        }
    }

    init {
        createChannel()
    }

    /** Creates or renames the silent standby notification channel (called on locale changes too). */
    fun createChannel() {
        manager.createNotificationChannel(
            NotificationChannelCompat.Builder(WatchWakeService.CHANNEL_ID, NotificationManagerCompat.IMPORTANCE_LOW)
                .setName(context.getString(R.string.wear_channel_wake_standby_name))
                .setDescription(context.getString(R.string.wear_channel_wake_standby_description))
                .setShowBadge(false)
                .build(),
        )
    }

    /** Registers the owner callback invoked when the notification Stop action runs. */
    fun setStopHandler(onStop: () -> Unit) {
        stopHandler = onStop
    }

    /** Registers the owner callback invoked when an admitted standby is lost, revoked, or destroyed. */
    fun setLossHandler(onLost: () -> Unit) {
        lossHandler = onLost
    }

    /**
     * Requests starting [WatchWakeService] under normal foreground admission.
     * Idempotent while a start is already pending or admitted. Does NOT mark [armed] true until
     * [onForegroundAdmitted] succeeds for the active token.
     */
    fun requestStart(): Boolean {
        wanted = true
        if (foregroundToken != null) {
            if (!_armed.value) {
                try {
                    updateNotification?.invoke(null)
                } catch (e: Exception) {
                    wanted = false
                    return false
                }
                _armed.value = true
            }
            return true
        }
        if (pendingStartToken != null && pendingStartToken == activeToken) {
            return true
        }
        val token = ++nextToken
        activeToken = token
        pendingStartToken = token
        queuedTokens += token
        return try {
            startServiceCall(
                context,
                Intent(context, WatchWakeService::class.java).putExtra(WatchWakeService.EXTRA_START_TOKEN, token),
            )
            true
        } catch (e: Exception) {
            Log.w("WatchWakeStandbyKeeper", "Background wake standby start refused", e)
            queuedTokens -= token
            if (activeToken == token) {
                wanted = false
                pendingStartToken = null
                _armed.value = false
                lossHandler?.invoke()
            }
            false
        }
    }

    /** Disarms standby, invalidates any pending start token, and stops [WatchWakeService] promptly if running. */
    fun release() {
        val wasArmed = _armed.value || foregroundToken != null || pendingStartToken != null
        wanted = false
        activeToken = ++nextToken
        pendingStartToken = null
        _armed.value = false
        if (wasArmed) lossHandler?.invoke()
        stopOrUpdateService()
    }

    internal fun consumeQueuedStart(token: Long): Boolean = token > 0L && queuedTokens.remove(token)

    /**
     * Called by [WatchWakeService] after [ServiceCompat.startForeground] succeeds for [token].
     * Returns true only when [token] is still the active wanted start; obsolete starts never arm standby.
     */
    internal fun onForegroundAdmitted(token: Long, update: (String?) -> Unit): Boolean {
        if (pendingStartToken == token) pendingStartToken = null
        if (!wanted || token != activeToken) {
            if (foregroundToken == token) foregroundToken = null
            if (!wanted) _armed.value = false
            return false
        }
        foregroundToken = token
        updateNotification = update
        _armed.value = true
        return true
    }

    /** Called by [WatchWakeService] when foreground admission throws or cannot proceed for [token]. */
    internal fun onForegroundDenied(token: Long) {
        if (pendingStartToken == token) pendingStartToken = null
        if (token != activeToken) return
        wanted = false
        _armed.value = false
        lossHandler?.invoke()
        stopOrUpdateService()
    }

    /** Called by [WatchWakeService.onDestroy] for the token this service instance had admitted (if any). */
    internal fun onServiceDestroyed(admittedToken: Long?) {
        if (admittedToken == null) {
            // An obsolete/unadmitted service instance finishing must not clobber a newer pending or admitted start.
            return
        }
        if (foregroundToken == admittedToken) {
            foregroundToken = null
            updateNotification = null
            wanted = false
            val call = retainedCall
            retainedCall = null
            val wasArmed = _armed.value
            _armed.value = false
            if (wasArmed) lossHandler?.invoke()
            // Android removed the only microphone authority. Do not attempt a hidden replacement.
            call?.second?.invoke()
        }
    }

    /** Called by [WatchWakeService] on [WatchWakeService.ACTION_STOP]. */
    internal fun onStopAction() {
        wanted = false
        activeToken = ++nextToken
        pendingStartToken = null
        _armed.value = false
        stopHandler?.invoke()
        stopOrUpdateService()
    }
}
