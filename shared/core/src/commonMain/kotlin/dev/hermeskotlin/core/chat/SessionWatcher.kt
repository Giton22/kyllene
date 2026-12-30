package dev.hermeskotlin.core.chat

import dev.hermeskotlin.core.bots.BotsApi
import dev.hermeskotlin.core.connection.ConnectionState
import dev.hermeskotlin.core.connection.GatewayConnection
import dev.hermeskotlin.core.gateway.GatewayUrl
import dev.hermeskotlin.core.rpc.GatewayEvent
import dev.hermeskotlin.core.rpc.JsonRpcClient
import dev.hermeskotlin.core.rpc.RpcException
import dev.hermeskotlin.core.rpc.ServerRequest
import dev.hermeskotlin.core.sessions.ActiveSessions
import dev.hermeskotlin.core.sessions.CRON_SOURCE
import dev.hermeskotlin.core.sessions.LiveSession
import dev.hermeskotlin.core.sessions.LiveSessions
import dev.hermeskotlin.core.sessions.LiveStatus
import io.ktor.util.date.getTimeMillis
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.concurrent.Volatile

/**
 * A chat this phone watches without having it open: what it's called, and the requests it waits on.
 * [arrivals] says when each request came (epoch ms), so one answered on another client can be dropped.
 */
data class WatchedChat(
    val storedId: String,
    val runtimeId: String,
    val title: String,
    val requests: List<InputRequest> = emptyList(),
    internal val arrivals: Map<String, Long> = emptyMap(),
    val profile: String? = null,
    internal val gateway: GatewayUrl? = null,
    val launchScope: Boolean = false,
    /** What started the chat, as the active list says ([LiveSession.source]). */
    val source: String? = null,
    /** The name of the profile it is of, the launch profile's too, as the gateway says it for this chat. Null until it did. */
    internal val owner: String? = null,
) {
    /**
     * A scheduled job's run. Its result goes where the job delivers it (the Inbox, a chat), so its turn ending
     * isn't told here; an approval it waits on still is.
     */
    val scheduled: Boolean get() = source == CRON_SOURCE
}

/** A watched chat's turn ended: its reply's [text] (null: not known), or [error] when it failed. */
data class WatchedTurnEnd(val storedId: String, val title: String, val text: String?, val outcome: TurnOutcome, val error: String?)

/**
 * Follows the chats running on the gateway that this phone doesn't have open, so their approvals,
 * questions and finished replies can notify. The gateway sends a session's events and requests only to
 * the sockets attached to it, so each chat that [ActiveSessions] lists as running is attached with
 * `session.activate`. That call attaches only to a live session, by its runtime id: it never builds a
 * session, and another client attached to it keeps its own events (the gateway fans them out).
 *
 * It never calls `session.close`, which would end the session for every client, and the gateway has no
 * way to detach one socket. So a chat stays watched until the socket closes, and at most [maxWatched] are
 * attached on one socket. Skipped: the open chat (it notifies for itself) and bot chats (bot messages
 * notify through `sessions.changed`). A scheduled job's run is attached for its requests, but its turn
 * ending isn't told: that's the job's delivery, not a reply ([WatchedChat.scheduled]).
 *
 * An attached socket also keeps the session loaded: the gateway unloads a session only once no socket is
 * on it. So chats are attached only while [follow] is on, that is while something would notify for them;
 * in sight, the list's live statuses come from [ActiveSessions] alone.
 *
 * Works only while the socket is up: in sight, while a turn runs, or with Notifications anywhere.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SessionWatcher(
    private val connection: GatewayConnection,
    private val host: ChatHost,
    private val active: ActiveSessions,
    private val attention: AttentionTracker,
    scope: CoroutineScope,
    private val maxWatched: Int = MAX_WATCHED,
    private val clock: () -> Long = { getTimeMillis() },
    /** The profile a gateway runs as, by its name; null when it doesn't say. */
    private val launchProfile: suspend (GatewayUrl) -> String? = { null },
) {
    private val _chats = MutableStateFlow<Map<String, WatchedChat>>(emptyMap())

    /** The watched chats by stored session id. */
    val chats: StateFlow<Map<String, WatchedChat>> = _chats.asStateFlow()

    /** The profile an older gateway last said it runs as: its list of what runs doesn't tell that one's chats from the others'. */
    @Volatile private var launchedAs: Pair<GatewayUrl, String>? = null

    private val _turnEnds = MutableSharedFlow<WatchedTurnEnd>(extraBufferCapacity = 16)
    val turnEnds: SharedFlow<WatchedTurnEnd> = _turnEnds.asSharedFlow()

    private val _turnStarts = MutableSharedFlow<String>(extraBufferCapacity = 16)

    /** A watched chat's stored id each time a turn starts there: its last reply is no longer the news. */
    val turnStarts: SharedFlow<String> = _turnStarts.asSharedFlow()

    private val following = MutableStateFlow(false)

    /**
     * Whether running chats are attached now; off until a notifier turns it on. Off, none is newly attached,
     * and those attached stay (no detach).
     */
    fun follow(on: Boolean) {
        following.value = on
    }

    init {
        scope.launch {
            connection.state.map { state ->
                when (state) {
                    is ConnectionState.Connected -> state
                    is ConnectionState.Connecting, is ConnectionState.Reconnecting -> BETWEEN_SOCKETS
                    else -> null
                }
            }.distinctUntilChanged().collectLatest { link ->
                when (link) {
                    // A new socket is attached to nothing, so each chat is attached again. What was watched stays
                    // meanwhile: a request still waiting keeps its notification (no second heads-up), and a reply
                    // still reaches a chat whose turn ended while the socket was down.
                    is ConnectionState.Connected -> watch(link)
                    BETWEEN_SOCKETS -> Unit
                    // Signed out, or nothing to retry: nothing is watched.
                    else -> _chats.value = emptyMap()
                }
            }
        }
        scope.launch {
            // Both hear a watched chat's requests once it's open, but only the open chat sees its answer there.
            // Gone from the chat still open means answered (or withdrawn); switching chats isn't an answer.
            var shownIn: String? = null
            var shown = emptySet<String>()
            host.session.flatMapLatest { it?.state ?: flowOf(null) }.collect { state ->
                val storedId = state?.storedSessionId
                val now = state?.inputRequests.orEmpty().mapTo(HashSet()) { it.id }
                if (storedId != null && storedId == shownIn) (shown - now).forEach(::drop)
                shownIn = storedId
                shown = now
            }
        }
    }

    /**
     * Whose chat [id] is: the open one, a watched one, or the one that [row] lists as live, attached or not. Null when that
     * isn't known.
     */
    fun origin(id: String, row: LiveSession? = null): ChatOrigin? {
        host.session.value?.takeIf { it.state.value.storedSessionId == id }?.let { return it.originOf(id) }
        // Another profile's chat of this id may be the watched one.
        val chat = _chats.value[id]?.takeIf { row == null || it.profile == row.profile && (it.launchScope || it.runtimeId == row.runtimeId) }
        val socket = connection.state.value as? ConnectionState.Connected
        val gateway = chat?.gateway ?: socket?.gateway?.takeIf { row != null } ?: return null
        val name = chat?.profile ?: chat?.owner ?: row?.profile ?: row?.owner
        val launch = chat?.launchScope ?: (name == null && socket?.client?.sessionAuthority == true)
        if (name == null && !launch) return null
        return ChatOrigin(StoredChat(gateway, name, id), launch = launch || launchedAs == gateway to name)
    }

    /** The watched chat waiting on [requestId], with the request. */
    fun find(requestId: String): Pair<WatchedChat, InputRequest>? =
        _chats.value.values.firstNotNullOfOrNull { chat -> chat.requests.firstOrNull { it.id == requestId }?.let { chat to it } }

    /** The watched chat with this stored or runtime id, on the gateway that listed it. */
    fun findForCall(gateway: GatewayUrl, id: String): WatchedChat? =
        _chats.value.values.singleOrNull { it.gateway == gateway && (it.storedId == id || it.runtimeId == id) }

    /** Sends [result] as the answer to [requestId] (see [InputAnswers]). False when it couldn't go out. */
    suspend fun answer(requestId: String, result: JsonObject): Boolean {
        val client = connectedClient() ?: return false
        val found = find(requestId)
        return try {
            val delivery = found?.second?.delivery
            val method = found?.second?.let(InputRequest::respondMethod)
            if (delivery is InputRequestDelivery.PendingControl && method != null) {
                val base = InputRequest.pendingControlParams(found.second, found.first.runtimeId, result)
                val params = if (client.sessionAuthority && found.first.profile != null && "profile" !in base) {
                    buildJsonObject {
                        base.forEach { (k, v) -> put(k, v) }
                        put("profile", found.first.profile)
                    }
                } else {
                    base
                }
                client.request(method, params)
            } else {
                val payload = found?.second?.let { InputRequest.serverRequestResult(it, result) } ?: result
                client.respond(requestId, payload)
            }
            drop(requestId)
            attention.answered(requestId)
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            false
        }
    }

    /** Sends [text] as the next prompt in the watched chat [storedId]. False when it isn't watched or couldn't go out. */
    suspend fun reply(storedId: String, text: String): Boolean {
        val chat = _chats.value[storedId] ?: return false
        val client = connectedClient() ?: return false
        return try {
            client.request(
                "prompt.submit",
                buildJsonObject {
                    put("session_id", chat.runtimeId)
                    put("text", text)
                    if (client.sessionAuthority) chat.profile?.let { put("profile", it) }
                },
            )
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            false
        }
    }

    private suspend fun watch(socket: ConnectionState.Connected): Unit = coroutineScope {
        val (client, _, gateway) = socket
        launch { client.serverRequests.collect(::onRequest) }
        launch { client.events.collect(::onEvent) }
        if (!client.sessionAuthority) launch { launchProfile(gateway)?.let { launchedAs = gateway to it } }
        // The session authority's runtime ids outlast it, so by one of before the launch profile may have been another.
        else _chats.update { all -> all.mapValues { (_, chat) -> chat.copy(owner = null) } }
        // Stored ids attached (or being attached) on this socket. Only this collector touches it.
        val attached = mutableSetOf<String>()
        combine(active.live, following) { live, on -> live to on }.collect { (live, on) ->
            if (!live.belongsTo(client)) return@collect
            val openId = host.session.value?.state?.value?.storedSessionId
            val side = host.sideChats.value
            for ((storedId, row) in live.rows) {
                if (!row.status.running || storedId == openId || storedId in side || row.title == BotsApi.BOT_CHAT_TITLE) continue
                // Compressing a chat goes on in a new stored session on the same runtime: the same chat, renamed.
                _chats.value.values.firstOrNull {
                    it.gateway == gateway && it.runtimeId == row.runtimeId && it.storedId != storedId
                }?.let { old ->
                    _chats.update { all ->
                        val chat = all[old.storedId] ?: return@update all
                        val profile = row.profile ?: chat.profile
                        all - old.storedId + (storedId to chat.copy(
                            storedId = storedId, profile = profile, launchScope = client.sessionAuthority && profile == null,
                        ))
                    }
                    val profile = row.profile ?: old.profile
                    attention.watched(
                        row.runtimeId, storedId, row.status.running, emptyList(), profile, profileKnown = client.sessionAuthority || profile != null,
                    )
                    if (attached.remove(old.storedId)) attached += storedId
                }
                // Read for each chat: following may stop while an earlier attach waits on its reply.
                if (!on || !following.value || storedId in attached || attached.size >= maxWatched) continue
                attached += storedId
                when (attach(socket, storedId, row)) {
                    Attach.Done -> Unit
                    Attach.Failed -> attached -= storedId
                    // A gateway without the call can't be watched on: stop here, keep the socket.
                    Attach.Unsupported -> {
                        _chats.value = emptyMap()
                        awaitCancellation()
                    }
                }
            }
            dropAnsweredElsewhere(live)
        }
    }

    private suspend fun attach(socket: ConnectionState.Connected, storedId: String, row: LiveSession): Attach {
        val (client, _, gateway) = socket
        val since = clock()
        val known = _chats.value[storedId]?.gateway == gateway
        // Known before the call, so a request sent while it attaches already finds its chat. One watched on an
        // earlier socket keeps its requests until the reply says which still wait.
        _chats.update { all ->
            val previous = all[storedId]?.takeIf { it.gateway == gateway }
            val same = previous?.takeIf { it.runtimeId == row.runtimeId }
            val profile = row.profile ?: same?.profile
            val chat = (previous ?: WatchedChat(storedId, row.runtimeId, row.title)).copy(
                runtimeId = row.runtimeId,
                title = row.title.ifBlank { previous?.title.orEmpty() },
                profile = profile,
                gateway = gateway,
                source = row.source ?: previous?.source,
                // The legacy active list includes every profile and does not identify each row's owner.
                launchScope = client.sessionAuthority && profile == null,
                owner = same?.owner ?: row.owner,
            )
            all + (storedId to chat)
        }
        val result = try {
            // The session authority has no `session.activate`. Its attach is `session.resume`, which subscribes this
            // socket to the chat's events too, as Hermes Desktop's warm re-attach does
            // (apps/desktop/src/api/canonical-protocol.ts). Its reply's replay fields stay here: an open chat reads
            // its own resume.
            client.request(
                if (client.sessionAuthority) "session.resume" else "session.activate",
                buildJsonObject {
                    put("session_id", row.runtimeId)
                    put("omit_messages", true)
                    if (client.sessionAuthority) row.profile?.let { put("profile", it) }
                },
            ) as? JsonObject
        } catch (e: CancellationException) {
            throw e
        } catch (e: RpcException) {
            _chats.update { it - storedId }
            return if (e.code == METHOD_NOT_FOUND) Attach.Unsupported else Attach.Failed
        } catch (e: Exception) {
            null
        }
        if (result == null) {
            // A timeout says nothing either way: one watched before keeps what it had, and the next list decides.
            if (!known) _chats.update { it - storedId }
            return Attach.Failed
        }
        val runtimeId = result.string("session_id") ?: row.runtimeId
        // Requests asked before this socket was attached: the gateway keeps them open and hands them over.
        val open = InputRequest.parseResume(result)
        val now = clock()
        _chats.update { all ->
            val chat = all[storedId] ?: return@update all
            // The reply lists every request still open. One heard on this socket since the call went out is as
            // new; one from an earlier socket that the reply leaves out was answered while that socket was down.
            val heard = chat.requests.filter { request -> (chat.arrivals[request.id] ?: 0) >= since && open.none { it.id == request.id } }
            val requests = open + heard
            all + (storedId to chat.copy(
                runtimeId = runtimeId, requests = requests, arrivals = requests.associate { it.id to (chat.arrivals[it.id] ?: now) },
                owner = result.profileName() ?: chat.owner,
            ))
        }
        val running = result.boolean("running") == true
        attention.watched(runtimeId, storedId, running, open, profile = row.profile, profileKnown = client.sessionAuthority || row.profile != null)
        // A turn that started while this socket wasn't attached (an idle chat isn't attached again).
        if (running) _turnStarts.emit(storedId)
        // The list showed it running, but the turn ended before the attach: its end never reaches this socket.
        // The reply's text isn't at hand, so it's told without it.
        else if (row.status.running && _chats.value[storedId]?.scheduled != true) {
            val title = _chats.value[storedId]?.title ?: row.title
            _turnEnds.emit(WatchedTurnEnd(storedId, title, null, TurnOutcome.Complete, null))
        }
        return Attach.Done
    }

    private fun onRequest(request: ServerRequest) {
        val runtimeId = request.sessionId ?: return
        val parsed = InputRequest.parse(request.id, request.method, request.params) ?: return
        val now = clock()
        _chats.update { all ->
            val chat = all.values.firstOrNull { it.runtimeId == runtimeId } ?: return@update all
            if (chat.requests.any { it.id == parsed.id }) return@update all
            all + (chat.storedId to chat.copy(requests = chat.requests + parsed, arrivals = chat.arrivals + (parsed.id to now)))
        }
    }

    private suspend fun onEvent(event: GatewayEvent) {
        val runtimeId = event.sessionId ?: return
        val chat = _chats.value.values.firstOrNull { it.runtimeId == runtimeId } ?: return
        val payload = event.payload as? JsonObject
        when (event.type) {
            "clarify.request", "approval.request" -> {
                val parsed = InputRequest.parseEvent(event.type, payload) ?: return
                val now = clock()
                _chats.update { all ->
                    val current = all[chat.storedId] ?: return@update all
                    if (current.requests.any { it.id == parsed.id }) return@update all
                    all + (chat.storedId to current.copy(requests = current.requests + parsed, arrivals = current.arrivals + (parsed.id to now)))
                }
            }
            "request.cancel", "approval.cancelled", "clarify.settled", "approval.settled", "approval.responded" ->
                InputRequest.settledId(event.type, payload)?.let(::drop)
            "session.title" -> payload.string("title")?.takeIf { it.isNotBlank() }?.let { title ->
                _chats.update { all -> all[chat.storedId]?.let { all + (chat.storedId to it.copy(title = title)) } ?: all }
            }
            "message.start" -> _turnStarts.emit(chat.storedId)
            "message.complete" -> {
                // Nothing can still wait once the turn is over.
                _chats.update { all -> all[chat.storedId]?.let { all + (chat.storedId to it.copy(requests = emptyList(), arrivals = emptyMap())) } ?: all }
                val outcome = when (payload.string("status")) {
                    "error" -> TurnOutcome.Error
                    "interrupted" -> TurnOutcome.Interrupted
                    else -> TurnOutcome.Complete
                }
                val error = payload.string("error") ?: payload.string("failure_reason")
                if (chat.scheduled) return
                val title = _chats.value[chat.storedId]?.title ?: chat.title
                _turnEnds.emit(WatchedTurnEnd(chat.storedId, title, payload.string("text").orEmpty(), outcome, error))
            }
        }
    }

    /**
     * No event says that another client answered a request. A list asked after it came that no longer shows
     * the chat waiting means it was answered (or withdrawn) elsewhere.
     */
    private fun dropAnsweredElsewhere(live: LiveSessions) = _chats.update { all ->
        all.mapValues { (storedId, chat) ->
            if (live.rows[storedId]?.status == LiveStatus.Waiting) return@mapValues chat
            val askedAt = live.askedAtForSession(storedId, chat.profile)
            val gone = chat.requests.filter { (chat.arrivals[it.id] ?: Long.MAX_VALUE) < askedAt }.mapTo(HashSet()) { it.id }
            if (gone.isEmpty()) chat else chat.copy(requests = chat.requests.filterNot { it.id in gone }, arrivals = chat.arrivals - gone)
        }
    }

    private fun drop(requestId: String) = _chats.update { all ->
        all.mapValues { (_, chat) ->
            if (chat.requests.none { it.id == requestId }) chat else chat.copy(requests = chat.requests.filterNot { it.id == requestId }, arrivals = chat.arrivals - requestId)
        }
    }

    private fun connectedClient(): JsonRpcClient? = (connection.state.value as? ConnectionState.Connected)?.client

    private enum class Attach { Done, Failed, Unsupported }

    private companion object {
        /** Chats attached on one socket at most. With no way to detach, each stays until the socket closes. */
        const val MAX_WATCHED = 10
        const val METHOD_NOT_FOUND = -32601

        /** Connecting or retrying: no socket, but one is on its way. */
        val BETWEEN_SOCKETS = Any()
    }
}
