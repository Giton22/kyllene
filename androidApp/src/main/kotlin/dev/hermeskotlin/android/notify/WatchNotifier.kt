package dev.hermeskotlin.android.notify

import dev.hermeskotlin.core.chat.ChatHost
import dev.hermeskotlin.core.chat.SessionWatcher
import dev.hermeskotlin.core.chat.TurnOutcome
import dev.hermeskotlin.core.chat.WatchedTurnEnd
import dev.hermeskotlin.core.phone.ringsForAnswers
import dev.hermeskotlin.core.sessions.ActiveSessions
import dev.hermeskotlin.core.settings.AppSettings
import dev.hermeskotlin.core.settings.SettingsStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.transformLatest
import kotlinx.coroutines.launch

/**
 * Notifies for the chats [SessionWatcher] follows: those running on the gateway that aren't open here,
 * turns started on Desktop or the CLI included. Same rules as [ChatNotifier] for the open chat: a heads-up
 * for each approval or question, the reply when a turn ends, posted only while the app is out of sight (or,
 * with "Notify for other chats while Kyllene is open", in sight too) and only as the settings allow. The open chat and bot chats are left to their own notifiers.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class WatchNotifier(
    private val watcher: SessionWatcher,
    private val host: ChatHost,
    private val active: ActiveSessions,
    private val settings: SettingsStore,
    private val visibility: AppVisibility,
    private val notifications: ChatNotifications,
    private val bots: BotNotifier,
    private val rooms: RoomNotifier,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    fun start() {
        scope.launch {
            visibility.visible.collect { visible -> active.inBackground = !visible }
        }
        scope.launch {
            // Attaching keeps a chat loaded on the gateway until the socket closes, so only while something here
            // would notify for it, and only once Kyllene has stayed out of sight a while: a quick switch to another
            // app attaches nothing. A request asked meanwhile still comes with the attach. Read again on each
            // change, so permission granted in system settings counts on the way back.
            // In sight with notifications for other chats on, they're attached at once: the user is there to see them.
            combine(visibility.visible, settings.settings) { visible, prefs ->
                val wants = prefs ?: AppSettings()
                val on = (!visible || wants.notifyOtherChatsInApp) && (wants.notifyRequests || wants.notifyReplies) && notifications.canPost
                on to visible
            }.transformLatest { (on, visible) ->
                if (on && !visible) delay(FOLLOW_AFTER_MS)
                emit(on)
            }.collect(watcher::follow)
        }
        scope.launch {
            // A new turn there makes the last reply old news, as ChatNotifier does for the open chat.
            watcher.turnStarts.collect(notifications::cancelReply)
        }
        scope.launch {
            // Only what was actually posted counts, as in ChatNotifier.
            val notified = mutableSetOf<String>()
            // Posted, then taken down as Kyllene came into sight: the user is here and has seen them, so they aren't
            // posted again while Kyllene stays in sight, even with notifications for other chats on.
            val takenDown = mutableSetOf<String>()
            var wasVisible = visibility.visible.value
            combine(watcher.chats, visibility.visible, settings.settings) { chats, visible, prefs -> Triple(chats, visible, prefs ?: AppSettings()) }
                .collect { (chats, visible, prefs) ->
                    // Coming into sight, ChatNotifier takes every notification down. What this kept as posted is gone
                    // from the shade, so it's forgotten too: requests still waiting are posted again on leaving Kyllene.
                    // Not now: ChatNotifier's clearing may run after, and take them down.
                    val cameIntoSight = visible && !wasVisible
                    wasVisible = visible
                    if (cameIntoSight) {
                        takenDown += notified
                        notified.clear()
                        return@collect
                    }
                    if (!visible) takenDown.clear()
                    val open = openChat()
                    val side = host.sideChats.value
                    val waiting = chats.values.filter { it.storedId != open && it.storedId !in side && bots.botWithChat(it.storedId) == null }
                    if (visible && !prefs.notifyOtherChatsInApp) {
                        // Coming into sight, ChatNotifier took them down already; the setting turned off in sight,
                        // they'd stay in the shade for good, forgotten here, so they go now either way.
                        notified.forEach(notifications::cancelRequest)
                        notified.clear()
                    } else if (prefs.notifyRequests) {
                        for (chat in waiting) {
                            for (request in chat.requests) {
                                if (request.id in takenDown) continue
                                if (request.id !in notified && notifications.postRequest(chat.storedId, chat.title.ifBlank { null }, request, prefs.ringsForAnswers, prefs.phoneRingsTalk)) notified.add(request.id)
                            }
                        }
                    }
                    // Answered (here or elsewhere), withdrawn, or the turn is over: its notification goes.
                    val stillOpen = waiting.flatMapTo(HashSet()) { chat -> chat.requests.map { it.id } }
                    // Every chat's, the open one's too: opening that chat and leaving it again doesn't make one new.
                    takenDown.retainAll(chats.values.flatMapTo(HashSet()) { chat -> chat.requests.map { it.id } })
                    notified.filter { it !in stillOpen }.forEach {
                        notified.remove(it)
                        notifications.cancelRequest(it)
                    }
                }
        }
        scope.launch {
            watcher.turnEnds.collect { end ->
                val prefs = settings.settings.value ?: AppSettings()
                deliverWatchedTurnEnd(
                    end = end,
                    visible = visibility.visible.value,
                    prefs = prefs,
                    openChat = openChat(),
                    sideChats = host.sideChats.value,
                    botChat = bots.botWithChat(end.storedId) != null,
                    // A room member's turn: its reply is the room's line, which RoomNotifier tells.
                    roomTurn = rooms.isRoomTurn(end.title),
                    notifications = notifications,
                )
            }
        }
    }

    private fun openChat(): String? = host.session.value?.state?.value?.storedSessionId

    private companion object {
        /** How long Kyllene stays out of sight before running chats are attached. */
        const val FOLLOW_AFTER_MS = 15_000L
    }
}

private val WatchedTurnEnd.failed: Boolean get() = outcome == TurnOutcome.Error

/**
 * What a watched turn's notification says. Null for the synthetic end emitted when a chat was listed running
 * but its turn ended before this socket attached: its reply wasn't at hand, so it isn't told.
 */
internal fun WatchedTurnEnd.replyText(): String? = if (failed) error ?: text.orEmpty() else text

/**
 * Tells [end] unless the settings, open chat, bot or room leave it to another notifier. A synthetic end without
 * a reply at hand is skipped rather than posting a generic "Finished.".
 */
internal fun deliverWatchedTurnEnd(
    end: WatchedTurnEnd,
    visible: Boolean,
    prefs: AppSettings,
    openChat: String?,
    sideChats: Set<String>,
    botChat: Boolean,
    roomTurn: Boolean,
    notifications: ChatNotifications,
) {
    if (visible && !prefs.notifyOtherChatsInApp || !prefs.notifyReplies) return
    if (end.outcome == TurnOutcome.Interrupted || end.storedId == openChat || end.storedId in sideChats) return
    if (botChat || roomTurn) return
    val words = end.replyText() ?: return
    notifications.postReply(end.storedId, end.title.ifBlank { null }, words, end.failed)
}
