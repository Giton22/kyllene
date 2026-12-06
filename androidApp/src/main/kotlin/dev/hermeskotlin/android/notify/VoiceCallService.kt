package dev.hermeskotlin.android.notify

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
import dev.hermeskotlin.core.voice.VoiceKeepAlive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.koin.android.ext.android.inject

/**
 * Keeps a voice chat going with the screen off or another app in front, like a call: a microphone
 * foreground service, which is the only way Android lets an app keep listening out of sight. Its
 * notification's End ends the chat.
 */
class VoiceCallService : Service() {

    private val notifications: ChatNotifications by inject()
    private val keeper: VoiceCallKeeper by inject()

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_END) {
            keeper.end()
            return START_NOT_STICKY
        }
        val end = PendingIntent.getService(
            this, 0, Intent(this, VoiceCallService::class.java).setAction(ACTION_END), PendingIntent.FLAG_IMMUTABLE,
        )
        // Into the foreground first, always: a service started this way and stopped before it is a crash.
        try {
            ServiceCompat.startForeground(
                this,
                ChatNotifications.VOICE_ID,
                notifications.voiceCall(end),
                // Types are Android 10+; the microphone one, 11+.
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0,
            )
        } catch (e: Exception) {
            // Android 14+ refuses a microphone service without the permission, or from the background.
            Log.w("VoiceCallService", "Couldn't keep the voice chat up", e)
            keeper.lost()
            stopSelf()
            return START_NOT_STICKY
        }
        // The chat ended while it was starting: it was left to stop here.
        if (!keeper.started(this)) stopSelf()
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        keeper.stopped(this)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private companion object {
        const val ACTION_END = "dev.hermeskotlin.voice.END"
    }
}

/**
 * [VoiceKeepAlive] on Android: holds [VoiceCallService] up for the voice chat. All on the main thread, as the
 * service's callbacks and the voice chat are.
 */
class VoiceCallKeeper(private val context: Context) : VoiceKeepAlive {

    private var onEnd: (() -> Unit)? = null
    private var onLost: (() -> Unit)? = null
    private val _held = MutableStateFlow(false)
    /** A voice chat holds it. */
    private var wanted = false
        set(value) {
            field = value
            _held.value = value
        }

    /** A voice chat or a call is on, holding the microphone. */
    val holding: Boolean get() = wanted
    /** [holding], to follow. */
    val held: StateFlow<Boolean> = _held.asStateFlow()
    private var foreground: VoiceCallService? = null
    private var startPending = false

    /** A distinct view of the shared keeper; a retired wake can never release a replacement's hold. */
    inner class ScopedHold : VoiceKeepAlive {
        private var end: (() -> Unit)? = null
        private val ownsHold: Boolean get() = end != null && this@VoiceCallKeeper.onEnd === end
        val admitted: Boolean get() = ownsHold && foreground != null

        override fun hold(onEnd: () -> Unit, onLost: () -> Unit): Boolean {
            end = onEnd
            return this@VoiceCallKeeper.hold(onEnd, onLost)
        }

        override fun release() {
            val wasOwner = ownsHold
            end = null
            if (wasOwner) this@VoiceCallKeeper.release()
        }
    }

    override fun hold(onEnd: () -> Unit, onLost: () -> Unit): Boolean = try {
        this.onEnd = onEnd
        this.onLost = onLost
        wanted = true
        if (foreground == null && !startPending) {
            startPending = true
            ContextCompat.startForegroundService(context, Intent(context, VoiceCallService::class.java))
        }
        true
    } catch (e: Exception) {
        Log.w("VoiceCallService", "Couldn't keep the voice chat up", e)
        startPending = false
        forget()
        false
    }

    override fun release() {
        forget()
        // One still starting stops itself once it fulfills the foreground contract.
        if (foreground != null) {
            foreground = null
            context.stopService(Intent(context, VoiceCallService::class.java))
        }
    }

    /** The service is in the foreground; false when the chat ended meanwhile, so it should stop. */
    internal fun started(service: VoiceCallService): Boolean {
        startPending = false
        foreground = service.takeIf { wanted }
        return wanted
    }

    internal fun stopped(service: VoiceCallService) {
        if (foreground === service) lost()
    }

    /** The service couldn't go into the foreground after all or was destroyed while still held. */
    internal fun lost() {
        val lost = onLost
        foreground = null
        startPending = false
        forget()
        lost?.invoke()
    }

    /** The notification's End. */
    fun end() {
        val end = onEnd
        if (end == null) release() else end()
    }

    private fun forget() {
        wanted = false
        onEnd = null
        onLost = null
    }
}
