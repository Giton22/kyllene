package dev.hermeskotlin.core.sessions

import dev.hermeskotlin.core.chat.string
import dev.hermeskotlin.core.connection.ConnectionState
import dev.hermeskotlin.core.connection.GatewayConnection
import dev.hermeskotlin.core.gateway.GatewayUrl
import dev.hermeskotlin.core.profiles.ProfileStore
import dev.hermeskotlin.core.rpc.JsonRpcClient
import dev.hermeskotlin.core.rpc.RpcException
import io.ktor.util.date.getTimeMillis
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlin.concurrent.Volatile

/** What a live session on the gateway is doing, from `session.active_list`. */
enum class LiveStatus {
    Idle,

    /**
     * The agent is still being built (a cold `session.resume` builds one straight away: a chat opened here, on
     * Desktop, a bot chat watched) or, on the session authority, a turn is admitted and queued but not yet
     * claimed. Neither has started producing a reply yet, so it counts as none for [running].
     */
    Starting,

    /** A server request (approval, question, secret…) waits for an answer. The row doesn't say which kind. */
    Waiting,
    Working,
    ;

    /**
     * A turn is under way: it may be blocked on the user, but it hasn't ended. [Starting] can't tell a turn
     * from a chat just opened, so it counts as none; a turn on a cold chat shows once its agent is built.
     */
    val running: Boolean get() = this == Working || this == Waiting

    companion object {
        /** `streaming` and `resuming` appear only in `session.resume`'s own status, never in `session.active_list`; both are a turn going. */
        fun parse(value: String?): LiveStatus = when (value) {
            "starting" -> Starting
            "waiting" -> Waiting
            "working", "streaming", "resuming" -> Working
            else -> Idle
        }
    }
}

/**
 * One live session: its runtime id on the gateway, what it's doing, its title (blank before it has one),
 * the profile it lives in (null for the launch profile), and when that profile was last asked (epoch ms;
 * 0 uses the enclosing [LiveSessions.askedAtMillis]). [source] is what started it (`cron` for a scheduled
 * job's run); null where the gateway doesn't say, as the legacy active list doesn't.
 */
data class LiveSession(
    val runtimeId: String,
    val status: LiveStatus,
    val title: String = "",
    val profile: String? = null,
    val askedAtMillis: Long = 0,
    val source: String? = null,
)

/**
 * The gateway's live sessions by stored session id, as asked at [askedAtMillis] (epoch ms; 0 before any answer).
 * On session-authority gateways, [profileAskedAt] records when each polled profile last answered successfully so
 * a failed profile never advances freshness for its own cached or missing sessions.
 */
data class LiveSessions(
    val rows: Map<String, LiveSession> = emptyMap(),
    val askedAtMillis: Long = 0,
    val profileAskedAt: Map<String?, Long> = emptyMap(),
    private val client: JsonRpcClient? = null,
    /** Stored ids of chats with a subagent still going, whether or not their own turn is. Not asked in the background. */
    val delegating: Set<String> = emptySet(),
) {
    val statuses: Map<String, LiveStatus> get() = rows.mapValues { it.value.status }

    /** A cached answer is valid only for the socket that supplied it. */
    fun belongsTo(client: JsonRpcClient): Boolean = this.client === client

    /** When [storedId] (in [knownProfile], when known) was last answered for by the gateway (epoch ms; 0 if never). */
    fun askedAtForSession(storedId: String, knownProfile: String? = null): Long {
        rows[storedId]?.askedAtMillis?.takeIf { it > 0L }?.let { return it }
        if (profileAskedAt.isEmpty()) return askedAtMillis
        return profileAskedAt[knownProfile] ?: 0L
    }
}

/**
 * The status of every live session on the gateway, turns started on other clients included: the list's
 * Running and Needs-attention marks for chats this phone never opened. No event announces a change, so it
 * asks `session.active_list` on each connection, again shortly after an event that may mean a change, and
 * every [pollMs] while something collects [live] ([backgroundPollMs] while [inBackground]). It stops asking
 * when nothing does.
 *
 * Legacy gateways answer for every profile in one call. On a session-authority gateway, `session.active_list`
 * is scoped to one profile authority, so this asks for the launch profile, the picked profile in [profiles],
 * and any extra profiles registered through [watchProfiles] (bots, open chats in another profile), merging
 * the rows by stored session id. Empty while disconnected, so nothing old shows as live.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ActiveSessions(
    private val connection: GatewayConnection,
    scope: CoroutineScope,
    private val pollMs: Long = 10_000,
    private val settleMs: Long = 500,
    private val clock: () -> Long = { getTimeMillis() },
    private val backgroundPollMs: Long = 30_000,
    private val profiles: ProfileStore? = null,
    private val idlePollMs: Long = 120_000,
) {
    /** Herald is out of sight: nobody reads the list, only notifications need the statuses, so ask less often. */
    @Volatile
    var inBackground: Boolean = false
        set(value) {
            val back = field && !value
            field = value
            // The answer can be a slow wait old, and the watcher keeps the poll going, so nothing restarts it: ask now.
            if (back) wakes.trySend(Unit)
        }

    /** Ends the wait between asks when Herald comes back in sight or the watched profile set changes. */
    private val wakes = Channel<Unit>(Channel.CONFLATED)

    /** Extra named profiles to poll on session-authority gateways (e.g., bots roster, open chat), keyed by caller. */
    private val watchedProfiles = MutableStateFlow<Map<Any, Set<String>>>(emptyMap())

    /** Registers [profiles] to include in session-authority polls for [owner], replacing any prior set for [owner]. */
    fun watchProfiles(owner: Any, profiles: Set<String>) {
        val clean = profiles.mapNotNullTo(LinkedHashSet()) { it.trim().takeIf(String::isNotEmpty) }
        watchedProfiles.update { current ->
            if (clean.isEmpty()) current - owner else current + (owner to clean)
        }
    }

    /** Removes any extra profiles registered by [owner]. */
    fun unwatchProfiles(owner: Any) {
        watchedProfiles.update { it - owner }
    }

    val live: StateFlow<LiveSessions> = connection.state
        .map { state -> (state as? ConnectionState.Connected)?.let { it.client to it.gateway } }
        .distinctUntilChanged()
        .flatMapLatest { connected -> connected?.let { (client, gateway) -> poll(client, gateway) } ?: flowOf(LiveSessions()) }
        .stateIn(scope, SharingStarted.WhileSubscribed(STOP_AFTER_MS), LiveSessions())

    private data class ProfileSnapshot(
        val rows: Map<String, LiveSession>,
        val askedAtMillis: Long,
        val delegating: Set<String> = emptySet(),
    )

    private enum class PollWake { Nudged, Wake, IdleChanged }

    // No empty answer first: collecting again (the sidebar opening) would blank every live mark until the
    // gateway answers. A link dropped while collected clears them on the way (no client); otherwise the last
    // answer stands for that moment, and its time lets newer turn events beat it.
    private fun poll(client: JsonRpcClient, gateway: GatewayUrl): Flow<LiveSessions> = channelFlow {
        val nudges = Channel<Unit>(Channel.CONFLATED)
        val idleChanged = Channel<Unit>(Channel.CONFLATED)
        launch(start = CoroutineStart.UNDISPATCHED) {
            client.events.collect { if (it.type in CHANGES) nudges.trySend(Unit) }
        }
        launch(start = CoroutineStart.UNDISPATCHED) {
            connection.idle.drop(1).collect { idleChanged.trySend(Unit) }
        }
        if (client.sessionAuthority) {
            profiles?.let { store ->
                launch(start = CoroutineStart.UNDISPATCHED) {
                    store.changes.collect { if (it == gateway) wakes.trySend(Unit) }
                }
            }
            launch(start = CoroutineStart.UNDISPATCHED) {
                watchedProfiles
                    .map { all -> all.values.flatten().toSet() }
                    .distinctUntilChanged()
                    .drop(1)
                    .collect { wakes.trySend(Unit) }
            }
        }
        val lastByProfile = mutableMapOf<String?, ProfileSnapshot>()
        var delegating = emptySet<String>()
        var fetch = true
        while (true) {
            if (fetch) {
                // Drain any stale wake buffered before this poll starts so we don't fire a redundant back-to-back ask.
                wakes.tryReceive()
                idleChanged.tryReceive()
                val askedAt = clock()
                val snapshot = fetchAll(client, gateway, askedAt, lastByProfile, delegating)
                if (snapshot != null) delegating = snapshot.delegating
                if (snapshot != null) send(snapshot)
            }
            fetch = true
            val interval = when {
                connection.idle.value -> idlePollMs
                inBackground -> backgroundPollMs
                else -> pollMs
            }
            val outcome = withTimeoutOrNull(interval) {
                select {
                    nudges.onReceive { PollWake.Nudged }
                    wakes.onReceive { PollWake.Wake }
                    idleChanged.onReceive { PollWake.IdleChanged }
                }
            }
            when (outcome) {
                PollWake.Nudged -> {
                    // Events come in bursts (a turn's start, its end, the list changing): ask once they settle.
                    delay(settleMs)
                    nudges.tryReceive()
                }
                PollWake.IdleChanged -> {
                    // Going idle needs no ask: start the longer idle wait instead. Coming back asks at once.
                    if (connection.idle.value) fetch = false
                }
                else -> Unit
            }
        }
    }

    private suspend fun fetchAll(
        client: JsonRpcClient,
        gateway: GatewayUrl,
        askedAt: Long,
        lastByProfile: MutableMap<String?, ProfileSnapshot>,
        lastDelegating: Set<String>,
    ): LiveSessions? {
        if (!client.sessionAuthority) {
            return try {
                val rows = parse(client.request("session.active_list"), profile = null, askedAtMillis = askedAt)
                LiveSessions(rows, askedAt, client = client, delegating = lastDelegating.takeIf { inBackground } ?: delegatingChats(client) ?: lastDelegating)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // A timeout or a dropped reply: the last answer stands until the next ask.
                null
            }
        }
        val scopes = buildList {
            add(null)
            profiles?.get(gateway)?.takeIf(String::isNotBlank)?.let(::add)
            watchedProfiles.value.values.forEach { names -> names.forEach(::add) }
        }.distinct()
        lastByProfile.keys.retainAll(scopes.toSet())
        val results = coroutineScope {
            scopes.map { scope ->
                async {
                    val scopeAskedAt = clock()
                    val params = scope?.let { name -> buildJsonObject { put("profile", name) } } ?: JsonObject(emptyMap())
                    try {
                        val response = if (scopes.size > 1) {
                            client.request("session.active_list", params, timeoutMs = ACTIVE_LIST_TIMEOUT_MS)
                        } else {
                            client.request("session.active_list", params)
                        }
                        val parsed = parse(
                            response,
                            profile = scope,
                            askedAtMillis = scopeAskedAt,
                        )
                        val last = lastByProfile[scope]?.delegating.orEmpty()
                        val delegating = if (inBackground) last else delegatingRows(client, parsed, scope, last)
                        Triple(scope, ProfileSnapshot(parsed, scopeAskedAt, delegating), true)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: RpcException) {
                        val permanent = scope != null && (
                            e.reason in PERMANENT_PROFILE_REFUSALS ||
                                PERMANENT_PROFILE_REFUSALS.any { r -> e.message.contains(r, ignoreCase = true) }
                            )
                        if (permanent) {
                            Triple(scope, ProfileSnapshot(emptyMap(), scopeAskedAt), false)
                        } else {
                            Triple(scope, null, false)
                        }
                    } catch (_: Exception) {
                        Triple(scope, null, false)
                    }
                }
            }.awaitAll()
        }
        val merged = LinkedHashMap<String, LiveSession>()
        val askedByProfile = LinkedHashMap<String?, Long>()
        val delegating = mutableSetOf<String>()
        var anySucceeded = false
        for ((scope, fresh, succeeded) in results) {
            if (succeeded && fresh != null) {
                lastByProfile[scope] = fresh
                anySucceeded = true
            } else if (fresh != null) {
                // Permanent refusal (unserved/missing profile): clear any old cached rows for it.
                lastByProfile.remove(scope)
            }
            val effective = fresh ?: lastByProfile[scope] ?: continue
            if (effective.askedAtMillis > 0L) askedByProfile[scope] = effective.askedAtMillis
            // Launch profile is queried first, so its sessions keep profile = null even if also queried by name.
            delegating += effective.delegating
            effective.rows.forEach { (key, session) -> if (key !in merged) merged[key] = session }
        }
        return if (anySucceeded) LiveSessions(merged, askedAt, askedByProfile, client, delegating) else null
    }

    /**
     * The chats with a subagent going, from a legacy gateway's one roster of them all (`delegation.status`;
     * `subagent.list` answers only for chats this socket is attached to). A nested subagent names its parent
     * subagent's session, so it counts for the chat at the top of its tree. Null when the ask fails.
     */
    private suspend fun delegatingChats(client: JsonRpcClient): Set<String>? {
        val active = askList(client, "delegation.status", JsonObject(emptyMap()), "active") ?: return null
        val byId = active.mapNotNull { row -> row.string("subagent_id")?.let { it to row } }.toMap()
        return active.mapNotNullTo(mutableSetOf()) { row ->
            var top = row
            val seen = mutableSetOf<String>()
            while (true) {
                val parent = top.string("parent_id")?.takeIf(seen::add)?.let(byId::get) ?: break
                top = parent
            }
            top.string("owner_agent_session_id")?.takeIf(String::isNotBlank)
        }
    }

    /**
     * The same on a session authority, where each live session in [rows] is asked for its own subagents: its
     * `subagent.list` follows the conversation through compression, so it matches the ids the authority lists.
     * One that doesn't answer keeps what [last] said of it.
     */
    private suspend fun delegatingRows(
        client: JsonRpcClient,
        rows: Map<String, LiveSession>,
        profile: String?,
        last: Set<String>,
    ): Set<String> = coroutineScope {
        rows.map { (storedId, session) ->
            async {
                val params = buildJsonObject {
                    put("session_id", session.runtimeId)
                    profile?.let { put("profile", it) }
                }
                val subagents = askList(client, "subagent.list", params, "subagents")
                storedId.takeIf { subagents?.isNotEmpty() ?: (storedId in last) }
            }
        }.awaitAll().filterNotNullTo(mutableSetOf())
    }

    /** The objects under [key] in [method]'s answer; null when the ask fails. */
    private suspend fun askList(client: JsonRpcClient, method: String, params: JsonObject, key: String): List<JsonObject>? =
        try {
            val result = client.request(method, params, timeoutMs = SUBAGENTS_TIMEOUT_MS) as? JsonObject
            (result?.get(key) as? JsonArray)?.filterIsInstance<JsonObject>().orEmpty()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }

    private fun parse(result: JsonElement, profile: String?, askedAtMillis: Long): Map<String, LiveSession> =
        ((result as? JsonObject)?.get("sessions") as? JsonArray).orEmpty().mapNotNull { row ->
            val obj = runCatching { row.jsonObject }.getOrNull() ?: return@mapNotNull null
            val key = obj.string("session_key")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val runtimeId = obj.string("id")?.takeIf { it.isNotBlank() } ?: key
            key to LiveSession(
                runtimeId = runtimeId,
                status = LiveStatus.parse(obj.string("status")),
                title = obj.string("title").orEmpty(),
                profile = profile,
                askedAtMillis = askedAtMillis,
                source = obj.string("source")?.takeIf { it.isNotBlank() },
            )
        }.toMap()

    private companion object {
        /** Events after which a status may have changed. */
        val CHANGES = setOf("sessions.changed", "message.start", "message.complete", "subagent.start", "subagent.complete")

        /** Authority refusals that mean a named profile is not served here rather than transiently busy. */
        val PERMANENT_PROFILE_REFUSALS = setOf("profile_mismatch", "not_found", "permission_denied")

        /** Short per-profile timeout so one wedged profile can't stall status polling for 30 s. */
        const val ACTIVE_LIST_TIMEOUT_MS = 10_000L

        /** The subagent asks come after the statuses, so they can't hold those back for long. */
        const val SUBAGENTS_TIMEOUT_MS = 5_000L

        /** Brief gaps (a screen rotating) keep the poll going. */
        const val STOP_AFTER_MS = 5_000L
    }
}
