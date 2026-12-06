package dev.hermeskotlin.wear

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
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

/**
 * Non-exported microphone foreground service for Watch Background wake phrase standby.
 *
 * Started only while the Watch app has an eligible visible activity and the user opted in locally. Publishes
 * truthful standby ([WatchWakeStandbyKeeper.armed]) only after [ServiceCompat.startForeground] with
 * [ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE] actually succeeds. Never restarts after force-stop or system kill
 * ([START_NOT_STICKY]). Its ongoing notification offers a Stop action ([ACTION_STOP]) that turns off Watch background
 * standby persistently and stops this service promptly.
 */
class WatchWakeService : Service() {

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val keeper = resolveKeeper()
        if (intent?.action == ACTION_STOP) {
            keeper?.onStopAction()
            stopSelf()
            return START_NOT_STICKY
        }
        if (intent == null || keeper == null) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (!keeper.isWanted && !keeper.consumePendingStart()) {
            stopSelf()
            return START_NOT_STICKY
        }
        keeper.createChannel()
        val stopIntent = PendingIntent.getService(
            this,
            0,
            Intent(this, WatchWakeService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val notification = buildNotification(stopIntent)
        try {
            promoteToForeground(notification)
        } catch (e: Exception) {
            Log.w(TAG, "Couldn't arm watch background wake phrase standby", e)
            keeper.onForegroundDenied()
            stopSelf()
            return START_NOT_STICKY
        }
        if (!keeper.onForegroundAdmitted()) {
            stopSelf()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        resolveKeeper()?.onServiceDestroyed()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun buildNotification(stopIntent: PendingIntent): Notification =
        NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_call)
            .setContentTitle(getString(R.string.wear_wake_standby_title))
            .setContentText(getString(R.string.wear_wake_standby_text))
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setOngoing(true)
            .setAutoCancel(false)
            .setSilent(true)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .addAction(0, getString(R.string.wear_stop), stopIntent)
            .build()

    private fun promoteToForeground(notification: Notification) {
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        } else {
            0
        }
        val override = foregroundAdmitter
        if (override != null) {
            override(this, NOTIFICATION_ID, notification, type)
        } else {
            ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, type)
        }
    }

    private fun resolveKeeper(): WatchWakeStandbyKeeper? =
        testKeeper ?: (applicationContext as? HeraldWatch)?.wakeStandby

    companion object {
        const val ACTION_STOP = "dev.hermeskotlin.wear.wake.STOP"
        const val CHANNEL_ID = "wake_standby"
        const val NOTIFICATION_ID = 42
        private const val TAG = "WatchWakeService"

        internal var testKeeper: WatchWakeStandbyKeeper? = null
        internal var foregroundAdmitter: ((Service, Int, Notification, Int) -> Unit)? = null
    }
}

/**
 * Coordinates [WatchWakeService] admission on Wear OS and publishes truthful standby state ([armed]).
 *
 * [armed] becomes true ONLY after [WatchWakeService] has actually entered the microphone foreground state, never when
 * [requestStart] merely sends the start request.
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

    private var wanted = false
    private var pendingStart = false
    private var foreground = false
    private var stopHandler: (() -> Unit)? = null

    internal val isWanted: Boolean get() = wanted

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

    fun setStopHandler(onStop: () -> Unit) {
        stopHandler = onStop
    }

    /**
     * Requests starting [WatchWakeService] under normal foreground admission.
     * Does NOT mark [armed] true; [armed] updates only when [onForegroundAdmitted] is called by the service.
     */
    fun requestStart(): Boolean {
        wanted = true
        if (foreground) {
            _armed.value = true
            return true
        }
        return try {
            pendingStart = true
            startServiceCall(context, Intent(context, WatchWakeService::class.java))
            true
        } catch (e: Exception) {
            Log.w("WatchWakeStandbyKeeper", "Watch background wake standby start refused", e)
            wanted = false
            pendingStart = false
            _armed.value = false
            false
        }
    }

    /** Disarms standby and stops [WatchWakeService] promptly if running. */
    fun release() {
        wanted = false
        _armed.value = false
        if (foreground) {
            stopServiceCall(context, Intent(context, WatchWakeService::class.java))
        }
    }

    internal fun consumePendingStart(): Boolean {
        val had = pendingStart
        pendingStart = false
        return had
    }

    /** Called by [WatchWakeService] after [ServiceCompat.startForeground] succeeds; false tells the service to stop. */
    internal fun onForegroundAdmitted(): Boolean {
        pendingStart = false
        if (!wanted) {
            foreground = false
            _armed.value = false
            return false
        }
        foreground = true
        _armed.value = true
        return true
    }

    /** Called by [WatchWakeService] when foreground admission fails. */
    internal fun onForegroundDenied() {
        wanted = false
        pendingStart = false
        foreground = false
        _armed.value = false
    }

    /** Called by [WatchWakeService.onDestroy]. */
    internal fun onServiceDestroyed() {
        pendingStart = false
        foreground = false
        _armed.value = false
    }

    /** Called by [WatchWakeService] on [WatchWakeService.ACTION_STOP]. */
    internal fun onStopAction() {
        wanted = false
        pendingStart = false
        _armed.value = false
        stopHandler?.invoke()
        if (foreground) {
            stopServiceCall(context, Intent(context, WatchWakeService::class.java))
        }
    }
}
