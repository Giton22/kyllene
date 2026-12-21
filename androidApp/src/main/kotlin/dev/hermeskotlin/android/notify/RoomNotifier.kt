package dev.hermeskotlin.android.notify

import dev.hermeskotlin.core.bots.Bot
import dev.hermeskotlin.core.connection.ConnectionState
import dev.hermeskotlin.core.connection.GatewayConnection
import dev.hermeskotlin.core.rooms.RoomsApi
import dev.hermeskotlin.core.rooms.roomNewLines
import dev.hermeskotlin.core.rooms.roomOfTurnSession
import dev.hermeskotlin.core.rpc.RpcException
import dev.hermeskotlin.core.settings.AppSettings
import dev.hermeskotlin.core.settings.SettingsStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Tells the user when bots write in a hosted room while Herald is out of sight, one group conversation
 * per room. The gateway sends no room events on the socket, so this reads the room list every
 * [POLL_MS] (backing off to [IDLE_POLL_MS] while [GatewayConnection.idle]) and, for a room that moved on,
 * the new part of its log. On going out of sight it first takes stock without telling, so only what comes
 * after notifies. Like [BotNotifier] it only hears anything while the socket is up: in the background,
 * while a turn runs or Notifications anywhere keeps Herald up. Push doesn't carry room lines, so off the
 * gateway's network rooms stay quiet.
 */
class RoomNotifier(
    private val api: RoomsApi,
    private val connection: GatewayConnection,
    private val visibility: AppVisibility,
    private val settings: SettingsStore,
    private val notifications: ChatNotifications,
    private val bots: BotNotifier,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
    private val pollMs: Long = POLL_MS,
    private val idlePollMs: Long = IDLE_POLL_MS,
) {
    /** Each room's newest log seq as last read here, so only lines after it notify. */
    private val notified = mutableMapOf<String, Int>()

    /** The gateway's rooms as last read, by id. */
    @Volatile
    private var roomIds: Set<String> = emptySet()

    /**
     * Whether the chat titled [title] is a room member's turn (the gateway runs each as a session). Its
     * reply is the room's line, told by this notifier, so the chat's own reply notification stays quiet.
     */
    fun isRoomTurn(title: String?): Boolean = roomOfTurnSession(title, roomIds) != null

    /** Whether this stretch out of sight has taken stock yet: only after that does anything notify. */
    private var stockTaken = false

    private enum class CheckResult { Ok, Failed, Unsupported }

    fun start() {
        val wantsReplies = settings.settings.filterNotNull().map { it.notifyReplies }.distinctUntilChanged()
        // Back in sight (or with reply notifications off), the next stretch out of sight takes stock anew.
        scope.launch {
            combine(visibility.visible, wantsReplies) { shown, wants -> shown || !wants }
                .distinctUntilChanged()
                .collect { reset ->
                    if (reset) {
                        notified.clear()
                        stockTaken = false
                    }
                }
        }
        scope.launch {
            combine(connection.state, visibility.visible, wantsReplies) { state, shown, wants ->
                (state as? ConnectionState.Connected)?.takeIf { !shown && wants }
            }
                .distinctUntilChanged()
                .collectLatest { connected ->
                    if (connected == null) return@collectLatest
                    // A reconnect out of sight carries on from the marks it had, so lines written while the
                    // socket was down still notify; only a stock-take that went through starts the telling.
                    while (true) {
                        val outcome = if (stockTaken) check(notify = true) else check(notify = false).also {
                            if (it == CheckResult.Ok) stockTaken = true
                        }
                        if (outcome == CheckResult.Unsupported) return@collectLatest
                        waitForNextPoll()
                    }
                }
        }
    }

    private suspend fun waitForNextPoll() {
        while (true) {
            val idle = connection.idle.value
            val interval = if (idle) idlePollMs else pollMs
            val changed = withTimeoutOrNull(interval) { connection.idle.first { it != idle } } != null
            // Going idle starts the longer wait without polling right away; leaving idle polls now.
            if (!changed || !connection.idle.value) return
        }
    }

    /** Reads the rooms, and with [notify] tells their new lines. */
    private suspend fun check(notify: Boolean): CheckResult {
        val rooms = try {
            api.list()
        } catch (e: CancellationException) {
            throw e
        } catch (e: RpcException) {
            return if (e.code == METHOD_NOT_FOUND || UNKNOWN_METHOD.containsMatchIn(e.message)) CheckResult.Unsupported else CheckResult.Failed
        } catch (_: Exception) {
            // A failed read, or the socket dropping: nothing to tell.
            return CheckResult.Failed
        }
        roomIds = rooms.mapTo(HashSet()) { it.roomId }
        val prefs = settings.settings.value ?: AppSettings()
        for (room in rooms) {
            val latest = room.latestSeq ?: continue
            if (!notify || !prefs.notifyReplies) {
                notified[room.roomId] = latest
                continue
            }
            // A room that appeared since stock was taken (made on another device) is new from its start.
            val since = notified[room.roomId] ?: 0
            if (latest <= since) continue
            val page = try {
                api.log(room.roomId, sinceSeq = since, limit = MAX_READ)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // The mark stays, so the next check tries these lines again.
                continue
            }
            val lines = roomNewLines(page.events, room.members, since).map { line ->
                val profile = line.member?.profile ?: line.memberId
                val bot = bots.knownBot(profile) ?: Bot(name = profile, displayName = line.member?.displayName)
                RoomNotice(bot, bots.picture(bot), line.text, (line.createdAt * 1000).toLong())
            }
            if (lines.isNotEmpty()) notifications.postRoomMessages(room.roomId, room.name, lines)
            // Up to what was read: a busier stretch than one read tells the rest next time.
            notified[room.roomId] = if (page.events.isEmpty()) latest else page.cursor
        }
        return CheckResult.Ok
    }

    private companion object {
        /** How often the rooms are read while Herald is out of sight but not idle; rooms send no event to wait on. */
        const val POLL_MS = 30_000L

        /** Backed-off room poll while the phone is idle. */
        const val IDLE_POLL_MS = 120_000L

        /** Events read per room per check; a busier stretch notifies about its first part, stacked. */
        const val MAX_READ = 50

        /** Standard JSON-RPC error code for an unknown method. */
        const val METHOD_NOT_FOUND = -32601

        val UNKNOWN_METHOD = Regex("method not found|unknown method|no handler", RegexOption.IGNORE_CASE)
    }
}
