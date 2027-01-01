package dev.hermeskotlin.android.notify

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.graphics.drawable.Icon
import android.media.RingtoneManager
import android.media.session.MediaSession
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import androidx.core.os.HandlerCompat
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.Person
import androidx.core.app.RemoteInput
import dev.hermeskotlin.core.bots.Bot
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import dev.hermeskotlin.android.HeraldActivity
import dev.hermeskotlin.android.R
import dev.hermeskotlin.core.chat.extractReplyMedia
import dev.hermeskotlin.core.chat.findReplyLead
import dev.hermeskotlin.core.chat.replyTextOrNull
import dev.hermeskotlin.core.chat.stripGeneratedImageCacheEchoes
import dev.hermeskotlin.core.chat.ApprovalChoice
import dev.hermeskotlin.core.chat.InputRequest
import dev.hermeskotlin.core.chat.choicesAway
import dev.hermeskotlin.core.connection.ConnectionState
import dev.hermeskotlin.core.inbox.InboxNotice
import dev.hermeskotlin.core.inbox.InboxNotices
import dev.hermeskotlin.core.phone.AgentCall
import dev.hermeskotlin.core.phone.CallOpeners
import dev.hermeskotlin.core.phone.CallOutcome
import dev.hermeskotlin.core.phone.CallReason
import dev.hermeskotlin.ui.calls.agentCallReason
import dev.hermeskotlin.ui.calls.callReason
import dev.hermeskotlin.wearlink.WatchScope
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/** Builds and posts every notification the app shows; the actions land in [NotificationActionReceiver]. */
/** One bot's line in a room's notification, with when it was written. */
data class RoomNotice(val bot: Bot, val picture: ByteArray?, val text: String, val at: Long)

class ChatNotifications(
    private val context: Context,
    /** Why the agent called, for a call picked up on the watch to open with. */
    private val openers: CallOpeners = CallOpeners(),
) : InboxNotices {

    private val manager = NotificationManagerCompat.from(context)

    init {
        // Running turns once had a louder channel of their own (a Live Update); everything ongoing is quiet now.
        manager.deleteNotificationChannel(CHANNEL_WORKING_OLD)
        createChannels()
    }

    private fun str(id: Int, vararg args: Any): String = context.getString(id, *args)

    /** What a finished turn says when its reply has no words. */
    val finished: String get() = str(R.string.notification_finished)

    /**
     * Creates the channels, or renames them: made again with the same ids after the language changes, Android keeps
     * their settings and takes the new names and descriptions.
     */
    fun createChannels() {
        manager.createNotificationChannelsCompat(
            listOfNotNull(
                NotificationChannelCompat.Builder(CHANNEL_CONNECTION, NotificationManagerCompat.IMPORTANCE_MIN)
                    .setName(str(R.string.channel_connection_name))
                    .setDescription(str(R.string.channel_connection_description))
                    .setShowBadge(false)
                    .build(),
                // Live Updates come with Android 16; before it the category would stay empty in the system settings.
                NotificationChannelCompat.Builder(CHANNEL_LIVE_UPDATE, NotificationManagerCompat.IMPORTANCE_LOW)
                    .setName(str(R.string.channel_live_update_name))
                    .setShowBadge(false)
                    .build()
                    .takeIf { Build.VERSION.SDK_INT >= 36 },
                NotificationChannelCompat.Builder(CHANNEL_REQUESTS, NotificationManagerCompat.IMPORTANCE_HIGH)
                    .setName(str(R.string.channel_requests_name))
                    .setDescription(str(R.string.channel_requests_description))
                    .build(),
                NotificationChannelCompat.Builder(CHANNEL_REPLIES, NotificationManagerCompat.IMPORTANCE_DEFAULT)
                    .setName(str(R.string.channel_replies_name))
                    .setDescription(str(R.string.channel_replies_description))
                    .build(),
                NotificationChannelCompat.Builder(CHANNEL_BOTS, NotificationManagerCompat.IMPORTANCE_DEFAULT)
                    .setName(str(R.string.channel_bots_name))
                    .setDescription(str(R.string.channel_bots_description))
                    .build(),
                NotificationChannelCompat.Builder(CHANNEL_INBOX, NotificationManagerCompat.IMPORTANCE_DEFAULT)
                    .setName(str(R.string.channel_inbox_name))
                    .setDescription(str(R.string.channel_inbox_description))
                    .build(),
                NotificationChannelCompat.Builder(CHANNEL_INBOX_FAILED, NotificationManagerCompat.IMPORTANCE_HIGH)
                    .setName(str(R.string.channel_inbox_failed_name))
                    .setDescription(str(R.string.channel_inbox_failed_description))
                    .build(),
                NotificationChannelCompat.Builder(CHANNEL_VOICE, NotificationManagerCompat.IMPORTANCE_LOW)
                    .setName(str(R.string.channel_voice_name))
                    .setDescription(str(R.string.channel_voice_description))
                    .setShowBadge(false)
                    .build(),
                NotificationChannelCompat.Builder(CHANNEL_CALLS, NotificationManagerCompat.IMPORTANCE_HIGH)
                    .setName(str(R.string.channel_calls_name))
                    .setDescription(str(R.string.channel_calls_description))
                    .setSound(
                        RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE),
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                            .build(),
                    )
                    .setVibrationEnabled(true)
                    .setVibrationPattern(RING_VIBRATION)
                    .build(),
            ),
        )
    }

    /**
     * A call ringing, by [id]: for an answer ([request]), so Decline or ringing out can post the usual notification;
     * or one the agent placed ([agent]), whose end goes back to it. [talk]: answering puts Hermes on the line, rather
     * than opening the chat.
     */
    class Ringing(
        val id: String,
        val storedSessionId: String?,
        val title: String?,
        val request: InputRequest?,
        val talk: Boolean = false,
        val agent: AgentCall? = null,
        val scope: WatchScope? = null,
        val gatewayUrl: String? = scope?.gateway,
        val profile: String? = scope?.profile,
        val profileKnown: Boolean = scope != null && scope.profile != null,
        val bot: Bot? = null,
    ) {
        /** The ring-out's token: Android matches it by identity, and request ids come back as copies from intents. */
        internal val timer = Any()
    }

    private val _ringing = MutableStateFlow<Map<String, Ringing>>(emptyMap())
    private data class WatchClaim(val node: String, val ring: Ringing)

    /** Calls reserved by a watch while it gets permission and prepares its offer, owned by main. */
    private val watchClaims = mutableMapOf<String, WatchClaim>()

    /** A voice chat or a call is on: nothing rings over it. */
    var voiceOn: () -> Boolean = { false }

    /**
     * When quiet hours end, in minutes into the day, while they're on now (Settings → Phone tools → Calls); else null.
     * Nothing rings in them, here or on the watch.
     */
    var quietUntil: () -> Int? = { null }

    private fun quietNow() = quietUntil() != null

    /** Somewhere else that rings along with this phone, Herald on the watch. */
    interface AlsoRings {
        /**
         * Rings for [call] there too; true when it tries, so this phone's call isn't shown there as well. Should it
         * not ring after all, it calls [showOnWatch].
         */
        fun ring(call: Ringing): Boolean

        /**
         * The call for [requestId] stopped ringing here. A watch that ended it was dropped from those it rang first,
         * so it isn't told.
         */
        fun stop(requestId: String)

        /** Request [requestId] is answered or over, wherever it shows. */
        fun gone(requestId: String) = Unit

        /**
         * Whether the phone's call for [requestId] shows on the watch, now that [by] wants it [show]n (none of its
         * watches said it rings), or not (one did, late), or has no watch ringing for it any more and wants neither
         * (null); null to leave it as it is.
         */
        fun showsCall(requestId: String, show: Boolean?, by: AlsoRings): Boolean? = show
    }

    /** Each of [rings] rings along: the Wear OS watches and the Pebbles. */
    class AllRings(private val rings: List<AlsoRings>) : AlsoRings {
        /** A call's [ringing]: those of [rings] whose watches may still ring, and whether one asked for the call. */
        private class Ringers(val those: MutableSet<AlsoRings>, var asked: Boolean = false)

        private val ringing = mutableMapOf<String, Ringers>()

        override fun ring(call: Ringing): Boolean {
            // Every one is asked, whatever the others say.
            val those = rings.filter { it.ring(call) }
            if (those.isNotEmpty()) synchronized(ringing) { ringing[call.id] = Ringers(those.toMutableSet()) }
            return those.isNotEmpty()
        }

        override fun stop(requestId: String) {
            synchronized(ringing) { ringing.remove(requestId) }
            rings.forEach { it.stop(requestId) }
        }

        override fun gone(requestId: String) = rings.forEach { it.gone(requestId) }

        // Shown once every one ringing gave up and one asked for it: a watch ringing itself doesn't show the phone's
        // call too, and one picked up there (to answer on the phone) doesn't hold it back from the others.
        override fun showsCall(requestId: String, show: Boolean?, by: AlsoRings): Boolean? = synchronized(ringing) {
            val now = ringing[requestId] ?: return@synchronized null
            if (show == false) {
                now.those += by
                return@synchronized false
            }
            now.those -= by
            if (show == true) now.asked = true
            if (now.those.isEmpty() && now.asked) true else null
        }
    }

    var alsoRings: AlsoRings? = null

    /** The calls ringing now, by request id: the call screen closes once its own is gone. */
    val ringing: StateFlow<Map<String, Ringing>> = _ringing.asStateFlow()

    /** Requests that already rang: one that comes back (Herald was opened and left again) is a plain notification. */
    private val rang = LinkedHashSet<String>()

    private val main = Handler(Looper.getMainLooper())

    val canPost: Boolean
        get() = manager.areNotificationsEnabled() && (
            android.os.Build.VERSION.SDK_INT < 33 ||
                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
            )

    private var liveUpdateToken = 0
    private var liveUpdateVisible = false
    private var liveUpdatePosted = false
    private var liveUpdateDismissed = false

    internal fun postLiveUpdate(
        state: LiveUpdateState?,
        chat: String?,
        title: String?,
        approval: Boolean,
        bots: BotNotifier,
        gatewayUrl: String? = null,
        profile: String? = null,
        profileKnown: Boolean = profile != null,
    ) {
        if (liveUpdateDismissed) return
        val status = str(when {
            state == null -> R.string.notification_live_idle
            approval -> R.string.notification_live_approval
            state.needsYou -> R.string.notification_live_waiting
            else -> R.string.notification_live_working
        })
        val bot = chat?.let(bots::botWithChat)
        val builder = base(CHANNEL_LIVE_UPDATE, chat, title, gatewayUrl, profile, profileKnown, bot)
            .setContentTitle(str(R.string.app_name))
            .setContentText(title?.let { "$it · $status" } ?: status)
            .setOnlyAlertOnce(true)
            .setAutoCancel(false)
            .setOngoing(state != null)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setRequestPromotedOngoing(state != null)
            .setDeleteIntent(action(NotificationActionReceiver.ACTION_LIVE_UPDATE_CLEARED, liveUpdateToken.toString()) {
                putExtra(NotificationActionReceiver.EXTRA_LIVE_UPDATE, liveUpdateToken)
            })
        if (chat != null) {
            val destination = bot?.let { openBot(it, chat, gatewayUrl) } ?: openApp(chat, title, gatewayUrl, profile, profileKnown)
            val actionLabel = str(if (state?.needsYou == true) R.string.notification_live_review else R.string.notification_live_open)
            builder.setContentIntent(destination)
                .addAction(0, actionLabel, destination)
        }
        if (state != null) {
            val count = "%d".format(state.count)
            builder.setLargeIcon(liveUpdateIcon(context, state.icons, count, state.needsYou, bots))
                .setShortCriticalText(if (state.needsYou) "⚠" else count)
        } else if (chat != null) {
            builder.setLargeIcon(liveUpdateIcon(context, listOf(chat), null, false, bots))
        }
        liveUpdateVisible = post(null, LIVE_UPDATE_ID, builder.build())
        liveUpdatePosted = liveUpdatePosted || liveUpdateVisible
    }

    internal fun dismissLiveUpdate(token: Int) {
        if (token != liveUpdateToken) return
        liveUpdateDismissed = true
        liveUpdateVisible = false
    }

    internal fun hideLiveUpdate() {
        if (!liveUpdateVisible) return
        manager.cancel(null, LIVE_UPDATE_ID)
        liveUpdateVisible = false
    }

    internal fun clearPreviousLiveUpdate() = manager.cancel(null, LIVE_UPDATE_ID)

    internal fun endLiveUpdate() {
        hideLiveUpdate()
        resetLiveUpdateDismissal()
    }

    internal fun resetLiveUpdateDismissal() {
        if (liveUpdatePosted) liveUpdateToken++
        liveUpdatePosted = false
        liveUpdateDismissed = false
    }

    /** The quiet notification Android requires while [ChatService] keeps the connection up. */
    fun ongoing(connection: ConnectionState, pushAnywhere: Boolean = false): Notification {
        val text = when {
            connection is ConnectionState.Connected -> str(R.string.notification_connected)
            connection is ConnectionState.Connecting || connection is ConnectionState.Reconnecting -> str(R.string.notification_reconnecting)
            // Notifications anywhere holds the ntfy stream instead, so no connection isn't something wrong.
            pushAnywhere -> str(R.string.notification_push_anywhere)
            else -> str(R.string.notification_not_connected)
        }
        return base(CHANNEL_CONNECTION)
            .setContentTitle(str(R.string.app_name))
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_MIN)
            // Shown at once: Android holds a deferred one back, and updates to it with it.
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .addAction(0, str(R.string.notification_turn_off), action(NotificationActionReceiver.ACTION_DISCONNECT, "disconnect"))
            .build()
    }

    /**
     * The ongoing notification of [SignInService] while a sign-in waits for the browser to come back: quiet, and gone
     * as soon as the sign-in ends. A tap brings Kyllene back, where the sign-in can be cancelled.
     */
    fun signIn(): Notification = base(CHANNEL_CONNECTION)
        .setContentTitle(str(R.string.notification_sign_in_title))
        .setContentText(str(R.string.notification_sign_in_text))
        .setOngoing(true)
        .setAutoCancel(false)
        .setSilent(true)
        .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
        .build()

    /** The ongoing notification of a voice chat kept up like a call ([VoiceCallService]): back to it, or [end] it. */
    fun voiceCall(end: PendingIntent): Notification = base(CHANNEL_VOICE)
        .setContentTitle(str(R.string.notification_voice_title))
        .setContentText(str(R.string.notification_voice_text))
        .setCategory(NotificationCompat.CATEGORY_CALL)
        .setOngoing(true)
        .setAutoCancel(false)
        .setSilent(true)
        .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
        .addAction(0, str(R.string.notification_voice_end), end)
        .build()

    /**
     * The ongoing notification of a reply read aloud kept up like music ([ReadAloudService]): a media notification of
     * [session], so the lock screen shows it with Pause or Resume ([toggle]) and [stop]. It says nothing of the reply.
     */
    fun readAloud(session: MediaSession.Token, paused: Boolean, toggle: PendingIntent, stop: PendingIntent): Notification {
        val builder = Notification.Builder(context, CHANNEL_VOICE)
            .setSmallIcon(R.drawable.ic_notification)
            .setColor(ContextCompat.getColor(context, R.color.notification_accent))
            .setContentIntent(openApp(null, null))
            .setContentTitle(str(R.string.notification_read_aloud_title))
            .setContentText(str(R.string.notification_read_aloud_text))
            .setCategory(Notification.CATEGORY_TRANSPORT)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(context, if (paused) android.R.drawable.ic_media_play else android.R.drawable.ic_media_pause),
                    str(if (paused) R.string.notification_read_aloud_resume else R.string.notification_read_aloud_pause),
                    toggle,
                ).build(),
            )
            .addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(context, android.R.drawable.ic_menu_close_clear_cancel),
                    str(R.string.notification_read_aloud_stop),
                    stop,
                ).build(),
            )
            .setStyle(Notification.MediaStyle().setMediaSession(session).setShowActionsInCompactView(0, 1))
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) builder.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
        return builder.build()
    }

    fun postOngoing(connection: ConnectionState, pushAnywhere: Boolean = false) =
        post(null, WORKING_ID, ongoing(connection, pushAnywhere))

    /**
     * A question the agent is blocked on, answerable in place when it fits a notification. Every answer
     * asks for an unlock first: from a locked phone, Approve would run a command for whoever holds it.
     * With [ring] an approval or a question rings like a call instead, once ([postCall]); passwords and codes never
     * ring, they're typed in the app. With [talk] too, answering puts Hermes on the line instead of opening the chat.
     * False when Herald may not post notifications.
     */
    fun postRequest(
        storedSessionId: String?,
        title: String?,
        request: InputRequest,
        ring: Boolean = false,
        talk: Boolean = false,
        quiet: Boolean = false,
        gatewayUrl: String? = null,
        profile: String? = null,
        profileKnown: Boolean = profile != null,
        bot: Bot? = null,
    ): Boolean {
        val rings = ring && !voiceOn() && !quietNow() && (request is InputRequest.Approval || request is InputRequest.Clarify) && synchronized(rang) { request.id !in rang }
        if (rings) {
            return postCall(
                Ringing(
                    id = request.id,
                    storedSessionId = storedSessionId,
                    title = title,
                    request = request,
                    talk = talk,
                    gatewayUrl = gatewayUrl,
                    profile = profile,
                    profileKnown = profileKnown,
                    bot = bot,
                ),
            )
        }
        val builder = base(CHANNEL_REQUESTS, storedSessionId, title, gatewayUrl, profile, profileKnown, bot)
            .setCategory(NotificationCompat.CATEGORY_REMINDER)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setSubText(title)
        if (storedSessionId != null) {
            builder.addExtras(Bundle().apply { putString(EXTRA_OPEN_SESSION, storedSessionId) })
        }
        // [quiet]: asked on a call from the watch. It waits here in case that call doesn't get it answered,
        // without a sound, and without showing on the watch over the call.
        if (quiet) builder.setSilent(true).setLocalOnly(true)
        when (request) {
            is InputRequest.Approval -> {
                val body = listOf(request.description, request.command).filter { it.isNotBlank() }.joinToString("\n\n")
                builder.setContentTitle(str(R.string.notification_approve_title))
                    .setContentText(request.command.ifBlank { request.description })
                    .setStyle(NotificationCompat.BigTextStyle().bigText(body))
                // "Always" is too big a decision for a notification; it stays in the app.
                request.choicesAway.forEach { choice ->
                    builder.addAction(
                        NotificationCompat.Action.Builder(
                            0,
                            str(choice.label),
                            action(NotificationActionReceiver.ACTION_APPROVE, request.id + choice.wire) {
                                putExtra(NotificationActionReceiver.EXTRA_REQUEST_ID, request.id)
                                putExtra(NotificationActionReceiver.EXTRA_CHOICE, choice.wire)
                            },
                        ).setAuthenticationRequired(true).build(),
                    )
                }
            }
            is InputRequest.Clarify -> {
                val question = request.questions.singleOrNull()
                val count = request.questions.size
                builder.setContentTitle(str(R.string.notification_question_title))
                    .setContentText(question?.question ?: context.resources.getQuantityString(R.plurals.notification_questions, count, count))
                    .setStyle(NotificationCompat.BigTextStyle().bigText(request.questions.joinToString("\n") { it.question }))
                if (question != null && !request.batch && !question.multiSelect) {
                    val input = RemoteInput.Builder(NotificationActionReceiver.KEY_TEXT)
                        .setLabel(str(R.string.notification_your_answer))
                        .setChoices(question.choices.toTypedArray())
                        .build()
                    builder.addAction(
                        NotificationCompat.Action.Builder(
                            0,
                            str(R.string.notification_answer),
                            action(NotificationActionReceiver.ACTION_CLARIFY, request.id, mutable = true) {
                                putExtra(NotificationActionReceiver.EXTRA_REQUEST_ID, request.id)
                            },
                        ).addRemoteInput(input).setAllowGeneratedReplies(false).setAuthenticationRequired(true).build(),
                    )
                }
            }
            // Passwords and codes are typed in the app only; a tap opens the chat.
            is InputRequest.Secret -> builder
                .setContentTitle(
                    when (request.kind) {
                        InputRequest.Secret.Kind.Sudo -> str(R.string.notification_secret_sudo)
                        InputRequest.Secret.Kind.Secret -> str(R.string.notification_secret_secret)
                        InputRequest.Secret.Kind.VaultUnlock -> str(R.string.notification_secret_vault_unlock)
                        InputRequest.Secret.Kind.VaultCode -> str(R.string.notification_secret_vault_code)
                    },
                )
                .setContentText(request.command ?: request.prompt)
            is InputRequest.VaultSaveLogin -> builder
                .setContentTitle(request.title)
                .setContentText(
                    str(R.string.notification_vault_no_login, request.site.ifBlank { str(R.string.notification_vault_this_site) }),
                )
        }
        return post(request.id, REQUEST_ID, builder.build())
    }

    fun cancelRequest(id: String) {
        stopRinging(id)
        manager.cancel(id, REQUEST_ID)
        alsoRings?.gone(id)
    }

    /** Takes down this phone's notification and ringing for [id] when its chat is on screen, without marking it answered elsewhere. */
    fun dismissRequest(id: String) {
        stopRinging(id)
        manager.cancel(id, REQUEST_ID)
    }

    /** Whether a notification or ringing call for request [id] is already up on this phone. */
    fun isRequestActive(id: String): Boolean =
        id in _ringing.value || runCatching { manager.activeNotifications }.getOrDefault(emptyList())
            .any { it.id == REQUEST_ID && it.tag == id }

    /**
     * Rings for [request] like an incoming call: Answer opens its chat (unlocking first), Decline turns it into the
     * usual notification, and so does no answer within [RING_MS]. Over the lock screen or with the screen off it
     * takes the whole screen ([IncomingCallActivity]), which says only who's calling and why, never the question.
     */
    @SuppressLint("MissingPermission") // canPost checks it.
    private fun postCall(call: Ringing): Boolean {
        if (!canPost) return false
        if (call.request != null) {
            synchronized(rang) {
                rang += call.id
                if (rang.size > MAX_RANG) rang.remove(rang.first())
            }
        }
        _ringing.update { it + (call.id to call) }
        // Herald on the watch rings itself, with an Answer that talks there: this phone's call isn't shown on it too,
        // unless the watch doesn't say it rings ([showOnWatch]).
        val watchRings = alsoRings?.ring(call) == true
        manager.notify(call.id, CALL_ID, callNotification(call, localOnly = watchRings))
        HandlerCompat.postDelayed(main, { rangOut(call.id) }, call.timer, RING_MS)
        return true
    }

    /**
     * Rings for a call the agent placed ([dev.hermeskotlin.core.phone.PhoneTool.CallMe]) and waits for how it ends:
     * Answer puts Hermes on the line in [storedSessionId]'s chat (a new one when null), which opens with [reason].
     * Never over a call or a voice chat already on: that's [CallOutcome.Busy]. Never in quiet hours either:
     * [CallOutcome.Quiet]. Null when Herald may not ring.
     */
    suspend fun ringForAgent(storedSessionId: String?, title: String?, reason: CallReason, owner: WatchScope?): CallOutcome? {
        if (quietNow()) return CallOutcome.Quiet
        val call = AgentCall(reason, currentCoroutineContext()[Job])
        val id = AGENT_CALL_PREFIX + UUID.randomUUID()
        try {
            val rings = withContext(Dispatchers.Main) {
                if (voiceOn()) null else postCall(Ringing(id, storedSessionId, title, null, talk = true, agent = call, scope = owner))
            } ?: return CallOutcome.Busy
            return if (rings) call.outcome() else null
        } finally {
            // The tool can leave during pickup or before the ring is posted.
            call.cancel()
            withContext(NonCancellable + Dispatchers.Main) {
                removeWatchClaim(id)
                stopRinging(id)
            }
        }
    }

    /**
     * Whether this phone's call for [requestId] shows on the watch too, as [by] [want]s: it does once Kyllene didn't
     * say it rings on any watch rung for it ([AlsoRings.showsCall]), and stops again should one say so late. Ringing
     * on as it is, from where it got to.
     */
    @SuppressLint("MissingPermission") // It's only ever posted when canPost.
    fun showOnWatch(requestId: String, want: Boolean?, by: AlsoRings) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            main.post { showOnWatch(requestId, want, by) }
            return
        }
        val call = _ringing.value[requestId] ?: return
        val show = alsoRings?.showsCall(requestId, want, by) ?: return
        manager.notify(requestId, CALL_ID, callNotification(call, localOnly = !show, again = true))
        // Answered meanwhile, off this thread: it's not put back.
        if (requestId !in _ringing.value) manager.cancel(requestId, CALL_ID)
    }

    /** [again]: an update of the call already ringing, which goes on as it was instead of starting over. */
    private fun callNotification(call: Ringing, localOnly: Boolean, again: Boolean = false): Notification {
        val why = call.agent?.reason?.reason?.let { it.take(MAX_CALL_REASON) } ?: callReason(call.request is InputRequest.Approval)
        // Over the lock screen, when it hides what notifications say, a call from the agent says only that it calls.
        val public = if (call.agent != null) callBuilder(call, localOnly, again, agentCallReason()).build() else null
        return callBuilder(call, localOnly, again, why)
            .apply { public?.let(::setPublicVersion) }
            .build()
            // Rings on, as a call does, until it's answered, declined or rung out; else the ringtone plays once.
            .apply { flags = flags or Notification.FLAG_INSISTENT }
    }

    private fun callBuilder(call: Ringing, localOnly: Boolean, again: Boolean, why: String): NotificationCompat.Builder {
        val caller = Person.Builder().setName(call.title?.takeIf { it.isNotBlank() } ?: "Hermes").setImportant(true).build()
        val answer = PendingIntent.getActivity(
            context,
            (ACTION_ANSWER + call.id).hashCode(),
            answerIntent(call),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val decline = action(NotificationActionReceiver.ACTION_DECLINE_CALL, call.id) {
            putExtra(NotificationActionReceiver.EXTRA_REQUEST_ID, call.id)
        }
        val screen = PendingIntent.getActivity(
            context,
            (ACTION_RING + call.id).hashCode(),
            Intent(context, IncomingCallActivity::class.java)
                .putExtra(NotificationActionReceiver.EXTRA_REQUEST_ID, call.id)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_USER_ACTION),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return NotificationCompat.Builder(context, CHANNEL_CALLS)
            .setSmallIcon(R.drawable.ic_notification)
            .setColor(ContextCompat.getColor(context, R.color.notification_accent))
            .setStyle(NotificationCompat.CallStyle.forIncomingCall(caller, decline, answer))
            .setContentText(why)
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setFullScreenIntent(screen, true)
            .setContentIntent(screen)
            .setOngoing(true)
            .setAutoCancel(false)
            // Should Herald be gone before it rings out, Android takes it down itself.
            .setTimeoutAfter(RING_MS + RING_GRACE_MS)
            .setLocalOnly(localOnly)
            .setOnlyAlertOnce(again)
    }

    /** No answer within [RING_MS]: a question becomes the usual notification, and the agent hears no one picked up. */
    private fun rangOut(id: String) {
        val agent = (removeWatchClaim(id)?.ring ?: _ringing.value[id])?.agent ?: return decline(id)
        stopRinging(id)
        agent.end(CallOutcome.NoAnswer)
    }

    /**
     * Declined, or rung out: the call goes and the usual notification takes its place; a call from the agent is
     * declined. On the main thread, as the notifiers that cancel requests are: an answer elsewhere can't slip in
     * between, leaving one for nothing.
     */
    fun decline(requestId: String) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            main.post { decline(requestId) }
            return
        }
        val call = stopRinging(requestId) ?: return
        call.request?.let {
            postRequest(
                call.storedSessionId,
                call.title,
                it,
                gatewayUrl = call.gatewayUrl,
                profile = call.profile,
                profileKnown = call.profileKnown,
                bot = call.bot,
            )
        }
        call.agent?.end(CallOutcome.Declined)
    }

    /** On main, reserves the ring for the watch without reporting that voice connected. */
    fun claimScopedOnWatch(requestId: String, node: String) {
        val ring = _ringing.value[requestId] ?: return
        if (ring.scope == null || ring.agent?.isPending != true) return
        watchClaims[requestId] = WatchClaim(node, ring)
        stopRinging(requestId, keepTimeout = true)
    }

    /** On main, accepts only the reserved watch or a rung watch whose offer overtook its claim. */
    fun pickUpScopedOnWatch(requestId: String, node: String, chatId: String?, owner: WatchScope?, mayClaim: Boolean): AgentCall? {
        val claim = watchClaims[requestId]
        val ring = if (claim != null) claim.takeIf { it.node == node }?.ring
            else _ringing.value[requestId].takeIf { mayClaim }
        val agent = ring?.agent ?: return null
        if (!agent.isPending || owner == null || ring.scope != owner || ring.storedSessionId != chatId) return null
        if (claim != null) removeWatchClaim(requestId) else stopRinging(requestId)
        return agent
    }

    fun declineWatchClaim(requestId: String, node: String): Boolean {
        if (watchClaims[requestId]?.node != node) return false
        removeWatchClaim(requestId)?.ring?.agent?.end(CallOutcome.Declined)
        return true
    }

    private fun removeWatchClaim(requestId: String): WatchClaim? =
        watchClaims.remove(requestId)?.also { main.removeCallbacksAndMessages(it.ring.timer) }

    /**
     * Picked up on the watch: the call goes here, and the question waits quietly in case that call doesn't answer it.
     * A call from the agent is on the line there, and the call the watch starts in its chat opens with why.
     */
    fun answeredOnWatch(requestId: String) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            main.post { answeredOnWatch(requestId) }
            return
        }
        val call = stopRinging(requestId) ?: return
        call.request?.let {
            postRequest(
                call.storedSessionId,
                call.title,
                it,
                quiet = true,
                gatewayUrl = call.gatewayUrl,
                profile = call.profile,
                profileKnown = call.profileKnown,
                bot = call.bot,
            )
        }
        call.agent?.let { agent ->
            call.storedSessionId?.let { openers.put(it, agent.reason) }
            agent.end(CallOutcome.Answered)
        }
    }

    /** Declined on the watch, which already stopped ringing. */
    fun declinedOnWatch(requestId: String) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            main.post { declinedOnWatch(requestId) }
            return
        }
        val call = stopRinging(requestId) ?: return
        call.request?.let {
            postRequest(
                call.storedSessionId,
                call.title,
                it,
                gatewayUrl = call.gatewayUrl,
                profile = call.profile,
                profileKnown = call.profileKnown,
                bot = call.bot,
            )
        }
        call.agent?.end(CallOutcome.Declined)
    }

    /**
     * Answered: the call goes, and the chat it opens shows the question. A call from the agent is settled by the call
     * screen once it's on the line ([dev.hermeskotlin.ui.calls.PhoneCallModel]), or not picked up after all.
     */
    fun answered(requestId: String) {
        stopRinging(requestId)
    }

    /** Every watch still ringing stops too ([AlsoRings.stop]). */
    private fun stopRinging(requestId: String, keepTimeout: Boolean = false): Ringing? {
        manager.cancel(requestId, CALL_ID)
        var call: Ringing? = null
        _ringing.update {
            call = it[requestId]
            it - requestId
        }
        call?.let {
            if (!keepTimeout) main.removeCallbacksAndMessages(it.timer)
            alsoRings?.stop(requestId)
        }
        return call
    }

    /**
     * What [call]'s Answer opens: Hermes on the line ([PhoneCallActivity]) when it talks, else its chat. A locked
     * phone asks for its unlock on the way either way.
     */
    private fun answerIntent(call: Ringing): Intent {
        // A call from the agent always talks: there's no question to open the chat on.
        if (call.agent != null || (call.talk && call.storedSessionId != null)) {
            return Intent(context, PhoneCallActivity::class.java)
                .putExtra(NotificationActionReceiver.EXTRA_REQUEST_ID, call.id)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return appIntent()
            .setFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
            .putExtra(EXTRA_ANSWERED_CALL, call.id)
            .apply {
                if (call.storedSessionId != null) {
                    applyChatDestination(
                        storedSessionId = call.storedSessionId,
                        title = call.title,
                        gatewayUrl = call.gatewayUrl,
                        profile = call.profile,
                        profileKnown = call.profileKnown,
                        bot = call.bot,
                    )
                    addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                }
            }
    }

    /** The call screen's Answer: the same as the notification's. */
    fun answer(requestId: String): Intent? = _ringing.value[requestId]?.let(::answerIntent)

    /** A finished turn, with an inline Reply that sends the next prompt to the same chat. */
    fun postReply(
        storedSessionId: String,
        title: String?,
        text: String,
        failed: Boolean,
        gatewayUrl: String? = null,
        profile: String? = null,
        profileKnown: Boolean = profile != null,
        bot: Bot? = null,
    ) {
        if (!failed && text.replyTextOrNull() == null) return
        val preview = text.toPlainText().take(MAX_PREVIEW)
            // A reply that is only a picture is still a reply; other markup that renders as nothing isn't.
            .ifBlank {
                when {
                    failed -> str(R.string.notification_turn_failed_text)
                    MARKDOWN_IMAGE.containsMatchIn(text) -> finished
                    else -> return
                }
            }
        val input = RemoteInput.Builder(NotificationActionReceiver.KEY_TEXT).setLabel(str(R.string.notification_message_hermes)).build()
        val notification = base(CHANNEL_REPLIES, storedSessionId, title, gatewayUrl, profile, profileKnown, bot)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setContentTitle(
                if (failed) str(R.string.notification_turn_failed) else title?.takeIf { it.isNotBlank() } ?: str(R.string.notification_hermes_replied),
            )
            .setContentText(if (failed) preview else text.replyLead(preview) ?: preview)
            .setStyle(NotificationCompat.BigTextStyle().bigText(preview))
            .addAction(
                NotificationCompat.Action.Builder(
                    0,
                    str(R.string.notification_reply),
                    action(NotificationActionReceiver.ACTION_REPLY, storedSessionId, mutable = true) {
                        putExtra(NotificationActionReceiver.EXTRA_SESSION_ID, storedSessionId)
                    },
                ).addRemoteInput(input).setAllowGeneratedReplies(true).setAuthenticationRequired(true).build(),
            )
            .build()
        post(storedSessionId, REPLY_ID, notification)
    }

    fun cancelReply(storedSessionId: String) = manager.cancel(storedSessionId, REPLY_ID)

    /**
     * A message from [bot], as Android shows a conversation: the bot's face and name, its words, and an
     * inline Reply that goes straight into its chat. Backed by the bot's shortcut, so it sits with
     * conversations and can be prioritised or bubbled like a person's.
     */
    fun postBotMessage(
        bot: Bot,
        picture: ByteArray?,
        storedSessionId: String,
        text: String,
        viaPush: Boolean = false,
        gatewayUrl: String? = null,
    ) {
        val preview = text.replyTextOrNull()?.toPlainText()?.take(MAX_PREVIEW)
            // As in postReply: a reply that is only a picture is still a reply.
            ?.ifBlank { if (MARKDOWN_IMAGE.containsMatchIn(text)) finished else "" }
            ?.takeIf(String::isNotBlank) ?: return
        // One message can arrive both over the gateway socket and through push: the second copy is dropped.
        // The same words twice from one path are two messages (a bot repeating itself) and both notify.
        val now = System.currentTimeMillis()
        // Every picture says "Finished.": its own Markdown tells two pictures apart.
        val key = bot.name + "\u0000" + (if (preview == finished) text.trim() else preview).take(DEDUPE_PREFIX)
        synchronized(recentBotMessages) {
            recentBotMessages.values.removeAll { now - it.second > DEDUPE_WINDOW_MS }
            val earlier = recentBotMessages[key]
            if (earlier != null && earlier.first != viaPush) {
                recentBotMessages.remove(key)
                return
            }
            recentBotMessages[key] = viaPush to now
        }
        val shortcut = BotShortcuts.push(context, bot, picture)
        val person = BotShortcuts.person(bot, picture)
        val me = Person.Builder().setName(str(R.string.notification_you)).build()
        // MessagingStyle uses the same message collapsed and expanded. Keep the reply after
        // its result, and pair on the original opening above since push can truncate the end.
        val lead = text.replyLead(preview)
        val message = if (lead == null || preview.lineSequence().first() == lead) preview else {
            val body = preview.removeSuffix("\n$lead").trimEnd()
            "$lead\n\n$body".take(MAX_PREVIEW).dropLastWhile { it.isHighSurrogate() }
        }
        val history = (unreadBotMessages[bot.name].orEmpty() + (message to System.currentTimeMillis())).takeLast(MAX_STACKED)
        unreadBotMessages[bot.name] = history
        val input = RemoteInput.Builder(NotificationActionReceiver.KEY_TEXT).setLabel(str(R.string.notification_message_bot, bot.label)).build()
        val notification = NotificationCompat.Builder(context, CHANNEL_BOTS)
            // The bot's own silhouette in the status bar, not Herald's.
            .setSmallIcon(BotIcons.statusIcon(bot))
            .setColor(ContextCompat.getColor(context, R.color.notification_accent))
            .setContentIntent(openBot(bot, storedSessionId, gatewayUrl))
            .setAutoCancel(true)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setShortcutId(shortcut)
            .setLargeIcon(BotIcons.icon(bot, picture).toIcon(context))
            // One-to-one: the conversation is the bot, its face and name the notification's own.
            .setStyle(
                NotificationCompat.MessagingStyle(me).setGroupConversation(false).also { style ->
                    history.forEach { (text, at) -> style.addMessage(text, at, person) }
                },
            )
            .setNumber(history.size)
            .addExtras(Bundle().apply {
                putString(EXTRA_OPEN_BOT, bot.name)
                putString(EXTRA_OPEN_SESSION, storedSessionId)
            })
            .setDeleteIntent(action(NotificationActionReceiver.ACTION_BOT_CLEARED, bot.name) { putExtra(NotificationActionReceiver.EXTRA_BOT, bot.name) })
            .addAction(
                NotificationCompat.Action.Builder(
                    0,
                    str(R.string.notification_reply),
                    action(NotificationActionReceiver.ACTION_BOT_REPLY, bot.name, mutable = true) {
                        putExtra(NotificationActionReceiver.EXTRA_BOT, bot.name)
                        putExtra(NotificationActionReceiver.EXTRA_SESSION_ID, storedSessionId)
                    },
                ).addRemoteInput(input).setAllowGeneratedReplies(true).setAuthenticationRequired(true)
                    .setSemanticAction(NotificationCompat.Action.SEMANTIC_ACTION_REPLY).build(),
            )
            .build()
        post(bot.name, BOT_ID, notification)
    }

    /**
     * New lines in the hosted room [roomId], as a group conversation titled with the room's [name]: each
     * line from its bot, with that bot's face. Stacks like a bot's messages until opened or cleared; a tap
     * opens the room.
     */
    fun postRoomMessages(roomId: String, name: String, lines: List<RoomNotice>) {
        val fresh = lines.mapNotNull { line -> line.text.toPlainText().take(MAX_PREVIEW).ifBlank { null }?.let { line.copy(text = it) } }
        if (fresh.isEmpty()) return
        val history = (unreadRoomLines[roomId].orEmpty() + fresh).takeLast(MAX_STACKED)
        unreadRoomLines[roomId] = history
        val me = Person.Builder().setName(str(R.string.notification_you)).build()
        val notification = base(CHANNEL_BOTS)
            .setContentIntent(openRoom(roomId, name))
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setStyle(
                NotificationCompat.MessagingStyle(me).setConversationTitle(name).setGroupConversation(true).also { style ->
                    history.forEach { style.addMessage(it.text, it.at, BotShortcuts.person(it.bot, it.picture)) }
                },
            )
            .setNumber(history.size)
            .setDeleteIntent(action(NotificationActionReceiver.ACTION_ROOM_CLEARED, roomId) { putExtra(EXTRA_OPEN_ROOM, roomId) })
            .build()
        post(roomId, ROOM_ID, notification)
    }

    /** The room's notification was swiped away: its stack starts over. */
    fun forgetRoom(roomId: String) {
        unreadRoomLines.remove(roomId)
    }

    fun cancelRoom(roomId: String) {
        unreadRoomLines.remove(roomId)
        manager.cancel(roomId, ROOM_ID)
    }

    /** Each room's lines shown in its notification, oldest first. */
    private val unreadRoomLines = mutableMapOf<String, List<RoomNotice>>()

    /**
     * Opens Herald like its launcher icon does. Named by the activity, not the launch intent, which names the
     * app icon's alias: picking another icon turns that alias off, and a notification posted before then would
     * open nothing.
     */
    private fun appIntent(): Intent = Intent(context, HeraldActivity::class.java)
        .setAction(Intent.ACTION_MAIN)
        .addCategory(Intent.CATEGORY_LAUNCHER)

    private fun openRoom(roomId: String, name: String): PendingIntent {
        val intent = appIntent()
            .setFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            .putExtra(EXTRA_OPEN_ROOM, roomId)
            .putExtra(EXTRA_OPEN_TITLE, name)
        return PendingIntent.getActivity(context, "room:$roomId".hashCode(), intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }

    fun cancelBot(name: String) {
        unreadBotMessages.remove(name)
        manager.cancel(name, BOT_ID)
    }

    /** The bot's notification was swiped away: its stack starts over. */
    fun forgetBot(name: String) {
        unreadBotMessages.remove(name)
    }

    /** Each bot's messages shown in its notification, oldest first, with when they came. */
    private val unreadBotMessages = mutableMapOf<String, List<Pair<String, Long>>>()

    /** Bot messages posted lately: bot and opening words → (came through push, when). */
    private val recentBotMessages = LinkedHashMap<String, Pair<Boolean, Long>>()

    /**
     * A finished run of a cron job the user follows: the job as the title, the start of what it said, and a tap
     * that opens it in the Inbox. One notification per job (a job id is only unique in its profile, [bot]), so a
     * job's next run replaces its last.
     */
    fun postCronRun(gatewayUrl: String, key: String, bot: String, job: String, title: String, text: String, failed: Boolean) {
        val body = text.toPlainText().take(MAX_PREVIEW).ifBlank { if (failed) str(R.string.notification_run_failed_text) else finished }
        val notification = base(if (failed) CHANNEL_INBOX_FAILED else CHANNEL_INBOX)
            .setContentTitle(if (failed) str(R.string.notification_job_failed, title) else title)
            .setContentText(body.lineSequence().firstOrNull { it.isNotBlank() }?.trim() ?: body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setCategory(if (failed) NotificationCompat.CATEGORY_ERROR else NotificationCompat.CATEGORY_MESSAGE)
            .setContentIntent(openInbox(key))
            // Marks the run this notification shows, which the job's next run replaces: one per run, not per job,
            // so an older run's extras can't stand in for the newer one's.
            .addAction(
                0,
                str(R.string.notification_mark_read),
                action(NotificationActionReceiver.ACTION_INBOX_READ, key + "\u0000" + gatewayUrl, data = inboxUri(gatewayUrl, key)) {
                    putExtra(EXTRA_OPEN_INBOX, key)
                    putExtra(EXTRA_INBOX_GATEWAY, gatewayUrl)
                },
            )
            // What the notification shows, kept with it: the app reads it back to take it down once that run is read.
            .addExtras(Bundle().apply {
                putString(EXTRA_OPEN_INBOX, key)
                putString(EXTRA_INBOX_GATEWAY, gatewayUrl)
            })
            .build()
        synchronized(inboxNotices) { post(InboxNotices.tag(bot, job), INBOX_ID, notification) }
    }

    /**
     * Held while an Inbox notification is posted or read back to be taken down: else a job's next run, posted under
     * the same tag between the read and the cancel, would be taken down with its last.
     */
    private val inboxNotices = Any()

    /**
     * What tells one run's Mark read apart from another's: intents that differ only in their extras are one
     * PendingIntent to Android, so two runs whose request codes collide would share the newer run's key.
     */
    private fun inboxUri(gatewayUrl: String, key: String): Uri = ("herald-inbox:" + Uri.encode("$gatewayUrl/$key")).toUri()

    /** Takes down the Inbox notifications that show one of [keys], [gatewayUrl]'s runs just read. */
    override fun runsRead(gatewayUrl: String, keys: Collection<String>) {
        if (keys.isEmpty()) return
        synchronized(inboxNotices) { cancelShowing(gatewayUrl, keys) }
    }

    private fun cancelShowing(gatewayUrl: String, keys: Collection<String>) {
        val shown = runCatching { manager.activeNotifications }.getOrDefault(emptyList())
            .filter { it.id == INBOX_ID && it.tag != null }
            .mapNotNull { posted ->
                val extras = posted.notification.extras
                val key = extras.getString(EXTRA_OPEN_INBOX) ?: return@mapNotNull null
                InboxNotice(posted.tag, extras.getString(EXTRA_INBOX_GATEWAY), key)
            }
        InboxNotices.toCancel(shown, gatewayUrl, keys).forEach { manager.cancel(it, INBOX_ID) }
    }

    private fun openInbox(key: String): PendingIntent {
        val intent = appIntent()
            .setFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            .putExtra(EXTRA_OPEN_INBOX, key)
        return PendingIntent.getActivity(context, "inbox:$key".hashCode(), intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }

    /** "Send a test" from the push setup: proof that a push got through ntfy and decrypted. */
    fun postPushTest() = post(
        null,
        PUSH_TEST_ID,
        base(CHANNEL_BOTS)
            .setContentTitle(str(R.string.notification_push_test_title))
            .setContentText(str(R.string.notification_push_test_text))
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .build(),
    )

    private fun openBot(bot: Bot, storedSessionId: String, gatewayUrl: String? = null): PendingIntent {
        val intent = appIntent()
            .setFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            .setData(openBotUri(gatewayUrl, bot.name))
            .putExtra(EXTRA_OPEN_BOT, bot.name)
            .putExtra(EXTRA_OPEN_SESSION, storedSessionId)
            .putExtra(EXTRA_OPEN_TITLE, bot.label)
        gatewayUrl?.let { intent.putExtra(EXTRA_OPEN_GATEWAY, it) }
        val requestCode = "bot:${gatewayUrl.orEmpty()}:${bot.name}".hashCode()
        return PendingIntent.getActivity(context, requestCode, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }

    /** Replaces an answered-from-the-shade notification when the answer couldn't be delivered. */
    fun postFailure(tag: String?, id: Int, message: String) = post(
        tag,
        id,
        base(CHANNEL_REQUESTS).setContentTitle(str(R.string.notification_send_failed)).setContentText(message).build(),
    )

    /** [postFailure] with one of the app's own lines. */
    fun postFailure(tag: String?, id: Int, message: Int) = postFailure(tag, id, str(message))

    /**
     * Takes down reply, bot, request and ringing-question notifications belonging to the chat on screen
     * ([sessionIds], and [botName] when it is a bot chat). Agent-placed calls, notifications for other chats,
     * hosted rooms, Inbox runs and ongoing services stay.
     */
    fun cancelChat(sessionIds: Set<String>, botName: String? = null) {
        if (sessionIds.isEmpty() && botName == null) return
        sessionIds.forEach(::cancelReply)
        botName?.let(::cancelBot)
        if (sessionIds.isNotEmpty()) {
            _ringing.value.values
                .filter { it.agent == null && it.storedSessionId in sessionIds }
                .map { it.id }
                .forEach(::stopRinging)
        }
        val active = runCatching { manager.activeNotifications }.getOrDefault(emptyList())
        for (posted in active) {
            val session = posted.notification.extras.getString(EXTRA_OPEN_SESSION) ?: continue
            if (session !in sessionIds) continue
            when (posted.id) {
                REQUEST_ID -> posted.tag?.let(::dismissRequest)
                BOT_ID -> posted.tag?.let(::cancelBot)
            }
        }
    }

    /** Tapping it opens Herald on [storedSessionId]'s chat, when the notification is about one. */
    private fun base(
        channel: String,
        storedSessionId: String? = null,
        title: String? = null,
        gatewayUrl: String? = null,
        profile: String? = null,
        profileKnown: Boolean = false,
        bot: Bot? = null,
    ) = NotificationCompat.Builder(context, channel)
        .setSmallIcon(R.drawable.ic_notification)
        .setColor(ContextCompat.getColor(context, R.color.notification_accent))
        .setContentIntent(openApp(storedSessionId, title, gatewayUrl, profile, profileKnown, bot))
        .setAutoCancel(true)

    @SuppressLint("MissingPermission") // canPost checks it.
    private fun post(tag: String?, id: Int, notification: Notification): Boolean {
        if (canPost) manager.notify(tag, id, notification)
        return canPost
    }

    private fun openApp(
        storedSessionId: String?,
        title: String?,
        gatewayUrl: String? = null,
        profile: String? = null,
        profileKnown: Boolean = false,
        bot: Bot? = null,
    ): PendingIntent {
        val intent = appIntent()
            .setFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        if (storedSessionId != null) {
            intent.applyChatDestination(storedSessionId, title, gatewayUrl, profile, profileKnown, bot)
            // Delivered to the running activity (onNewIntent) rather than just bringing its task forward.
            intent.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        // Data URI guarantees Android never collapses distinct chats, profiles, bots or gateways on hash collisions.
        val requestCode = intent.data?.toString()?.hashCode() ?: 0
        return PendingIntent.getActivity(context, requestCode, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }

    private fun Intent.applyChatDestination(
        storedSessionId: String,
        title: String?,
        gatewayUrl: String?,
        profile: String?,
        profileKnown: Boolean,
        bot: Bot?,
    ) {
        setData(openChatUri(gatewayUrl, profile, profileKnown, bot?.name, storedSessionId))
        putExtra(EXTRA_OPEN_SESSION, storedSessionId)
        putExtra(EXTRA_OPEN_TITLE, title ?: bot?.label)
        gatewayUrl?.let { putExtra(EXTRA_OPEN_GATEWAY, it) }
        if (bot != null) {
            putExtra(EXTRA_OPEN_BOT, bot.name)
        } else if (profileKnown) {
            putExtra(EXTRA_OPEN_PROFILE_KNOWN, true)
            profile?.let { putExtra(EXTRA_OPEN_PROFILE, it) }
        }
    }

    private fun openChatUri(
        gatewayUrl: String?,
        profile: String?,
        profileKnown: Boolean,
        botName: String?,
        storedSessionId: String,
    ): Uri = ("herald-open:" + Uri.encode(
        listOf(
            gatewayUrl.orEmpty(),
            if (profileKnown) "1" else "0",
            profile.orEmpty(),
            botName.orEmpty(),
            storedSessionId,
        ).joinToString("/"),
    )).toUri()

    private fun openBotUri(gatewayUrl: String?, botName: String): Uri =
        ("herald-open:bot/" + Uri.encode("${gatewayUrl.orEmpty()}/$botName")).toUri()

    private fun action(name: String, key: String, mutable: Boolean = false, data: Uri? = null, extras: Intent.() -> Unit = {}): PendingIntent {
        val intent = Intent(context, NotificationActionReceiver::class.java).setAction(name).setData(data).apply(extras)
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or if (mutable) PendingIntent.FLAG_MUTABLE else PendingIntent.FLAG_IMMUTABLE
        return PendingIntent.getBroadcast(context, (name + key).hashCode(), intent, flags)
    }

    companion object {
        const val WORKING_ID = 1
        const val REPLY_ID = 2
        const val REQUEST_ID = 3
        const val BOT_ID = 4
        const val PUSH_TEST_ID = 5
        const val ROOM_ID = 6
        const val VOICE_ID = 7
        const val INBOX_ID = 8

        /** On the launch intent of an Inbox notification: the run's key ([dev.hermeskotlin.core.inbox.InboxRun.key]). */
        const val EXTRA_OPEN_INBOX = "open_inbox"

        /** With [EXTRA_OPEN_INBOX] on an Inbox notification's Mark read, and in its extras: the gateway the run is of. */
        const val EXTRA_INBOX_GATEWAY = "inbox_gateway"
        const val CALL_ID = 9
        const val READ_ALOUD_ID = 10
        const val SIGN_IN_ID = 11

        /** On an Answer's launch intent: the request whose call was answered. */
        const val EXTRA_ANSWERED_CALL = "answered_call"

        /** How long a call rings before it becomes the usual notification. */
        const val RING_MS = 45_000L

        /** On the launch intent of a room's notification: the hosted room's id (its name in [EXTRA_OPEN_TITLE]). */
        const val EXTRA_OPEN_ROOM = "open_room"

        /** On the launch intent of a notification about a chat: that chat's stored session id, and its title. */
        const val EXTRA_OPEN_SESSION = "open_session_id"
        const val EXTRA_OPEN_TITLE = "open_session_title"

        /** On the launch intent of a notification about a chat: the gateway and profile it belongs to. */
        const val EXTRA_OPEN_GATEWAY = "open_gateway_url"
        const val EXTRA_OPEN_PROFILE = "open_profile"
        const val EXTRA_OPEN_PROFILE_KNOWN = "open_profile_known"

        /** On the launch intent of a bot's notification or shortcut: the bot's profile. */
        const val EXTRA_OPEN_BOT = "open_bot"

        private const val CHANNEL_WORKING_OLD = "working"
        private const val LIVE_UPDATE_ID = 73
        private const val CHANNEL_LIVE_UPDATE = "live_update"
        private const val CHANNEL_CONNECTION = "connection"
        private const val CHANNEL_REQUESTS = "requests"
        private const val CHANNEL_REPLIES = "replies"
        private const val CHANNEL_BOTS = "bots"
        private const val CHANNEL_VOICE = "voice"
        private const val CHANNEL_INBOX = "inbox"
        private const val CHANNEL_INBOX_FAILED = "inbox_failed"

        /** Read by PhoneToolAccess too, to tell whether calls can ring. */
        private const val CHANNEL_CALLS = "calls"
        private const val RING_GRACE_MS = 5_000L

        /** A call from the agent's id, apart from the gateway's request ids. */
        private const val AGENT_CALL_PREFIX = "agent-call-"

        /** As much of the agent's reason as the call shows; Hermes says all of it on the line. */
        private const val MAX_CALL_REASON = 160
        private const val MAX_RANG = 200
        private const val ACTION_ANSWER = "answer"
        private const val ACTION_RING = "ring"
        private val RING_VIBRATION = longArrayOf(0, 800, 600, 800, 600, 800, 1_600)
        private const val MAX_PREVIEW = 2_000
        private const val MAX_STACKED = 6
        private const val DEDUPE_PREFIX = 200
        private const val DEDUPE_WINDOW_MS = 10 * 60_000L
    }
}

private val ApprovalChoice.label: Int
    get() = when (this) {
        ApprovalChoice.Once -> R.string.notification_allow_once
        ApprovalChoice.Session -> R.string.notification_allow_session
        ApprovalChoice.Always -> R.string.notification_allow_always
        ApprovalChoice.Deny -> R.string.notification_deny
    }

/** A Markdown picture, `![caption](url)`. */
private val MARKDOWN_IMAGE = Regex("!\\[[^]]*]\\([^)]+\\)")

private const val COMPACT_LIMIT = 200
private val MARKDOWN_LINK = Regex("!?\\[([^]]*)]\\([^)]*\\)")

/** A later paragraph can give the result of a long turn. Inspect fences before flattening the Markdown. */
private fun String.replyLead(preview: String): String? {
    if (preview.length <= COMPACT_LIMIT) return null
    val text = stripGeneratedImageCacheEchoes(extractReplyMedia(this).first).trim()
    if (text.isEmpty()) return null
    return findReplyLead(text, COMPACT_LIMIT, format = String::toPlainText)
}

/** Markdown reads badly in the shade; keep the words, drop the markup. */
internal fun String.toPlainText(): String = this
    .replace(Regex("```[^\\n]*\\n?"), "")
    .replace(Regex("(?m)^#{1,6}\\s+"), "")
    .replace(Regex("(\\*\\*|__)(.+?)\\1"), "$2")
    .replace(Regex("`([^`]+)`"), "$1")
    .replace(MARKDOWN_LINK, "$1")
    .replace(Regex("\\n{3,}"), "\n\n")
    .trim()
