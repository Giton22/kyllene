package dev.hermeskotlin.core.sessions

import dev.hermeskotlin.core.chat.displayMetadataObject
import dev.hermeskotlin.core.chat.reactionEmoji
import dev.hermeskotlin.core.chat.string
import dev.hermeskotlin.core.chat.userReactionEmoji
import dev.hermeskotlin.core.network.HermesJson
import dev.hermeskotlin.core.rpc.GatewayEvent
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull

/**
 * One stored session row as `GET /api/sessions` returns it (hermes_cli/web_routers/sessions.py,
 * `StoredSessionRow` in tui_gateway/contracts/common.py). Times are epoch seconds.
 */
@Serializable
data class SessionSummary(
    val id: String,
    val title: String? = null,
    val preview: String? = null,
    val source: String? = null,
    val model: String? = null,
    @SerialName("started_at") val startedAt: Double? = null,
    @SerialName("last_active") val lastActive: Double? = null,
    @SerialName("message_count") val messageCount: Int? = null,
    @Serializable(with = LenientBooleanSerializer::class) val pinned: Boolean = false,
    @Serializable(with = LenientBooleanSerializer::class) val archived: Boolean = false,
    @Serializable(with = LenientBooleanSerializer::class) @SerialName("is_active") val isActive: Boolean = false,
    /** Search hits only: the matching message excerpt (FTS5 `snippet()`, `>>>`/`<<<` markers stripped). */
    val snippet: String? = null,
    /**
     * Every stored id of the chat's compression lineage, this row's included (`_lineage_ids`). After `/compress`
     * the chat goes on under a new id and the list shows that newest one, so an older id still names this chat.
     */
    @SerialName("_lineage_ids") val lineageIds: List<String>? = null,
    /** The folder the chat runs in, when it has one. */
    val cwd: String? = null,
    @SerialName("created_source") val createdSource: String? = null,
    /**
     * The gateway's read state (`last_read_at` against `last_active`, `SessionDB.session_unread`): set when a client
     * marked the chat unread, or it had activity after a client last marked it read. False from a gateway without it.
     */
    @Serializable(with = LenientBooleanSerializer::class) val unread: Boolean = false,
    /** Shared read watermark; null on untracked chats, zero for explicit mark-unread. */
    @SerialName("last_read_at") val lastReadAt: Double? = null,
) {
    /** What a list shows as the name: the title, else the first prompt, else a placeholder. */
    val displayTitle: String
        get() = title?.takeIf { it.isNotBlank() } ?: preview?.takeIf { it.isNotBlank() }?.lineSequence()?.first()
            ?: "Untitled session"

    /** Whether [storedId] names this chat: its own id, or an earlier one of its compression lineage (a thread's stored id). */
    fun isChat(storedId: String): Boolean = storedId == id || lineageIds?.contains(storedId) == true

    /** Latest activity in epoch seconds, falling back to when the session started. */
    val activityAt: Double? get() = lastActive ?: startedAt

    /**
     * Whether this row is an empty, untitled placeholder (zero messages, no title or preview, unpinned,
     * and not a compressed lineage). Used to guard Recent against stale cached rows saved before
     * `min_messages=1` was requested.
     */
    val isEmptyUntitled: Boolean
        get() = !pinned &&
            messageCount == 0 &&
            title.isNullOrBlank() &&
            preview.isNullOrBlank() &&
            lineageIds.orEmpty().size <= 1
}

/**
 * What a stored session has used so far, from its row (`GET /api/sessions/{id}`). The gateway keeps
 * these through restarts; costs are estimates from its price table unless the provider billed exactly.
 */
@Serializable
data class SessionTotals(
    // Null in rows written before a counter existed.
    @SerialName("input_tokens") val inputTokens: Long? = null,
    @SerialName("output_tokens") val outputTokens: Long? = null,
    @SerialName("cache_read_tokens") val cacheReadTokens: Long? = null,
    @SerialName("cache_write_tokens") val cacheWriteTokens: Long? = null,
    @SerialName("reasoning_tokens") val reasoningTokens: Long? = null,
    @SerialName("api_call_count") val apiCalls: Long? = null,
    @SerialName("estimated_cost_usd") val estimatedCostUsd: Double? = null,
    @SerialName("actual_cost_usd") val actualCostUsd: Double? = null,
    /** e.g. `estimated`, `actual`, `included` (a subscription), `unknown` (no price for the model). */
    @SerialName("cost_status") val costStatus: String? = null,
    val model: String? = null,
    /** Also returned by this stored-row endpoint: the shared read watermark, not a message cursor. */
    @SerialName("last_read_at") val lastReadAt: Double? = null,
    /** A native conversation with an explicit null watermark can start tracking on its first read. */
    @Transient val canStartReadTracking: Boolean = false,
) {
    /** The billed amount when there is one, else the estimate. */
    val costUsd: Double? get() = actualCostUsd?.takeIf { it > 0 } ?: estimatedCostUsd
    val costIsEstimate: Boolean get() = actualCostUsd == null || actualCostUsd <= 0
}

@Serializable
data class SessionPage(
    val sessions: List<SessionSummary> = emptyList(),
    val total: Int = 0,
    val limit: Int = 0,
    val offset: Int = 0,
)

/** Which part of the archive a listing covers (`archived=` query). */
enum class ArchiveFilter(val wire: String) { Exclude("exclude"), Only("only"), Include("include") }

/** `source` of sessions started by scheduled (cron) jobs. */
const val CRON_SOURCE = "cron"

/** `source` of sessions a webhook started. */
const val WEBHOOK_SOURCE = "webhook"

/** `source` of a Kanban board's workers. */
const val KANBAN_SOURCE = "kanban"

/**
 * `source` of most runs an agent handed work to. Hermes keeps those out of every list, unless `sessions.show_subagents`
 * is on: then they come in a list that leaves this source out by name, and in no other (`subagent_listing_scope` in
 * hermes_cli/session_listing.py).
 */
const val SUBAGENT_SOURCE = "subagent"

/** Machine-originated session sources that Recent hides (matches Desktop's SIDEBAR_EXCLUDED_SOURCES). */
val MACHINE_SOURCES = listOf("acp", CRON_SOURCE, KANBAN_SOURCE, "oneshot", SUBAGENT_SOURCE, "tool")

/** Sources of chats held in the gateway's own clients, Herald's (`desktop`) among them (Desktop's LOCAL_SESSION_SOURCE_IDS). */
val LOCAL_SOURCES = setOf("acp", "cli", "codex", "desktop", "gateway", "kanban", "local", "oneshot", "tui")

/** Sources of the agents' own runs, less the scheduled ones and a board's workers. */
private val AGENT_SOURCES = MACHINE_SOURCES - CRON_SOURCE - KANBAN_SOURCE

/**
 * Whether [source] is outside the gateway's own clients: a messaging platform (Telegram, Discord, …), the API server,
 * a webhook or a plugin's bridge. Any source that isn't local or a machine's counts, so a bridge with an id of its own does too.
 */
fun isExternalSource(source: String?): Boolean {
    val id = source?.trim()?.lowercase().orEmpty()
    return id.isNotEmpty() && id != "unknown" && id !in LOCAL_SOURCES && id !in MACHINE_SOURCES
}

/**
 * The list views. Like Hermes Desktop, Recent leaves out machine-originated runs (cron, oneshot,
 * subagent, etc.) and empty sessions (0 messages) which would otherwise push real conversations
 * off the first page. They stay reachable through search, the archive, and cron runs also through
 * their job (`CronApi.runs`).
 *
 * The list of all profiles reads [Chats], and each kind of run the user wants in it as a list of its own, so that a
 * busy job's runs don't push the chats off the first page there either. Of those, [AgentRuns] can't be asked for by
 * source, as the runs agents handed work to would stay out (see [SUBAGENT_SOURCE]): it is what is left of the others,
 * less the chats among it ([takes]).
 */
enum class SessionListFilter(
    val archived: ArchiveFilter,
    /** Only sessions from these sources; empty for any. */
    val sources: List<String> = emptyList(),
    val excludeSources: List<String> = emptyList(),
    val minMessages: Int = 0,
) {
    Recent(ArchiveFilter.Exclude, excludeSources = MACHINE_SOURCES, minMessages = 1),
    Archived(ArchiveFilter.Only),
    BotSessions(ArchiveFilter.Include),
    Chats(ArchiveFilter.Exclude, excludeSources = MACHINE_SOURCES - SUBAGENT_SOURCE + WEBHOOK_SOURCE, minMessages = 1),
    ScheduledRuns(ArchiveFilter.Exclude, sources = listOf(CRON_SOURCE), minMessages = 1),
    WebhookRuns(ArchiveFilter.Exclude, sources = listOf(WEBHOOK_SOURCE), minMessages = 1),
    KanbanRuns(ArchiveFilter.Exclude, sources = listOf(KANBAN_SOURCE), minMessages = 1),
    AgentRuns(
        ArchiveFilter.Exclude,
        excludeSources = (LOCAL_SOURCES - AGENT_SOURCES).toList() + CRON_SOURCE + WEBHOOK_SOURCE + SUBAGENT_SOURCE,
        minMessages = 1,
    ),
    ;

    /** Whether [row], which the gateway sent for this list, belongs in it. */
    fun takes(row: SessionSummary): Boolean = when (this) {
        Chats -> row.source != SUBAGENT_SOURCE
        AgentRuns -> row.source in AGENT_SOURCES
        else -> true
    }
}

/**
 * The profiles a `sessions.changed` event says changed. Null when it names none: up to v0.23.6 the gateway only says
 * that some profile's chats did (from v1.0.0 on `_sessions_changed_payload` in tui_gateway/change_watcher.py names them).
 */
fun GatewayEvent.changedProfiles(): Set<String>? =
    ((payload as? JsonObject)?.get("profiles") as? JsonArray)
        ?.mapNotNullTo(LinkedHashSet()) { it.stringOrNull()?.takeIf(String::isNotBlank) }
        ?.takeIf { it.isNotEmpty() }

/**
 * One stored transcript row from `GET /api/sessions/{id}/messages` — the raw `messages` table row
 * plus display projections. [content] is usually a string, but multimodal turns store a parts array.
 */
@Serializable
data class SessionMessage(
    val id: Long? = null,
    val role: String,
    val content: JsonElement? = null,
    @SerialName("display_content") val displayContent: JsonElement? = null,
    @SerialName("tool_calls") val toolCalls: JsonElement? = null,
    @SerialName("tool_call_id") val toolCallId: String? = null,
    @SerialName("tool_name") val toolName: String? = null,
    val timestamp: Double? = null,
    val reasoning: String? = null,
    @SerialName("display_kind") val displayKind: String? = null,
    /**
     * What the gateway knows about a machine-written row, e.g. `completion_note` naming its producer. An object,
     * or a string holding one on older backends; missing where a route leaves it out (the API server's).
     */
    @SerialName("display_metadata") val displayMetadata: JsonElement? = null,
    /** The session the row is stored under: an ancestor's id for rows from before a compression. */
    @SerialName("session_id") val sessionId: String? = null,
    /** False for rows a compression archived; the live agent no longer holds them. */
    @Serializable(with = LenientBooleanSerializer::class) val active: Boolean = true,
    /** Kept only to show what a compression summarized. */
    @Serializable(with = LenientBooleanSerializer::class) val compacted: Boolean = false,
    @SerialName("display_reasoning") val displayReasoning: String? = null,
    @SerialName("display_commentary") val displayCommentary: List<String>? = null,
    @SerialName("message_uid") val messageUid: String? = null,
    @SerialName("absorbed_message_uids") val absorbedMessageUids: JsonElement? = null,
) {
    /** A merged compaction carrier has its own UID and names the request it absorbed separately. */
    internal val requestUids: List<String>
        get() {
            val absorbed = when (val value = absorbedMessageUids) {
                is JsonPrimitive -> value.contentOrNull?.let { runCatching { HermesJson.parseToJsonElement(it) }.getOrNull() }
                else -> value
            }
            val sources = (absorbed as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.stringOrNull() }
            return sources.ifEmpty { listOfNotNull(messageUid) }
        }

    val userReaction: String? get() = userReactionEmoji(displayMetadataObject(displayMetadata)?.get("reactions"))

    val agentReaction: String? get() = reactionEmoji(displayMetadataObject(displayMetadata)?.get("reactions"), "agent")

    internal fun withAgentReaction(emoji: String?): SessionMessage {
        val metadata = displayMetadataObject(displayMetadata).orEmpty().toMutableMap()
        val reactions = (metadata["reactions"] as? JsonArray).orEmpty()
            .filterNot { (it as? JsonObject).string("author") == "agent" }.toMutableList()
        if (emoji != null) reactions.add(JsonObject(mapOf("author" to JsonPrimitive("agent"), "emoji" to JsonPrimitive(emoji))))
        if (reactions.isEmpty()) metadata.remove("reactions") else metadata["reactions"] = JsonArray(reactions)
        return copy(displayMetadata = JsonObject(metadata).takeIf { it.isNotEmpty() })
    }

    /** The part of a reply a stopped turn had streamed, which hermes-agent marks (v0.23.4 agent/turn_api_call.py). */
    val stopped: Boolean get() = (displayMetadataObject(displayMetadata)?.get("interrupted") as? JsonPrimitive)?.booleanOrNull == true

    /** Plain text to render: the display projection when present, else the stored content. */
    val text: String get() = (displayContent ?: content).plainText()
    internal val storedText: String get() = content.plainText()

    /** Public progress supplied by the gateway, in transcript order. */
    val commentary: List<String>
        get() = displayCommentary.orEmpty().map { it.trim() }.filter { it.isNotEmpty() }
            .distinctCommentary()

    /** Prefer the gateway's display projection, including an explicitly empty one. */
    val reasoningText: String
        get() {
            displayReasoning?.let { return it }
            val legacy = reasoning.orEmpty()
            val updates = commentary
            if (updates.isEmpty()) return legacy
            // Longer blocks go first so removing a shared line can't leave the rest of an update in Reasoning.
            var lines = legacy.replace("\r\n", "\n")
            updates.map { it.replace("\r\n", "\n") }.sortedByDescending { it.length }.forEach { update ->
                val wholeLines = Regex("^" + Regex.escape(update) + "$", RegexOption.MULTILINE)
                lines = wholeLines.replace(lines, TAKEN_OUT)
            }
            // A removed paragraph leaves its blank lines behind: one blank line parts what's left there, and only there.
            return lines.replace(TAKEN_OUT_WITH_BLANK_LINES, "\n\n").trim()
        }

    /** Image parts of a multimodal row (`image_url` / `image` / `input_image`). */
    val imageCount: Int
        get() = ((displayContent as? JsonArray) ?: (content as? JsonArray)).orEmpty().count { part ->
            (part as? JsonObject)?.get("type")?.stringOrNull() in IMAGE_PART_TYPES
        }

    /** Names of the tools an assistant turn called (`tool_calls[].function.name`). */
    val calledTools: List<String> get() = storedToolCalls.map { it.name }

    /** The calls an assistant turn made, with their ids (to find each result row) and arguments. */
    val storedToolCalls: List<StoredToolCall>
        get() = (toolCalls as? JsonArray).orEmpty().mapNotNull { call ->
            val obj = call as? JsonObject ?: return@mapNotNull null
            val function = obj["function"] as? JsonObject
            val name = (function?.get("name") ?: obj["name"])?.stringOrNull() ?: return@mapNotNull null
            StoredToolCall(id = obj["id"]?.stringOrNull(), name = name, arguments = function?.get("arguments") ?: obj["arguments"])
        }

    /** Rows the gateway marks for storage only (compaction wrappers, seeded context). */
    val isHidden: Boolean get() = displayKind == "hidden"
}

/** One `tool_calls[]` entry; [arguments] is usually JSON text. */
data class StoredToolCall(val id: String?, val name: String, val arguments: JsonElement?)

@Serializable
data class CallSession(@SerialName("session_id") val sessionId: String, val profile: String)

@Serializable
data class SessionMessagesPage(
    @SerialName("session_id") val sessionId: String,
    val messages: List<SessionMessage> = emptyList(),
)

private val IMAGE_PART_TYPES = setOf("image_url", "image", "input_image")

// Marks a commentary line taken out of old saved reasoning, so only the blank lines around it are folded.
private const val TAKEN_OUT = ""
private val TAKEN_OUT_WITH_BLANK_LINES = Regex("\n*$TAKEN_OUT(?:\n*$TAKEN_OUT)*\n*")

/** Keep the first display copy when only the line endings differ. */
internal fun List<String>.distinctCommentary(): List<String> =
    if (size < 2) this else distinctBy { it.replace("\r\n", "\n") }

private fun JsonElement?.stringOrNull(): String? = (this as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull

/** Strings pass through; parts arrays join primitive text values and skip unsupported structured values. */
private fun JsonElement?.plainText(): String = when (this) {
    null -> ""
    is JsonPrimitive -> if (isString) content else ""
    is JsonArray -> mapNotNull { part ->
        when (part) {
            is JsonPrimitive -> part.contentOrNull
            is JsonObject -> (part["text"] as? JsonPrimitive)?.contentOrNull
            else -> null
        }
    }.joinToString("\n")
    is JsonObject -> this["text"]?.stringOrNull() ?: ""
}
