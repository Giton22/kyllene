package dev.hermeskotlin.core.chat

import dev.hermeskotlin.core.connection.ConnectionState
import dev.hermeskotlin.core.connection.GatewayConnection
import dev.hermeskotlin.core.sessions.ActiveSessions
import dev.hermeskotlin.core.sessions.LiveSessions
import dev.hermeskotlin.core.sessions.LiveStatus
import io.ktor.util.date.getTimeMillis
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject

/** What a chat is waiting on the user for, in words: the list shows it as text, not only as a colour. */
enum class Waiting(val label: String) {
    Approval("Needs approval"),
    Question("Has a question"),
    Input("Needs input"),

    /** The gateway says the chat waits on an answer, but this phone hasn't seen the request (it went to another client). */
    Unknown("Waiting for you"),
    ;

    companion object {
        fun of(request: InputRequest): Waiting = when (request) {
            is InputRequest.Approval -> Approval
            is InputRequest.Clarify -> Question
            is InputRequest.Secret, is InputRequest.VaultSaveLogin -> Input
        }
    }
}

/** An open request: the runtime session it's for, and when it arrived (epoch ms). */
private data class OpenRequest(val runtimeId: String, val request: InputRequest, val atMillis: Long)

/** Whether a runtime session's turn is running, as of [atMillis] (epoch ms). */
private data class Turn(val running: Boolean, val atMillis: Long)

/** Running and waiting derived from one active-session answer. */
data class LiveAttention(
    val sessions: LiveSessions = LiveSessions(),
    val openChat: ChatState? = null,
    val running: Map<String, Boolean> = emptyMap(),
    val waiting: Map<String, Waiting> = emptyMap(),
)

/** The chats of one profile with a turn running and those waiting on the user, by stored session id. */
data class ProfileAttention(val running: Map<String, Boolean> = emptyMap(), val waiting: Map<String, Waiting> = emptyMap())

/**
 * The chats waiting on the user, and the chats with a turn running, by stored session id. Two sources feed
 * it. The first is what this phone hears itself: requests and turn events arrive by runtime session id, so
 * each chat's ids are linked as it attaches; a request stays until it's answered, withdrawn
 * (`request.cancel`) or its turn ends. The second is the gateway's own list of live sessions
 * ([ActiveSessions]), which also covers chats that only other clients opened. Where the two disagree, the
 * newer one wins. The open chat speaks for itself: its own requests are the ones it still shows.
 *
 * Both maps ask the gateway only while something collects them.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AttentionTracker(
    connection: GatewayConnection,
    host: ChatHost,
    private val active: ActiveSessions,
    scope: CoroutineScope,
    private val clock: () -> Long = { getTimeMillis() },
) {

    /** Runtime session id to stored session id, for every chat opened while the app runs. */
    private val links = MutableStateFlow<Map<String, String>>(emptyMap())

    /** Runtime session id to its profile (null for launch profile), so partial poll failures respect profile freshness. */
    private val runtimeProfiles = MutableStateFlow<Map<String, String?>>(emptyMap())

    /** Open requests by id. */
    private val requests = MutableStateFlow<Map<String, OpenRequest>>(emptyMap())

    private val open: StateFlow<Pair<String?, ChatState>?> = host.session
        .flatMapLatest { session -> session?.state?.map { session.profile to it } ?: flowOf(null) }
        .stateIn(scope, SharingStarted.Eagerly, null)

    /** Whether a turn is running, by runtime session id, from each `message.start` and `message.complete`. */
    private val turns = MutableStateFlow<Map<String, Turn>>(emptyMap())

    /** [links] with each runtime id's profile, so a profile learned after its link still recomputes what reads it. */
    private val linkedProfiles = combine(links, runtimeProfiles, ::Pair)

    val liveAttention: StateFlow<LiveAttention> = combine(linkedProfiles, turns, requests, open, active.live) { linked, turns, requests, openPair, live ->
        val (links, profiles) = linked
        val open = openPair?.second
        val client = (connection.state.value as? ConnectionState.Connected)?.client
        val session = host.session.value
        // A detached chat retains its last state while resume catches up on the new socket.
        val attached = open?.takeIf {
            client != null && live.belongsTo(client) && session != null && session.state.value == it && session.isAttachedTo(client)
        }
        LiveAttention(
            live, open,
            running(links, profiles, turns, attached, live),
            waiting(links, profiles, requests, attached, turns, live),
        )
    }.stateIn(scope, SharingStarted.WhileSubscribed(), LiveAttention())

    val waiting: StateFlow<Map<String, Waiting>> = combine(linkedProfiles, requests, open, turns, active.live) { linked, requests, openPair, turns, live ->
        val (links, profiles) = linked
        waiting(links, profiles, requests, openPair?.second, turns, live)
    }.stateIn(scope, SharingStarted.WhileSubscribed(), emptyMap())

    private fun waiting(
        links: Map<String, String>, profiles: Map<String, String?>, requests: Map<String, OpenRequest>,
        open: ChatState?, turns: Map<String, Turn>, live: LiveSessions,
    ): Map<String, Waiting> {
        val openId = open?.storedSessionId
        val endedAt = buildMap<String, Long> {
            turns.forEach { (runtimeId, turn) ->
                if (!turn.running) {
                    val storedId = links[runtimeId] ?: return@forEach
                    val prev = this[storedId]
                    if (prev == null || turn.atMillis > prev) put(storedId, turn.atMillis)
                }
            }
        }
        return buildMap {
            // Newest first: an answer from another client sends no `request.cancel`, so an older request for the
            // same chat may be one already answered (an approval, then the question that followed it).
            requests.values.reversed().forEach { (runtimeId, request, at) ->
                val storedId = links[runtimeId] ?: return@forEach
                val liveAskedAt = live.askedAtForSession(storedId, profiles[runtimeId])
                // Asked after the request came and not waiting: answered elsewhere while this phone missed the word.
                val stale = liveAskedAt > at && live.statuses[storedId] != LiveStatus.Waiting
                if (storedId != openId && storedId !in this && !stale) put(storedId, Waiting.of(request))
            }
            live.rows.forEach { (storedId, row) ->
                if (row.status == LiveStatus.Waiting && storedId != openId && storedId !in this) {
                    val rowAskedAt = row.askedAtMillis.takeIf { it > 0L } ?: live.askedAtMillis
                    val turnEndedAfter = (endedAt[storedId] ?: Long.MIN_VALUE) >= rowAskedAt
                    if (!turnEndedAfter) put(storedId, Waiting.Unknown)
                }
            }
            if (openId != null) open.inputRequests.firstOrNull()?.let { put(openId, Waiting.of(it)) }
        }
    }

    /**
     * The newest open request of each other chat this phone heard, by stored session id: what [waiting] says it
     * waits on, in full, so a banner can say what is asked (the command, the question). Read by value when a
     * banner comes, so it is kept up eagerly; it only combines what is already in memory, and asks the gateway nothing.
     */
    val requestsByChat: StateFlow<Map<String, InputRequest>> = combine(links, requests, open) { links, requests, openPair ->
        val openId = openPair?.second?.storedSessionId
        buildMap {
            requests.values.reversed().forEach { (runtimeId, request, _) ->
                val storedId = links[runtimeId] ?: return@forEach
                if (storedId != openId && storedId !in this) put(storedId, request)
            }
        }
    }.stateIn(scope, SharingStarted.Eagerly, emptyMap())

    /**
     * Whether each chat has a turn running, by stored session id. A chat neither source knows is left out:
     * the list's `is_active` can't stand in, since the gateway keeps it set while a session stays loaded,
     * long after its turn ends. A turn event heard after the last ask beats the gateway's answer, and an
     * answer newer than the event beats the event (a `message.complete` missed while offline). The open chat
     * speaks for itself, turns started elsewhere included.
     */
    val running: StateFlow<Map<String, Boolean>> = combine(linkedProfiles, turns, open, active.live) { linked, turns, openPair, live ->
        val (links, profiles) = linked
        running(links, profiles, turns, openPair?.second, live)
    }.stateIn(scope, SharingStarted.WhileSubscribed(), emptyMap())

    private fun running(
        links: Map<String, String>, profiles: Map<String, String?>, turns: Map<String, Turn>,
        open: ChatState?, live: LiveSessions,
    ): Map<String, Boolean> =
        buildMap {
            live.statuses.forEach { (storedId, status) -> put(storedId, status.running) }
            turns.forEach { (runtimeId, turn) ->
                val storedId = links[runtimeId] ?: return@forEach
                val liveAskedAt = live.askedAtForSession(storedId, profiles[runtimeId])
                if (turn.atMillis >= liveAskedAt) put(storedId, turn.running)
                // The gateway was asked for this profile after this event and doesn't list the session: it isn't live, so idle.
                else if (storedId !in live.statuses) put(storedId, false)
            }
            open?.storedSessionId?.let { put(it, open.running) }
        }

    /**
     * [running] and [waiting] of [profile]'s chats alone, by its name; [launch] is the gateway's launch profile, once known. Those
     * two go by the stored id, which a profile imported from another's export shares with that one.
     */
    fun of(profile: String, launch: Flow<String?>): Flow<ProfileAttention> =
        combine(linkedProfiles, turns, requests, open, combine(active.live, launch, ::Pair)) { linked, turns, requests, openPair, (everyLive, launch) ->
            val (links, profiles) = linked
            // One whose profile nobody knows counts for each that has a chat of its id, as in the maps above.
            val own = links.filterKeys { runtimeId ->
                val owner = if (runtimeId in profiles) profiles[runtimeId] ?: launch else everyLive.ownerOf(runtimeId)
                owner == null || owner == profile
            }
            val open = openPair?.takeIf { (openProfile, _) -> (openProfile ?: launch) == profile }?.second
            val live = everyLive.of(profile, launch)
            ProfileAttention(running(own, profiles, turns, open, live), waiting(own, profiles, requests, open, turns, live))
        }.distinctUntilChanged()

    /**
     * A chat this phone attached to without opening it ([SessionWatcher]): its requests and turns now count
     * for [storedId]. [running] and [openRequests] come from the attach reply, which also returns the
     * requests asked before this socket was attached. [profileKnown] is false where the gateway doesn't say whose
     * chat it is; [profile] is null then too.
     */
    fun watched(
        runtimeId: String, storedId: String, running: Boolean, openRequests: List<InputRequest>, profile: String? = null, profileKnown: Boolean = true,
    ) {
        val now = clock()
        if (profileKnown) runtimeProfiles.update { it + (runtimeId to profile) }
        links.update { it + (runtimeId to storedId) }
        turns.update { it + (runtimeId to Turn(running, now)) }
        if (openRequests.isNotEmpty()) requests.update { all -> all + openRequests.associate { it.id to OpenRequest(runtimeId, it, now) } }
    }

    /** [requestId] was answered from outside the open chat (a notification): it no longer waits. */
    fun answered(requestId: String) = requests.update { it - requestId }

    init {
        scope.launch {
            connection.serverRequests.collect { request ->
                val runtimeId = request.sessionId ?: return@collect
                val parsed = InputRequest.parse(request.id, request.method, request.params) ?: return@collect
                requests.update { it + (parsed.id to OpenRequest(runtimeId, parsed, clock())) }
            }
        }
        scope.launch {
            connection.events.collect { event ->
                when (event.type) {
                    "clarify.request", "approval.request" -> {
                        val runtimeId = event.sessionId ?: return@collect
                        val parsed = InputRequest.parseEvent(event.type, event.payload as? JsonObject) ?: return@collect
                        requests.update { it + (parsed.id to OpenRequest(runtimeId, parsed, clock())) }
                    }
                    "request.cancel", "approval.cancelled", "clarify.settled", "approval.settled", "approval.responded" -> {
                        val id = InputRequest.settledId(event.type, event.payload as? JsonObject)
                        if (id != null) requests.update { it - id }
                    }
                    "message.start" -> event.sessionId?.let { runtimeId -> turns.update { it + (runtimeId to Turn(true, clock())) } }
                    // Nothing can still wait once the turn is over.
                    "message.complete" -> event.sessionId?.let { runtimeId ->
                        turns.update { it + (runtimeId to Turn(false, clock())) }
                        requests.update { all -> all.filterValues { it.runtimeId != runtimeId } }
                    }
                }
            }
        }
        scope.launch {
            var shownIn: String? = null
            var shown = emptySet<String>()
            open.collect { pair ->
                val profile = pair?.first
                val state = pair?.second
                val runtimeId = state?.runtimeSessionId
                val storedId = state?.storedSessionId
                if (runtimeId != null && storedId != null) {
                    if (runtimeId !in runtimeProfiles.value || runtimeProfiles.value[runtimeId] != profile) {
                        runtimeProfiles.update { it + (runtimeId to profile) }
                    }
                    if (links.value[runtimeId] != storedId) links.update { it + (runtimeId to storedId) }
                }
                // Kept for after the user leaves it: the open chat knows, from its resume, of turns begun elsewhere.
                if (runtimeId != null && state.running != turns.value[runtimeId]?.running) {
                    turns.update { it + (runtimeId to Turn(state.running, clock())) }
                }
                // Gone from the chat still open means answered here (or elsewhere): it no longer waits.
                // Switching chats isn't an answer, so only the same chat's requests are compared.
                val now = state?.inputRequests.orEmpty().mapTo(HashSet()) { it.id }
                if (storedId != null && storedId == shownIn) {
                    val answered = shown - now
                    if (answered.isNotEmpty()) requests.update { it - answered }
                }
                shownIn = storedId
                shown = now
            }
        }
    }
}
