package dev.hermeskotlin.wear

import android.os.SystemClock
import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.core.os.HandlerCompat
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.Person
import androidx.core.content.ContextCompat
import dev.hermeskotlin.wearlink.LaterCall
import dev.hermeskotlin.wearlink.WatchRing
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * Hermes calling for an answer on the watch: rings like an incoming call, its full screen [RingActivity]. It stops
 * when it's answered or declined here, or when the phone says it's over (answered there, or rung out).
 */
class WatchRings(private val context: Context) {

    private val manager = NotificationManagerCompat.from(context)
    private val main = Handler(Looper.getMainLooper())

    /** The rings stopped lately, which never come back. */
    private val ended = LinkedHashSet<String>()

    private val _ringing = MutableStateFlow<Map<String, WatchRing>>(emptyMap())

    /** The calls ringing now, by request id: the ring screen closes once its own is gone. */
    val ringing: StateFlow<Map<String, WatchRing>> = _ringing.asStateFlow()

    init {
        createChannel()
    }

    /** Made again with the same id after the language changes, it takes the new name and keeps its settings. */
    fun createChannel() {
        manager.createNotificationChannel(
            NotificationChannelCompat.Builder(CHANNEL, NotificationManagerCompat.IMPORTANCE_HIGH)
                .setName(context.getString(R.string.wear_channel_calls_name))
                .setDescription(context.getString(R.string.wear_channel_calls_description))
                .setVibrationEnabled(true)
                .setVibrationPattern(VIBRATION)
                .build(),
        )
    }

    val canRing: Boolean
        get() = manager.areNotificationsEnabled() && (
            Build.VERSION.SDK_INT < 33 ||
                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
            )

    // canRing checks the permission. The ring screen, opened from no activity, needs a task: its own, as the
    // manifest has it, which leaves recents with the call alone.
    @SuppressLint("MissingPermission", "WearRecents")
    fun ring(ring: WatchRing): Boolean {
        if (ring.requestId in _ringing.value) return true
        // Already ended: its end can overtake the ring itself, so it never starts.
        if (synchronized(ended) { ring.requestId in ended }) return false
        if (!canRing) return false
        val caller = Person.Builder().setName(ring.title).setImportant(true).build()
        val answer = PendingIntent.getActivity(
            context,
            ("answer" + ring.requestId).hashCode(),
            RingActivity.intent(context, ring, answer = true),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val decline = PendingIntent.getBroadcast(
            context,
            ("decline" + ring.requestId).hashCode(),
            Intent(context, RingDeclineReceiver::class.java).putExtra(RingActivity.EXTRA_REQUEST_ID, ring.requestId),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val screen = PendingIntent.getActivity(
            context,
            ("ring" + ring.requestId).hashCode(),
            RingActivity.intent(context, ring, answer = false),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val notification = NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_call)
            .setStyle(NotificationCompat.CallStyle.forIncomingCall(caller, decline, answer))
            .setContentText(context.getString(ringReason(ring.approval, ring.agent)))
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setFullScreenIntent(screen, true)
            .setContentIntent(screen)
            .setOngoing(true)
            .setAutoCancel(false)
            // The phone ends it; should its word never come, it goes by itself.
            .setTimeoutAfter(MAX_RING_MS)
            .build()
            .apply { flags = flags or Notification.FLAG_INSISTENT }
        _ringing.update { it + (ring.requestId to ring) }
        manager.notify(ring.requestId, NOTIFICATION_ID, notification)
        // Rung out here too, should the phone's word that it's over never come: the ring screen goes with it.
        HandlerCompat.postDelayed(main, { stop(ring.requestId) }, ring.requestId, MAX_RING_MS)
        // Wear's system UI only buzzes for a full-screen intent, so the ring screen is opened here as well.
        try {
            context.startActivity(RingActivity.intent(context, ring, answer = false).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (_: RuntimeException) {
            // Not allowed from the background here: the notification still rings.
        }
        return true
    }

    /**
     * [ring] from its notification's screen, ringing still: Herald may have been restarted since it began, and only
     * the notification is left of it. False once it's over.
     */
    fun restore(ring: WatchRing): Boolean {
        if (ring.requestId in _ringing.value) return true
        // Stopped in this run: its notification may still be listed for a moment after it was cancelled.
        if (synchronized(ended) { ring.requestId in ended }) return false
        val on = manager.activeNotifications.any { it.tag == ring.requestId && it.id == NOTIFICATION_ID }
        if (on) _ringing.update { it + (ring.requestId to ring) }
        return on
    }

    /**
     * The phone asks for a call to tell a reply that came later ([LaterCall]): the call screen opens and calls there (on
     * an unlocked watch only, see [MainActivity]), the way a ring's screen comes up, and the notification only stands in
     * for it until it does.
     */
    @SuppressLint("MissingPermission", "WearRecents")
    fun openLaterCall(call: LaterCall) {
        if (!canRing) return
        synchronized(laterCalls) {
            laterCalls[call.id] = SystemClock.elapsedRealtime()
            while (laterCalls.size > MAX_ENDED) laterCalls.remove(laterCalls.keys.first())
        }
        val screen = PendingIntent.getActivity(
            context,
            ("later" + call.id).hashCode(),
            MainActivity.laterCallIntent(context, call),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val notification = NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_call)
            .setContentTitle(call.title)
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setFullScreenIntent(screen, true)
            .setContentIntent(screen)
            .setAutoCancel(true)
            .setTimeoutAfter(LATER_CALL_FRESH_MS)
            .build()
        manager.notify(call.id, LATER_CALL_ID, notification)
        try {
            context.startActivity(MainActivity.laterCallIntent(context, call).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (_: RuntimeException) {
            // Not allowed from the background here: the full-screen notification opens it.
        }
    }

    /**
     * The call screen took the call [id] asked for: its notification goes. True once only, and only while the ask is
     * fresh: one opened late (the notification tapped later) or twice calls nobody.
     */
    fun laterCallOpened(id: String): Boolean {
        manager.cancel(id, LATER_CALL_ID)
        val at = synchronized(laterCalls) { laterCalls.remove(id) } ?: return false
        return SystemClock.elapsedRealtime() - at <= LATER_CALL_FRESH_MS
    }

    /** Text was sent on the phone: the calls it asked for that [which] names don't open any more, and their notifications go. */
    fun forgetLaterCalls(which: (String) -> Boolean) {
        val ids = synchronized(laterCalls) { laterCalls.keys.filter(which).also { gone -> gone.forEach { laterCalls.remove(it) } } }
        ids.forEach { manager.cancel(it, LATER_CALL_ID) }
    }

    /** When each call the phone asked for came, on [SystemClock.elapsedRealtime]. */
    private val laterCalls = LinkedHashMap<String, Long>()

    /** Over: answered, declined, or ended on the phone. The ring, if it was still on. */
    fun stop(requestId: String): WatchRing? {
        synchronized(ended) {
            ended += requestId
            if (ended.size > MAX_ENDED) ended.remove(ended.first())
        }
        main.removeCallbacksAndMessages(requestId)
        manager.cancel(requestId, NOTIFICATION_ID)
        var ring: WatchRing? = null
        _ringing.update {
            ring = it[requestId]
            it - requestId
        }
        return ring
    }

    private companion object {
        const val CHANNEL = "calls"
        const val NOTIFICATION_ID = 7
        const val LATER_CALL_ID = 8
        /** How long a call the phone asked for may still start: the phone stops waiting for it at 60 s. */
        const val LATER_CALL_FRESH_MS = 45_000L
        const val MAX_RING_MS = 60_000L
        const val MAX_ENDED = 32
        val VIBRATION = longArrayOf(0, 700, 500, 700, 500, 700)
    }
}

/** Decline from the ring's notification: it stops, and the question waits on the phone as a notification. */
class RingDeclineReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val requestId = intent.getStringExtra(RingActivity.EXTRA_REQUEST_ID) ?: return
        HeraldWatch.of(context).link.declineRing(requestId)
    }
}
