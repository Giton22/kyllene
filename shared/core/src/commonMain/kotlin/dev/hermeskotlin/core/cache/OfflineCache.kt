package dev.hermeskotlin.core.cache

import dev.hermeskotlin.core.auth.sha256
import dev.hermeskotlin.core.chat.SharedChatMedia
import dev.hermeskotlin.core.chat.ToolTiming
import dev.hermeskotlin.core.chat.fromFirstTurn
import dev.hermeskotlin.core.gateway.GatewayUrl
import dev.hermeskotlin.core.sessions.SessionListFilter
import dev.hermeskotlin.core.sessions.SessionMessage
import dev.hermeskotlin.core.sessions.SessionSummary
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.coroutines.CoroutineContext
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** A chat list as last read from the gateway; [savedAt] in epoch ms. */
data class SavedList(val sessions: List<SessionSummary>, val savedAt: Long)

/** Accepted by session.steer, but not yet seen in history. For display only. */
@Serializable
data class SavedSteer(val text: String, val afterRow: Long, val replyThreadRoot: Long? = null)

/** A chat's newest rows as last read from the gateway; [savedAt] in epoch ms. */
data class SavedTranscript(
    val rows: List<SessionMessage>,
    val rowsSessionId: String?,
    val savedAt: Long,
    val toolTimings: Map<String, ToolTiming> = emptyMap(),
    val steers: List<SavedSteer> = emptyList(),
)

/**
 * The device's copy of the chat list and of the newest rows of recently read chats, so they still show while the
 * gateway can't be reached. Refreshes replace those copies but retain file references across transcript resets.
 * Rows are sealed with a device key before they're written. A failure to read or write only means no saved copy:
 * the cache never stands in the way of the gateway.
 */
class OfflineCache(
    private val dao: OfflineDao,
    private val sealer: Sealer,
    /** Where sealing and JSON run; tests keep them on their own dispatcher. */
    private val work: CoroutineContext = Dispatchers.Default,
    private val now: () -> Long,
) {
    // Deletion must run after pending encryption, or a late write can restore a forgotten file.
    private val attachmentWrites = Mutex()
    private suspend fun updateFiles(block: suspend () -> Unit) = attachmentWrites.withLock { quietly(block) }

    fun chatFiles(gateway: GatewayUrl, profile: String?, sessionId: String) = ChatFiles(gateway.value, profile.key, sessionId)

    /** This index outlives replacement of the offline transcript, including a Bot Chat reset. */
    inner class ChatFiles internal constructor(
        private val gateway: String,
        private val profile: String,
        private val sessionId: String,
    ) {
        suspend fun read(count: Int = 24, images: Boolean? = null): List<SharedChatMedia> = quietly {
            dao.attachments(gateway, profile, sessionId, images, count).mapNotNull { open(it.row, SharedChatMedia.serializer()) }
        }.orEmpty()

        suspend fun record(entries: List<SharedChatMedia>) {
            if (entries.isEmpty()) return
            updateFiles {
                // Stay below SQLite's bind limit. A data URI contains the actual file.
                entries.asReversed().filterNot { it.media.source.startsWith("data:", ignoreCase = true) }.chunked(500).forEach { batch ->
                    val byHash = batch.associateBy { sha256(it.media.source.encodeToByteArray()).toHexString() }
                    val saved = dao.attachmentTimes(gateway, profile, sessionId, byHash.keys)
                    val rows = byHash.mapNotNull { (hash, entry) ->
                        val time = entry.timestamp ?: 0.0
                        if ((saved[hash] ?: Double.NEGATIVE_INFINITY) >= time) return@mapNotNull null
                        val bytes = seal(entry, SharedChatMedia.serializer())
                        if (bytes.size > MAX_ROW_BYTES) return@mapNotNull null
                        SavedAttachmentRow(gateway, profile, sessionId, hash, time, entry.media.isImage, bytes)
                    }
                    if (rows.isNotEmpty()) dao.insertAttachments(rows)
                }
            }
        }
    }

    suspend fun savedList(gateway: GatewayUrl, profile: String?, filter: SessionListFilter): SavedList? = quietly {
        val rows = dao.list(gateway.value, profile.key, filter.name)
        if (rows.isEmpty()) return@quietly null
        // A row that no longer opens (the key was reset) spoils the order the list had: show none of it.
        val sessions = rows.map { open(it.row, SessionSummary.serializer()) ?: return@quietly null }
        SavedList(sessions, rows.minOf { it.savedAt })
    }

    suspend fun saveList(gateway: GatewayUrl, profile: String?, filter: SessionListFilter, sessions: List<SessionSummary>) = quietly {
        val at = now()
        val rows = sessions.take(MAX_LIST_ROWS).distinctBy { it.id }.mapIndexed { index, session ->
            SavedListRow(gateway.value, profile.key, filter.name, session.id, index, at, seal(session, SessionSummary.serializer()))
        }
        dao.replaceList(gateway.value, profile.key, filter.name, rows)
    }

    suspend fun savedTranscript(gateway: GatewayUrl, profile: String?, sessionId: String): SavedTranscript? = quietly {
        val transcript = dao.transcript(gateway.value, profile.key, sessionId) ?: return@quietly null
        val timings = mutableMapOf<String, ToolTiming>()
        var steers = emptyList<SavedSteer>()
        val rows = dao.messages(gateway.value, profile.key, sessionId).mapNotNull {
            if (it.position == STEERS) {
                steers = open(it.row, ListSerializer(SavedSteer.serializer())).orEmpty()
                return@mapNotNull null
            }
            val cached = open(it.row, JsonObject.serializer()) ?: return@quietly null
            val row = json.decodeFromJsonElement(SessionMessage.serializer(), cached)
            val callId = row.toolCallId?.takeIf { row.role == "tool" }
            if (callId != null) cached[TOOL_TIMING]?.let { value ->
                runCatching { json.decodeFromJsonElement(ToolTiming.serializer(), value) }.getOrNull()
                    ?.let { timing -> timings[callId] = timing }
            }
            row
        }
        if (rows.isEmpty() && steers.isEmpty()) return@quietly null
        SavedTranscript(rows, transcript.rowsSessionId, transcript.savedAt, timings, steers)
    }

    /**
     * Saves the newest [MAX_TRANSCRIPT_ROWS] of [rows], from a turn's start, in place of what [sessionId] had saved,
     * and drops the least recently saved chats past [MAX_TRANSCRIPTS].
     */
    suspend fun saveTranscript(
        gateway: GatewayUrl,
        profile: String?,
        sessionId: String,
        rows: List<SessionMessage>,
        rowsSessionId: String?,
        toolTimings: Map<String, ToolTiming> = emptyMap(),
        steers: List<SavedSteer> = emptyList(),
        steersOnly: Boolean = false,
    ) = quietly {
        val newest = transcriptWindow(rows)
        val sealed = newest.map { row ->
            val timing = row.toolCallId?.takeIf { row.role == "tool" }?.let(toolTimings::get)
            suspend fun sealRow(message: SessionMessage): ByteArray {
                if (timing == null) return seal(message, SessionMessage.serializer())
                // Extra fields in the sealed row are ignored by older Kyllene versions.
                val fields = json.encodeToJsonElement(SessionMessage.serializer(), message) as JsonObject
                val withTiming = JsonObject(fields + (TOOL_TIMING to json.encodeToJsonElement(ToolTiming.serializer(), timing)))
                return seal<JsonElement>(withTiming, JsonElement.serializer())
            }
            sealRow(row).takeIf { it.size <= MAX_ROW_BYTES }
                // Too big to read back (a huge tool output): kept without its text, which says so.
                ?: sealRow(row.copy(
                    content = JsonPrimitive(TOO_BIG_NOTE), displayContent = null, reasoning = null,
                    displayReasoning = null, displayCommentary = null,
                ))
        }
        // Still too big (huge tool-call arguments): only the turns after it are kept.
        val tooBig = sealed.indexOfLast { it.size > MAX_ROW_BYTES }
        val kept = if (tooBig < 0) newest else newest.drop(tooBig + 1).fromFirstTurn()
        val pending = if (steers.isEmpty()) null else {
            seal(steers, ListSerializer(SavedSteer.serializer())).takeIf { it.size <= MAX_ROW_BYTES }
        }
        if (kept.isEmpty() && pending == null) return@quietly dao.forgetTranscript(gateway.value, profile.key, sessionId)
        val transcript = SavedTranscriptRow(
            gateway = gateway.value,
            profile = profile.key,
            sessionId = sessionId,
            rowsSessionId = rowsSessionId,
            savedAt = if (steersOnly) dao.transcript(gateway.value, profile.key, sessionId)?.savedAt ?: now() else now(),
        )
        val saved = sealed.takeLast(kept.size).mapIndexed { index, row -> SavedMessageRow(gateway.value, profile.key, sessionId, index, row) }
        val extra = pending?.let { SavedMessageRow(gateway.value, profile.key, sessionId, STEERS, it) }
        dao.replaceTranscript(transcript, saved + listOfNotNull(extra))
        dao.transcriptsBeyond(MAX_TRANSCRIPTS).forEach { dao.forgetTranscript(it.gateway, it.profile, it.sessionId) }
    }

    /** Drops [sessionId] from the device: it was deleted, or the gateway no longer has it. */
    suspend fun forgetChat(gateway: GatewayUrl, profile: String?, sessionId: String) = updateFiles {
        dao.forgetTranscript(gateway.value, profile.key, sessionId)
        dao.clearAttachments(gateway.value, profile.key, sessionId)
        dao.removeListRow(gateway.value, profile.key, sessionId)
    }

    /** Drops everything saved from [gateway], e.g. on signing out of it. */
    suspend fun forgetGateway(gateway: GatewayUrl) = updateFiles { dao.forgetGateway(gateway.value) }

    /** Drops the [filters]' lists saved from [gateway], whichever profile they are of. */
    suspend fun forgetLists(gateway: GatewayUrl, filters: Collection<SessionListFilter>) = quietly {
        dao.clearLists(gateway.value, filters.mapTo(HashSet()) { it.name })
    }

    /** Drops everything saved from [profile] on [gateway]: it was deleted (a bot, with its chats). */
    suspend fun forgetProfile(gateway: GatewayUrl, profile: String) = updateFiles { dao.forgetProfile(gateway.value, profile) }

    private suspend fun <T> seal(value: T, serializer: KSerializer<T>): ByteArray = sealer.seal(json.encodeToString(serializer, value))

    private suspend fun <T> open(bytes: ByteArray, serializer: KSerializer<T>): T? =
        sealer.open(bytes)?.let { runCatching { json.decodeFromString(serializer, it) }.getOrNull() }

    // Off the main thread: sealing and JSON for a hundred rows is real work.
    private suspend fun <T> quietly(block: suspend () -> T): T? = try {
        withContext(work) { block() }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }

    private val String?.key: String get() = this ?: ""

    companion object {
        /** Chats whose rows are kept; reading another drops the one read longest ago. */
        const val MAX_TRANSCRIPTS = 50

        /** Rows kept per chat: a few pages, enough to read back over the last turns. */
        const val MAX_TRANSCRIPT_ROWS = 200

        internal fun transcriptWindow(rows: List<SessionMessage>): List<SessionMessage> =
            if (rows.size > MAX_TRANSCRIPT_ROWS) rows.takeLast(MAX_TRANSCRIPT_ROWS).fromFirstTurn() else rows

        /** Rows kept per list: what one refresh of the list reads at most. */
        const val MAX_LIST_ROWS = 100

        /** Android reads a database row through a 2 MB window; a sealed row over this isn't saved. */
        const val MAX_ROW_BYTES = 1_000_000

        /** What a row too big to keep shows instead of its text. */
        const val TOO_BIG_NOTE = "(Too long to keep on this device. Hermes has the full text.)"

        // A separate sealed entry outside the gateway row positions, even before the first row arrives.
        private const val STEERS = -1
        private const val TOOL_TIMING = "_kyllene_tool_timing"

        private val json = Json { ignoreUnknownKeys = true }
    }
}
