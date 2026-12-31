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
import kotlinx.coroutines.Job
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
import kotlinx.coroutines.flow.distinctUntilChangedBy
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
 * asks `session.active_list` on each connection, again shortly after an event that may mean a change, and every
 * [pollMs] while something collects [live] ([backgroundPollMs] while [inBackground]). It stops asking when
 * nothing does.
 *
 * Legacy gateways answer for every profile in one call. On a session-authority gateway, `session.active_list`
 * is scoped to one profile authority, so this asks for the launch profile, the picked profile in [profiles],
 * and any extra profiles registered through [watchProfiles] (bots, open chats in another profile), merging
 * the rows by stored session id. A change is asked about at once, in each profile it may be in: a short turn is
 * over by the next poll, and with it the only chance to attach to it for its reply. Only a profile whose chats
 * aren't on screen and have no turn going waits, up to [pollMs] after the last change ([backgroundPollMs]
 * without one), unless something [catchTurns] or Herald is [inBackground], where the answers are for
 * notifications. Empty while disconnected, so nothing old shows as live.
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
    /** Tells which name the launch profile goes by, so it isn't asked for twice; null asks for both. */
    private val launchProfile: LaunchProfile? = null,
) {
    /** Herald is out of sight: nobody reads the list, only notifications need the statuses, so ask less often. */
    @Volatile
    var inBackground: Boolean = false
        set(value) {
            val back = field && !value
            field = value
            // The answer can be a slow wait old, and the watcher keeps the poll going, so nothing restarts it: ask now.
            if (back) returns.trySend(Unit)
        }

    /** Ends the wait between asks when Herald comes back in sight. */
    private val returns = Channel<Unit>(Channel.CONFLATED)

    private data class Watch(val profiles: Set<String>, val onScreen: Boolean)

    /** Extra named profiles to poll on session-authority gateways (e.g., bots roster, open chat), keyed by caller. */
    private val watchedProfiles = MutableStateFlow<Map<Any, Watch>>(emptyMap())

    /**
     * Registers [profiles] to include in session-authority polls for [owner], replacing any prior set for [owner].
     * [onScreen]: their chats show now, so their marks have to keep up; the others are asked less often.
     */
    fun watchProfiles(owner: Any, profiles: Set<String>, onScreen: Boolean = true) {
        val clean = profiles.mapNotNullTo(LinkedHashSet()) { it.trim().takeIf(String::isNotEmpty) }
        watchedProfiles.update { current ->
            if (clean.isEmpty()) current - owner else current + (owner to Watch(clean, onScreen))
        }
    }

    /** Removes any extra profiles registered by [owner]. */
    fun unwatchProfiles(owner: Any) {
        watchedProfiles.update { it - owner }
    }

    /** Who acts on each turn as it is listed, in any profile. */
    private val turnCatchers = MutableStateFlow<Set<Any>>(emptySet())

    /** While [on], every profile is asked as if on screen: [owner] needs to see even a short turn while it runs. */
    fun catchTurns(owner: Any, on: Boolean) {
        turnCatchers.update { if (on) it + owner else it - owner }
    }

    val live: StateFlow<LiveSessions> = connection.state
        .distinctUntilChangedBy { (it as? ConnectionState.Connected)?.client }
        .flatMapLatest { state -> (state as? ConnectionState.Connected)?.let(::poll) ?: flowOf(LiveSessions()) }
        .stateIn(scope, SharingStarted.WhileSubscribed(STOP_AFTER_MS), LiveSessions())

    /**
     * What one profile last answered and how long ago (ms since the answer, counted by the waits themselves).
     * [refused]: the gateway doesn't serve it, so asking again soon only gets the same refusal. [changed]: an event
     * since may have been about it; [sinceChange] is how long ago it was last asked for one. [unanswered]: that
     * asking got no answer, so the change is still to be asked about, a while later.
     */
    private class Asked(
        var rows: Map<String, LiveSession>? = null,
        var askedAtMillis: Long = 0,
        var refused: Boolean = false,
        var age: Long = 0,
        var changed: Boolean = false,
        var sinceChange: Long = NEVER,
        var unanswered: Boolean = false,
    ) {
        val hasTurn: Boolean get() = rows?.values?.any { it.status != LiveStatus.Idle } == true
    }

    /** Which profiles to ask for, and those of them whose marks are on screen; null is the launch profile. */
    private data class Scopes(val all: Set<String?>, val onScreen: Set<String?>)

    private sealed interface Wake {
        data class Changed(val change: ChatsChange) : Wake

        /** Herald is in sight again, or no longer idle. */
        data object Returned : Wake

        /** Who is asked for, or how often, may be different now. */
        data object Repaced : Wake
    }

    // No empty answer first: collecting again (the sidebar opening) would blank every live mark until the
    // gateway answers. A link dropped while collected clears them on the way (no client); otherwise the last
    // answer stands for that moment, and its time lets newer turn events beat it.
    private fun poll(socket: ConnectionState.Connected): Flow<LiveSessions> = channelFlow {
        val (client, _, gateway) = socket
        val changes = Channel<ChatsChange>(Channel.UNLIMITED)
        val repaced = Channel<Unit>(Channel.CONFLATED)
        val launchName = MutableStateFlow<String?>(null)
        var findingLaunch: Job? = null
        launch(start = CoroutineStart.UNDISPATCHED) {
            client.events.collect { if (it.type in CHANGES) changes.trySend(ChatsChange.of(it)) }
        }
        launch(start = CoroutineStart.UNDISPATCHED) {
            connection.idle.drop(1).collect { idle -> if (idle) repaced.trySend(Unit) else returns.trySend(Unit) }
        }
        if (client.sessionAuthority) {
            launch(start = CoroutineStart.UNDISPATCHED) {
                turnCatchers.map { it.isNotEmpty() }.distinctUntilChanged().drop(1).collect { repaced.trySend(Unit) }
            }
            profiles?.let { store ->
                launch(start = CoroutineStart.UNDISPATCHED) {
                    store.changes.collect { if (it == gateway) repaced.trySend(Unit) }
                }
            }
            launch(start = CoroutineStart.UNDISPATCHED) {
                watchedProfiles.map { it.values.toSet() }.distinctUntilChanged().drop(1).collect { repaced.trySend(Unit) }
            }
        }
        // Everything is asked for right now; a return from before that has nothing to add.
        returns.tryReceive()
        val asked = mutableMapOf<String?, Asked>()
        var askedAt = 0L
        while (true) {
            val scopes = scopes(client, gateway, launchName.value)
            // A profile no longer asked for takes its rows along at once: another one's chat can have the same id.
            if (asked.keys.retainAll(scopes.all) && askedAt > 0) send(merge(client, scopes, asked, askedAt, launchName.value))
            if (launchProfile != null && scopes.all.size > 1 && launchName.value == null && findingLaunch?.isActive != true) {
                findingLaunch = launch {
                    launchName.value = launchProfile.on(socket)
                    // Not told: ask again, but not with every poll.
                    if (launchName.value == null) delay(idlePollMs) else repaced.trySend(Unit)
                }
            }
            val due = scopes.all.filter { scope -> asked[scope]?.let { waitFor(it, scope in scopes.onScreen) <= 0 } ?: true }
            if (due.isNotEmpty()) {
                val now = clock()
                if (ask(client, due, asked, alone = scopes.all.size == 1)) {
                    askedAt = now
                    send(merge(client, scopes, asked, askedAt, launchName.value))
                }
            }
            val wait = scopes.all.minOf { scope -> asked[scope]?.let { waitFor(it, scope in scopes.onScreen) } ?: 0 }.coerceAtLeast(0)
            val waitingSince = clock()
            val wake = withTimeoutOrNull(wait) {
                select<Wake> {
                    changes.onReceive { Wake.Changed(it) }
                    returns.onReceive { Wake.Returned }
                    repaced.onReceive { Wake.Repaced }
                }
            }
            var waited = if (wake == null) wait else (clock() - waitingSince).coerceIn(0, wait)
            if (wake is Wake.Changed) {
                // Events come in bursts (a turn's start, its end, the list changing): ask once they settle.
                delay(settleMs)
                waited += settleMs
                var change = wake.change
                while (true) change += changes.tryReceive().getOrNull() ?: break
                asked.forEach { (scope, last) ->
                    if (change.mayBeOf(scope, launchName.value)) {
                        last.changed = true
                        last.unanswered = false
                    }
                }
            }
            for (last in asked.values) {
                last.age += waited
                if (last.sinceChange != NEVER) last.sinceChange += waited
                // Both signs of a return come together: the second finds an answer from a moment ago.
                if (wake == Wake.Returned && !last.refused && last.age >= settleMs) last.age = NEVER
            }
        }
    }

    private suspend fun scopes(client: JsonRpcClient, gateway: GatewayUrl, launch: String?): Scopes {
        if (!client.sessionAuthority) return Scopes(setOf(null), setOf(null))
        val watches = watchedProfiles.value.values
        val onScreen = buildSet {
            add(null)
            profiles?.get(gateway)?.takeIf(String::isNotBlank)?.let(::add)
            watches.forEach { if (it.onScreen) addAll(it.profiles) }
        }
        val all = onScreen + watches.flatMap { it.profiles }
        // By its own name the launch profile gives the answer it gives unnamed.
        return if (launch == null) Scopes(all, onScreen) else Scopes(all - launch, onScreen - launch)
    }

    /** How long until the profile that answered [last] is asked again; none left when it is due. */
    private fun waitFor(last: Asked, onScreen: Boolean): Long {
        val current = onScreen || last.hasTurn || turnCatchers.value.isNotEmpty()
        val every = when {
            last.refused || connection.idle.value -> idlePollMs
            inBackground || !current -> backgroundPollMs
            else -> pollMs
        }
        val timed = every - last.age
        if (!last.changed || last.refused) return timed
        val atOnce = current || inBackground
        return if (atOnce && !last.unanswered) 0 else minOf(timed, pollMs - last.sinceChange)
    }

    /** Asks for the profiles [due] at once and notes each answer in [asked]; whether there is anything new to tell. */
    private suspend fun ask(client: JsonRpcClient, due: List<String?>, asked: MutableMap<String?, Asked>, alone: Boolean): Boolean {
        // Before the call: a change that comes while it is out may not be in the answer.
        due.forEach { scope ->
            val last = asked.getOrPut(scope) { Asked() }
            if (last.changed) last.sinceChange = 0
        }
        val known = asked.values.any { it.askedAtMillis > 0 }
        val answers = coroutineScope { due.map { scope -> async { scope to answer(client, scope, alone) } }.awaitAll() }
        var news = false
        for ((scope, answer) in answers) {
            val last = asked.getValue(scope)
            last.age = 0
            // A timeout, a dropped reply or a profile not ready yet: the last answer stands, with its old time.
            if (answer == null) {
                // Its change is asked about once more; after that, the next poll or change has to do.
                last.changed = last.changed && !last.unanswered
                last.unanswered = last.changed
                continue
            }
            last.changed = false
            last.unanswered = false
            last.rows = answer.rows
            last.askedAtMillis = answer.askedAtMillis
            last.refused = answer.refused
            if (!answer.refused || known) news = true
        }
        return news
    }

    private class Answer(val rows: Map<String, LiveSession>, val askedAtMillis: Long, val refused: Boolean = false)

    private suspend fun answer(client: JsonRpcClient, scope: String?, alone: Boolean): Answer? {
        val askedAt = clock()
        val params = scope?.let { name -> buildJsonObject { put("profile", name) } } ?: JsonObject(emptyMap())
        return try {
            val response = if (alone) {
                client.request("session.active_list", params)
            } else {
                client.request("session.active_list", params, timeoutMs = ACTIVE_LIST_TIMEOUT_MS)
            }
            Answer(parse(response, profile = scope, askedAtMillis = askedAt), askedAt)
        } catch (e: CancellationException) {
            throw e
        } catch (e: RpcException) {
            val permanent = scope != null && (
                e.reason in PERMANENT_PROFILE_REFUSALS ||
                    PERMANENT_PROFILE_REFUSALS.any { r -> e.message.contains(r, ignoreCase = true) }
                )
            // An unserved or missing profile has nothing live: its old rows go.
            if (permanent) Answer(emptyMap(), askedAt, refused = true) else null
        } catch (_: Exception) {
            null
        }
    }

    private fun merge(client: JsonRpcClient, scopes: Scopes, asked: Map<String?, Asked>, askedAt: Long, launch: String?): LiveSessions {
        val rows = LinkedHashMap<String, LiveSession>()
        val askedByProfile = LinkedHashMap<String?, Long>()
        // The launch profile comes first, so its sessions keep profile = null even if also asked for by name.
        for (scope in scopes.all) {
            val last = asked[scope] ?: continue
            if (last.askedAtMillis > 0L) askedByProfile[scope] = last.askedAtMillis
            last.rows?.forEach { (key, session) -> if (key !in rows) rows[key] = session }
        }
        // A legacy answer is for every profile, so its one time is too.
        if (!client.sessionAuthority) return LiveSessions(rows, askedAt, client = client)
        if (launch != null) askedByProfile[null]?.let { askedByProfile[launch] = it }
        return LiveSessions(rows, askedAt, askedByProfile, client)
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
        val CHANGES = setOf("sessions.changed", "message.start", "message.complete")

        /** Authority refusals that mean a named profile is not served here rather than transiently busy. */
        val PERMANENT_PROFILE_REFUSALS = setOf("profile_mismatch", "not_found", "permission_denied")

        /** Short per-profile timeout so one wedged profile can't stall status polling for 30 s. */
        const val ACTIVE_LIST_TIMEOUT_MS = 10_000L

        /** Brief gaps (a screen rotating) keep the poll going. */
        const val STOP_AFTER_MS = 5_000L

        /** Longer ago than any wait, with room to count on from. */
        const val NEVER = Long.MAX_VALUE / 2
    }
}
