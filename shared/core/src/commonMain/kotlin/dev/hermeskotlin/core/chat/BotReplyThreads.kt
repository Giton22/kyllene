package dev.hermeskotlin.core.chat

import dev.hermeskotlin.core.rpc.GatewayEvent
import dev.hermeskotlin.core.sessions.SessionMessage
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull

/** One Bot Chat's display links, keyed by the first row IDs even when Hermes rewrites the transcript. */
class BotReplyThreads private constructor(
    private val threads: Map<Long, Map<Long, Long?>>,
    internal val reads: JsonObject,
    private val uids: Map<Long, String> = emptyMap(),
    private val aliases: Map<Long, Long> = emptyMap(),
) {
    private fun readThrough(root: Long) = (reads[root.toString()] as? JsonPrimitive)?.longOrNull ?: 0L

    fun unreadAnswer(root: Long): Long? =
        threads[root]?.values?.filterNotNull()?.maxOrNull()?.takeIf { it > readThrough(root) }

    internal fun withRead(root: Long, answer: Long): BotReplyThreads {
        if (answer <= readThrough(root) || answer !in threads[root].orEmpty().values) return this
        return BotReplyThreads(threads, JsonObject(reads + (root.toString() to JsonPrimitive(answer))), uids, aliases)
    }

    fun membersOf(root: Long): List<Long> =
        threads[threadId(root)].orEmpty().flatMap { (user, answer) -> listOfNotNull(user, answer) }

    private val rootsByMember = buildMap {
        threads.forEach { (root, turns) ->
            turns.forEach { (user, answer) ->
                put(user, root)
                answer?.let { put(it, root) }
            }
        }
    }

    // Compaction replaces SQLite rows. Only thread lookups use the old address, never edits or reactions.
    internal fun threadId(row: Long): Long = aliases[row] ?: row

    internal fun withHistory(rows: List<SessionMessage>): BotReplyThreads {
        if (uids.isEmpty()) return this
        val byUid = uids.entries.associate { (id, uid) -> uid to id }
        val current = buildMap {
            for (row in rows) {
                val id = row.id ?: continue
                val original = byUid[row.messageUid] ?: continue
                if (original != id) put(id, original)
            }
        }
        return if (current == aliases) this else BotReplyThreads(threads, reads, uids, current)
    }

    internal fun withIdentities(identities: Map<Long, String>): BotReplyThreads {
        val added = identities.filter { (id, uid) -> id !in uids && UID.matches(uid) }
        return if (added.isEmpty()) this else BotReplyThreads(threads, reads, uids + added, aliases)
    }

    fun rootOf(member: Long): Long? = rootsByMember[threadId(member)]
    internal val hasThreads: Boolean get() = threads.isNotEmpty()
    internal fun hasRoot(root: Long): Boolean = threads[root]?.isNotEmpty() == true
    internal fun answerOf(root: Long, user: Long): Long? = threads[root]?.get(threadId(user))

    fun withTurn(root: Long, user: Long, answer: Long?): BotReplyThreads {
        val turns = threads[root].orEmpty()
        val storedAnswer = answer ?: turns[user]
        if (turns.containsKey(user) && turns[user] == storedAnswer) return this
        return BotReplyThreads(threads + (root to (turns + (user to storedAnswer))), reads, uids, aliases)
    }

    fun toMetadata(): JsonObject {
        val links = threads.mapKeys { (root, _) -> root.toString() }.mapValues { (_, turns) ->
            JsonObject(turns.mapKeys { (user, _) -> user.toString() }.mapValues { (_, answer) ->
                answer?.let(::JsonPrimitive) ?: JsonNull
            })
        }
        if (uids.isEmpty()) return JsonObject(links)
        val identities = JsonObject(uids.mapKeys { it.key.toString() }.mapValues { JsonPrimitive(it.value) })
        return JsonObject(links + ("uids" to identities))
    }

    companion object {
        private val UID = Regex("[a-zA-Z0-9_-]{1,128}")

        fun fromMetadata(value: JsonElement?, reads: JsonElement? = null): BotReplyThreads {
            val threads = (value as? JsonObject).orEmpty().mapNotNull { (key, value) ->
                val root = key.toLongOrNull()?.takeIf { it > 0 } ?: return@mapNotNull null
                val turns = (value as? JsonObject) ?: return@mapNotNull null
                root to turns.mapNotNull { (key, value) ->
                    val user = key.toLongOrNull()?.takeIf { it > 0 && it != root } ?: return@mapNotNull null
                    val answer = (value as? JsonPrimitive)?.longOrNull?.takeIf { it > 0 && it != root && it != user }
                    if (value != JsonNull && answer == null) return@mapNotNull null
                    user to answer
                }.toMap()
            }.toMap()
            val uids = ((value as? JsonObject)?.get("uids") as? JsonObject).orEmpty().mapNotNull { (key, value) ->
                val id = key.toLongOrNull()?.takeIf { it > 0 } ?: return@mapNotNull null
                val uid = (value as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf(UID::matches) ?: return@mapNotNull null
                id to uid
            }.toMap()
            return BotReplyThreads(threads, reads as? JsonObject ?: JsonObject(emptyMap()), uids)
        }
    }
}

internal fun standaloneReplyThreadKey(row: Long): String = "row:$row"

internal data class BotReplyThreadTurn(val submission: String, val root: Long, val user: Long, val answer: Long?)

internal fun GatewayEvent.botReplyThreadTurn(threadsBySubmission: Map<String, Long>): BotReplyThreadTurn? {
    if (type != "message.complete") return null
    val receipt = (payload as? JsonObject)?.get("persisted_turn") as? JsonObject ?: return null
    val submission = (receipt["submission_id"] as? JsonPrimitive)?.contentOrNull ?: return null
    val root = threadsBySubmission[submission] ?: return null
    val user = (receipt["user_row_id"] as? JsonPrimitive)?.longOrNull?.takeIf { it > 0 && it != root } ?: return null
    val answer = (receipt["final_assistant_row_id"] as? JsonPrimitive)?.longOrNull?.takeIf { it > 0 && it != root && it != user }
    val rows = receipt["row_ids"] as? JsonArray
    if (answer == null && rows != null && rows.size > 1) return null
    return BotReplyThreadTurn(submission, root, user, answer)
}

fun ChatMessage.replyThreadRowId(): Long? = when (this) {
    is ChatMessage.User -> agentReactionRowId.takeUnless { pending || check != null || queued }
    is ChatMessage.Assistant -> (storedReplyRowId ?: reactionRowId).takeUnless { streaming }
    else -> null
}

private fun ChatMessage.otherReplyThreadRows(): List<Long> =
    if (this is ChatMessage.Assistant && !streaming) otherStoredReplyRows else emptyList()

fun ChatMessage.replyThreadRowId(links: BotReplyThreads?): Long? {
    val row = replyThreadRowId()
    if (links == null) return row
    val original = row?.let(links::threadId)
    if (original != null && links.hasRoot(original)) return original
    return otherReplyThreadRows().firstNotNullOfOrNull { links.threadId(it).takeIf(links::hasRoot) } ?: original
}

fun ChatMessage.hasReplyThreadRow(row: Long, links: BotReplyThreads?): Boolean =
    replyThreadRowId()?.let { (links?.threadId(it) ?: it) == row } == true ||
        otherReplyThreadRows().any { (links?.threadId(it) ?: it) == row }

private fun ChatMessage.localThreadRoot(): Long? = when (this) {
    is ChatMessage.User -> replyThreadRoot
    is ChatMessage.Assistant -> replyThreadRoot
    else -> null
}

fun ChatMessage.replyThreadRoot(links: BotReplyThreads?): Long? =
    links?.let { links ->
        replyThreadRowId()?.let(links::rootOf) ?: otherReplyThreadRows().firstNotNullOfOrNull(links::rootOf)
    } ?: when (this) {
        is ChatMessage.User -> steeredPromptRow
        is ChatMessage.Assistant -> steeredPromptRow
        else -> null
    }?.let { links?.rootOf(it) } ?: localThreadRoot()

internal val ChatMessage.User.isQueuedThreadWithoutIdentity: Boolean
    get() = queued && replyThreadRoot != null && submissionId == null && admissionId == null

fun ChatState.hasRunningReplyThread(): Boolean {
    if (!running) return false
    if (messages.any { it is ChatMessage.Assistant && it.streaming && it.replyThreadRoot != null }) return true
    // The admission may have answered before the start event and a later prompt may already be queueing.
    val prompt = messages.filterIsInstance<ChatMessage.User>()
        .lastOrNull { !it.pending && !it.queued && it.check == null } ?: return false
    return prompt.replyThreadRoot != null && prompt.admissionId != null && prompt.rowId == null
}

/** The active reply can expose its tools in Bot Chat while its content stays in the thread. */
fun ChatState.runningReplyThread(): Pair<String, Long>? {
    if (!running) return null
    val reply = messages.lastOrNull { it is ChatMessage.Assistant && it.streaming } as? ChatMessage.Assistant
    val root = reply?.replyThreadRoot ?: return null
    return (reply.key to root).takeIf {
        messages.any { it.hasReplyThreadRow(root, replyThreads) } || (olderMessages && replyThreads?.hasRoot(root) == true)
    }
}

/** Adds a provisional thread to the open reply, leaving earlier replies untouched. */
internal fun ChatState.withLiveReplyThread(root: Long?): ChatState {
    val index = messages.indexOfLast { it is ChatMessage.Assistant && it.streaming }
    val reply = messages.getOrNull(index) as? ChatMessage.Assistant ?: return this
    if (reply.replyThreadRoot == root) return this
    return copy(messages = messages.toMutableList().apply { set(index, reply.copy(replyThreadRoot = root)) })
}

/** Projects the normal transcript into either the main chat or a thread. */
fun ChatState.replyThreadMessages(root: Long?, runningTimelineKey: String? = null): List<ChatMessage> {
    if (root != null) return messages.filter { it.hasReplyThreadRow(root, replyThreads) || it.replyThreadRoot(replyThreads) == root }
    val loaded = buildSet {
        messages.forEach { message ->
            message.replyThreadRowId(replyThreads)?.let(::add)
            message.otherReplyThreadRows().forEach { add(replyThreads?.threadId(it) ?: it) }
        }
    }
    return messages.filter { message ->
        val owner = message.replyThreadRoot(replyThreads)
        message is ChatMessage.User && message.queued || message.key == runningTimelineKey || owner == null ||
            (owner !in loaded && (!olderMessages || replyThreads?.hasRoot(owner) != true))
    }
}

/** Counts replies with synced row IDs even when history has only loaded the root's page. */
fun ChatState.replyThreadCount(root: Long): Int {
    val synced = replyThreads?.membersOf(root).orEmpty()
    if (messages.any { it.hasReplyThreadRow(root, replyThreads) } && historyRead) {
        return messages.count { it.replyThreadRoot(replyThreads) == root }
    }
    return synced.size + messages.count { it.localThreadRoot() == root && it.replyThreadRowId(replyThreads) !in synced }
}

internal fun SessionMessage.threadSubmissionId(): String? =
    (displayMetadataObject(displayMetadata)?.get("submission_id") as? JsonPrimitive)?.contentOrNull

/** A missing live completion can be rebuilt only when history identifies that exact client submission. */
internal fun List<SessionMessage>.recoverBotReplyThreadTurns(
    threadsBySubmission: Map<String, Long>,
    running: Boolean,
): List<BotReplyThreadTurn> {
    if (threadsBySubmission.isEmpty()) return emptyList()
    val recovered = mutableListOf<BotReplyThreadTurn>()
    var promptIndex: Int? = null
    fun closeTurn(end: Int) {
        val start = promptIndex ?: return
        val prompt = this[start]
        val submission = prompt.threadSubmissionId() ?: return
        val root = threadsBySubmission[submission] ?: return
        val user = prompt.id?.takeUnless { it == root } ?: return
        val answer = historyToMessages(subList(start, end)).filterIsInstance<ChatMessage.Assistant>()
            .lastOrNull()?.replyThreadRowId()
        recovered += BotReplyThreadTurn(submission, root, user, answer)
    }
    forEachIndexed { index, row ->
        if (row.role == "user" && row.displayKind != "steer") {
            closeTurn(index)
            promptIndex = index.takeIf { row.threadSubmissionId() in threadsBySubmission }
        }
    }
    if (!running) closeTurn(size)
    return recovered
}
