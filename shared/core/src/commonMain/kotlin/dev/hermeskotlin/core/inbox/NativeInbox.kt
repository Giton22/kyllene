package dev.hermeskotlin.core.inbox

import dev.hermeskotlin.core.chat.asObjectList
import dev.hermeskotlin.core.chat.double
import dev.hermeskotlin.core.chat.int
import dev.hermeskotlin.core.chat.string
import dev.hermeskotlin.core.connection.ConnectionState
import dev.hermeskotlin.core.connection.GatewayConnection
import dev.hermeskotlin.core.rpc.JsonRpcClient
import dev.hermeskotlin.core.rpc.RpcException
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.put
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * One finished run of a cron job in the gateway's own Inbox (`inbox.list`): the run is a session ([sessionId]) of
 * the job ([jobId], called [jobName]). [deliveredAt] is when it finished, in epoch seconds; [preview] the start of
 * its reply. [unread] is the gateway's read state (`last_read_at`), which every client of the gateway shares;
 * [running] is a run still going, whose reply isn't final.
 */
data class NativeInboxItem(
    val sessionId: String,
    val jobId: String,
    val jobName: String,
    val deliveredAt: Double?,
    val preview: String,
    val unread: Boolean,
    val running: Boolean,
) {
    /** What the item is called: the job's name, else its id, else the start of its text. */
    val title: String get() = jobName.ifBlank { jobId }.ifBlank { preview.lineSequence().firstOrNull().orEmpty().take(TITLE_LENGTH) }

    private companion object {
        const val TITLE_LENGTH = 50
    }
}

/** The gateway's Inbox, newest first: [items] (at most the [NativeInboxApi.list] limit) and [unreadCount] of all of it. */
data class NativeInbox(val items: List<NativeInboxItem> = emptyList(), val unreadCount: Int = 0)

/**
 * The gateway's native Inbox (`inbox.list`, `inbox.read`), over the dashboard socket: the finished runs of its
 * cron jobs, with a read state kept on the gateway, so it agrees between this phone and every other client.
 * Needs no plugin. A gateway without it answers "method not found" ([unsupported]).
 */
class NativeInboxApi(private val connection: GatewayConnection) {

    /** `inbox.list`: the newest [limit] runs (1 to [PAGE]), in the gateway's order (newest first). Rows without a session are left out. */
    suspend fun list(limit: Int = PAGE): NativeInbox {
        val reply = client().request("inbox.list", buildJsonObject { put("limit", limit) }) as? JsonObject
            ?: throw RpcException(0, UNREADABLE)
        val items = reply["items"].asObjectList().mapNotNull(::itemOf)
            .distinctBy { it.sessionId }
        // The gateway counts every unread run, not just those listed; one that doesn't say is counted from the list.
        return NativeInbox(items, reply.int("unread_count")?.coerceAtLeast(0) ?: items.count { it.unread })
    }

    /**
     * `inbox.read`: marks [sessionId]'s run read, or unread when [read] is false, and gives back whether the gateway
     * now holds it as unread.
     */
    suspend fun setRead(sessionId: String, read: Boolean): Boolean {
        val reply = client().request(
            "inbox.read",
            buildJsonObject {
                put("session_id", sessionId)
                put("read", read)
            },
        ) as? JsonObject
        return reply?.get("unread").flag() ?: !read
    }

    private fun itemOf(row: JsonObject): NativeInboxItem? {
        val session = row.string("session_id")?.takeIf { it.isNotBlank() } ?: return null
        return NativeInboxItem(
            sessionId = session,
            jobId = row.string("job_id").orEmpty(),
            jobName = row.string("job_name").orEmpty(),
            deliveredAt = row.double("delivered_at")?.takeIf { it.isFinite() && it > 0 },
            preview = row.string("preview").orEmpty(),
            unread = row["unread"].flag() == true,
            running = row["running"].flag() == true,
        )
    }

    /** A flag the gateway sends as a boolean, or as a SQLite integer; null when it is neither. */
    private fun JsonElement?.flag(): Boolean? =
        (this as? JsonPrimitive)?.takeIf { !it.isString }?.let { p -> p.booleanOrNull ?: p.doubleOrNull?.let { it != 0.0 } }

    private fun client(): JsonRpcClient = (connection.state.value as? ConnectionState.Connected)?.client
        ?: throw RpcException(0, "Not connected to the gateway.")

    companion object {
        /** The most runs the gateway lists: its whole window, over which it counts the unread ones too. */
        const val PAGE = 200

        /** JSON-RPC "method not found": a gateway that has no native Inbox. */
        const val METHOD_NOT_FOUND = -32601

        private const val UNREADABLE = "The gateway's Inbox gave an answer the app can't read."

        /**
         * Whether [error] says this gateway has no native Inbox for the app (no such call, or the login may not use
         * it), as against one that failed this time.
         */
        fun unsupported(error: Throwable): Boolean =
            error is RpcException && (error.code == METHOD_NOT_FOUND || error.reason == "permission_denied")
    }
}

/**
 * Whether the connected gateway answers `inbox.list` right now, without showing the Inbox page: the sidebar and
 * the command palette ask here whether the Inbox button should show on a desktop with no Notifications anywhere.
 * Starts false, turns true once a look answers for the current gateway, and false again when the gateway says
 * it has no such call. The answer is sticky across link drops and reconnects to the same gateway, so the button
 * doesn't flicker while the link is down; it resets when the connected gateway changes, so a gateway whose first
 * looks only fail transiently doesn't inherit the last gateway's answer. A failed look that isn't "no such call"
 * leaves the last answer standing.
 */
class NativeInboxProbe(
    private val api: NativeInboxApi,
    private val connection: GatewayConnection,
    private val scope: CoroutineScope,
) {
    private val _supported = MutableStateFlow(false)
    val supported: StateFlow<Boolean> = _supported.asStateFlow()
    private var missing = false
    private var generation = 0
    private var lastGateway: String? = null
    private var job: Job? = null
    init {
        scope.launch {
            // The gateway's identity rides along so a direct switch (or a reconnect to a different gateway) resets
            // the answer at once, while a drop and reconnect to the same gateway keeps it (sticky).
            connection.state.map { (it as? ConnectionState.Connected)?.gateway?.value }.distinctUntilChanged().collect { gateway ->
                if (gateway == null) { job?.cancel(); return@collect }
                if (gateway != lastGateway) { generation++; _supported.value = false; lastGateway = gateway }
                missing = false; look(retries = RETRIES)
            }
        }
    }
    private fun look(retries: Int) {
        if (missing) return
        job?.cancel()
        val gen = generation
        job = scope.launch {
            if (connection.state.value !is ConnectionState.Connected) return@launch
            runCatching { api.list(limit = 1) }
                .onSuccess { if (gen == generation) _supported.value = true }
                .onFailure { e ->
                    if (e is CancellationException) throw e
                    if (NativeInboxApi.unsupported(e)) { if (gen == generation) { missing = true; _supported.value = false } }
                    else if (retries > 0 && gen == generation) { delay(RETRY_DELAY_MS); if (gen == generation) look(retries - 1) }
                }
        }
    }
    private companion object { const val RETRIES = 2; const val RETRY_DELAY_MS = 2000L }
}
