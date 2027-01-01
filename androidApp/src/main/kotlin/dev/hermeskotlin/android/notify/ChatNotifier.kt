package dev.hermeskotlin.android.notify

import dev.hermeskotlin.core.chat.ChatHost
import dev.hermeskotlin.core.chat.newFinishedReply
import dev.hermeskotlin.core.chat.ChatSession
import dev.hermeskotlin.core.chat.ChatState
import dev.hermeskotlin.core.chat.TurnOutcome
import dev.hermeskotlin.core.connection.ConnectionState
import dev.hermeskotlin.core.connection.GatewayConnection
import dev.hermeskotlin.core.phone.ringsForAnswers
import dev.hermeskotlin.core.settings.AppSettings
import dev.hermeskotlin.core.settings.SettingsStore
import dev.hermeskotlin.ui.VisibleConversation
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlin.reflect.KClass

/**
 * Turns the open chat's state into Android notifications: the foreground [ChatService] (with its one quiet
 * line) while a turn runs, a heads-up for every question the agent asks, and the reply when a turn ends. Requests and
 * replies are only posted while the app is out of sight, and cleared when it comes back.
 *
 * Runs on the main thread, so its own starts and stops of the service and its notification can't race. Android's start of
 * the service can: [ChatServiceKeeper] never stops one that isn't in the foreground yet, which would be a crash.
 */
class ChatNotifier(
    private val keeper: ChatServiceKeeper,
    private val host: ChatHost,
    private val settings: SettingsStore,
    private val visibility: AppVisibility,
    private val notifications: ChatNotifications,
    private val connection: GatewayConnection,
    private val bots: BotNotifier,
    private val liveUpdates: LiveUpdateNotifier,
    /** Something outside the open chat needs the connection now: the watch's turn ([WatchRelay.busy]). */
    private val outsideWork: StateFlow<Boolean> = MutableStateFlow(false),
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
) {
    private val service get() = keeper.hold

    fun start() {
        liveUpdates.start(scope)
        scope.launch {
            combine(host.session, settings.settings, outsideWork) { session, prefs, outside -> Triple(session, prefs?.keepsProcessUp == true, outside) }
                .distinctUntilChanged()
                .collectLatest { (session, stay, outside) ->
                    when {
                        session != null -> follow(session)
                        // No chat open (the app started in the background after an update or reboot):
                        // Notifications anywhere still needs the process up, for its ntfy stream, and a watch turn the socket.
                        stay || outside -> keepConnected()
                        else -> service.release()
                    }
                }
        }
        scope.launch {
            combine(visibility.visible, visibility.conversation) { visible, shown ->
                if (visible) shown else VisibleConversation.None
            }.distinctUntilChanged().collect { shown ->
                when (shown) {
                    VisibleConversation.None -> Unit
                    is VisibleConversation.Chat -> {
                        val botName = shown.botName ?: shown.sessionIds.firstNotNullOfOrNull { bots.botWithChat(it)?.name }
                        notifications.cancelChat(shown.sessionIds, botName)
                    }
                    is VisibleConversation.Room -> notifications.cancelRoom(shown.roomId)
                }
            }
        }
    }

    private suspend fun follow(session: ChatSession) = coroutineScope {
        val notified = mutableSetOf<String>()
        var previous: ChatState? = null
        // The chat when the turn now running began: what a finished reply is new against.
        var turnStart: ChatState? = null
        var shown: Shown? = null
        try {
            val sight = combine(visibility.visible, visibility.conversation, ::Pair)
            combine(session.state, sight, settings.settings, connection.state, outsideWork) { state, (visible, conversation), stored, link, outside ->
                Quad(state, visible, conversation, stored) to (link to outside)
            }.collect { (quad, extra) ->
                val (state, visible, conversation, stored) = quad
                val (link, outside) = extra
                val prefs = stored ?: AppSettings()

                // Each change is a chance to start it: Android refuses while the app is in the background.
                val wanted = state.running || prefs.keepsProcessUp || outside
                if (wanted && !service.wanted) {
                    service.hold()
                    // The service shows the notification as it is when it starts.
                    shown = Shown(link::class, prefs.pushAnywhere)
                }
                if (!wanted) service.release()
                // Its line says only whether Herald is connected, so it changes with the link, never with a turn.
                val now = Shown(link::class, prefs.pushAnywhere)
                if (service.wanted && now != shown) {
                    notifications.postOngoing(link, prefs.pushAnywhere)
                    shown = now
                }

                // Only what was actually posted counts: a question that came in while this chat was on screen
                // still needs its notification once Herald leaves sight. Only when this chat is actually on screen
                // are its request notifications taken down; opening the chat list or another chat leaves them up.
                val chatVisible = visible && isSessionVisible(state, conversation)
                if (chatVisible) {
                    notified.forEach(notifications::dismissRequest)
                    notified.clear()
                } else if (!visible && prefs.notifyRequests) {
                    val bot = state.storedSessionId?.let(bots::botWithChat)
                    for (request in state.inputRequests) {
                        if (request.id in notified) continue
                        if (notifications.isRequestActive(request.id)) {
                            notified.add(request.id)
                        } else if (notifications.postRequest(
                                state.storedSessionId,
                                bot?.label ?: state.title,
                                request,
                                prefs.ringsForAnswers,
                                prefs.phoneRingsTalk,
                                gatewayUrl = session.gateway.value,
                                profile = session.profile,
                                profileKnown = true,
                                bot = bot,
                            )
                        ) {
                            notified.add(request.id)
                        }
                    }
                }
                val open = state.inputRequests.mapTo(HashSet()) { it.id }
                notified.filter { it !in open }.forEach {
                    notified.remove(it)
                    notifications.cancelRequest(it)
                }

                if (state.running && previous?.running != true) turnStart = state
                val storedId = state.storedSessionId
                if (storedId != null) {
                    if (state.running && previous?.running == false) notifications.cancelReply(storedId)
                    if (previous?.running == true && !state.running && !visible && prefs.notifyReplies) {
                        val reply = state.newFinishedReply(turnStart, previous)
                        if (reply != null && reply.outcome != TurnOutcome.Interrupted) {
                            val failed = reply.outcome == TurnOutcome.Error
                            val text = if (failed) reply.error ?: reply.text else reply.text
                            // A bot's chat is the bot talking: its face and name, not "Bot Chat".
                            val bot = bots.botWithChat(storedId)
                            if (bot != null && !failed) {
                                notifications.postBotMessage(bot, bots.picture(bot), storedId, text, gatewayUrl = session.gateway.value)
                            } else {
                                notifications.postReply(
                                    storedId,
                                    bot?.label ?: state.title,
                                    text,
                                    failed,
                                    gatewayUrl = session.gateway.value,
                                    profile = session.profile,
                                    profileKnown = true,
                                    bot = bot,
                                )
                            }
                        }
                    }
                }
                previous = state
            }
        } finally {
            // Only clear this chat's request notifications when no chat is open any more (e.g. sign-out).
            // Switching to another chat leaves this chat's unread notifications in the shade.
            if (host.session.value == null) {
                notified.forEach(notifications::cancelRequest)
            }
        }
    }

    private fun isSessionVisible(state: ChatState, conversation: VisibleConversation): Boolean {
        val chat = conversation as? VisibleConversation.Chat ?: return false
        val storedId = state.storedSessionId
        if (storedId != null) return storedId in chat.sessionIds
        return chat.sessionIds.isEmpty() && chat.botName == null
    }

    private suspend fun keepConnected() {
        service.hold()
        combine(connection.state, settings.settings) { state, prefs -> state to (prefs?.pushAnywhere == true) }
            .distinctUntilChanged()
            .collect { (state, push) -> if (service.wanted) notifications.postOngoing(state, push) }
    }

    /**
     * Starts the service now, from a caller Android lets start one (the watch's message as it's delivered);
     * the usual rules stop it again once nothing needs it. Main thread only.
     */
    fun startServiceNow() {
        service.hold()
    }

    /** Notifications anywhere holds the ntfy stream, which needs the process alive between turns too. */
    private val AppSettings.keepsProcessUp: Boolean get() = pushAnywhere

    private data class Quad(val state: ChatState, val visible: Boolean, val conversation: VisibleConversation, val settings: AppSettings?)

    /** What the ongoing notification says: it's posted again only when this changes. */
    private data class Shown(val link: KClass<*>, val push: Boolean)
}
