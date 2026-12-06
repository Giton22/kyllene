package dev.hermeskotlin.android.wake

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import dev.hermeskotlin.android.notify.ChatNotifications
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.koin.core.context.GlobalContext

/**
 * Non-exported microphone foreground service for phone Background wake phrase standby.
 *
 * Started only while the app has an eligible visible activity and the user has opted in. Records truthful standby
 * ([PhoneWakeStandbyKeeper.armed]) only after [ServiceCompat.startForeground] with
 * [ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE] actually succeeds. Never restarts after force-stop or system kill
 * ([START_NOT_STICKY]). Its ongoing notification offers a Stop action ([ACTION_STOP]) that turns off background
 * standby and stops this service promptly.
 */
class PhoneWakeService : Service() {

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
        val notifications = resolveNotifications()
        if (notifications == null) {
            keeper.onForegroundDenied()
            stopSelf()
            return START_NOT_STICKY
        }
        val stopIntent = PendingIntent.getService(
            this,
            0,
            Intent(this, PhoneWakeService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val notification = notifications.wakeStandby(stopIntent)
        try {
            promoteToForeground(notification)
        } catch (e: Exception) {
            Log.w(TAG, "Couldn't arm background wake phrase standby", e)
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

    private fun promoteToForeground(notification: Notification) {
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        } else {
            0
        }
        val override = foregroundAdmitter
        if (override != null) {
            override(this, ChatNotifications.WAKE_STANDBY_ID, notification, type)
        } else {
            ServiceCompat.startForeground(this, ChatNotifications.WAKE_STANDBY_ID, notification, type)
        }
    }

    private fun resolveKeeper(): PhoneWakeStandbyKeeper? =
        testKeeper ?: GlobalContext.getOrNull()?.getOrNull()

    private fun resolveNotifications(): ChatNotifications? =
        testNotifications ?: GlobalContext.getOrNull()?.getOrNull()

    companion object {
        const val ACTION_STOP = "dev.hermeskotlin.wake.STOP"
        private const val TAG = "PhoneWakeService"

        internal var testKeeper: PhoneWakeStandbyKeeper? = null
        internal var testNotifications: ChatNotifications? = null
        internal var foregroundAdmitter: ((Service, Int, Notification, Int) -> Unit)? = null
    }
}

/**
 * Coordinates [PhoneWakeService] admission and publishes truthful standby state ([armed]).
 *
 * [armed] becomes true ONLY after [PhoneWakeService] has actually entered the microphone foreground state, never when
 * [requestStart] merely sends the start request.
 */
class PhoneWakeStandbyKeeper(
    private val context: Context,
    private val startServiceCall: (Context, Intent) -> Unit = { ctx, intent ->
        ContextCompat.startForegroundService(ctx, intent)
    },
    private val stopServiceCall: (Context, Intent) -> Unit = { ctx, intent ->
        ctx.stopService(intent)
    },
) {
    private val _armed = MutableStateFlow(false)

    /** True only while [PhoneWakeService] is actively admitted as a microphone foreground service. */
    val armed: StateFlow<Boolean> = _armed.asStateFlow()

    private var wanted = false
    private var pendingStart = false
    private var foreground = false
    private var stopHandler: (() -> Unit)? = null

    internal val isWanted: Boolean get() = wanted

    /** Registers the owner callback invoked when the notification Stop action runs. */
    fun setStopHandler(onStop: () -> Unit) {
        stopHandler = onStop
    }

    /**
     * Requests starting [PhoneWakeService] under normal foreground admission.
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
            startServiceCall(context, Intent(context, PhoneWakeService::class.java))
            true
        } catch (e: Exception) {
            Log.w("PhoneWakeStandbyKeeper", "Background wake standby start refused", e)
            wanted = false
            pendingStart = false
            _armed.value = false
            false
        }
    }

    /** Disarms standby and stops [PhoneWakeService] promptly if running. */
    fun release() {
        wanted = false
        _armed.value = false
        if (foreground) {
            stopServiceCall(context, Intent(context, PhoneWakeService::class.java))
        }
    }

    internal fun consumePendingStart(): Boolean {
        val had = pendingStart
        pendingStart = false
        return had
    }

    /** Called by [PhoneWakeService] after [ServiceCompat.startForeground] succeeds; false tells the service to stop. */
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

    /** Called by [PhoneWakeService] when foreground admission throws or cannot proceed. */
    internal fun onForegroundDenied() {
        wanted = false
        pendingStart = false
        foreground = false
        _armed.value = false
    }

    /** Called by [PhoneWakeService.onDestroy]. */
    internal fun onServiceDestroyed() {
        pendingStart = false
        foreground = false
        _armed.value = false
    }

    /** Called by [PhoneWakeService] on [PhoneWakeService.ACTION_STOP]. */
    internal fun onStopAction() {
        wanted = false
        pendingStart = false
        _armed.value = false
        stopHandler?.invoke()
        if (foreground) {
            stopServiceCall(context, Intent(context, PhoneWakeService::class.java))
        }
    }
}
