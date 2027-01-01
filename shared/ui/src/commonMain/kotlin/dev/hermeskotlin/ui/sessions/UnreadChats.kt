package dev.hermeskotlin.ui.sessions

import dev.hermeskotlin.core.chat.ChatMessage
import dev.hermeskotlin.core.chat.historyToMessages
import dev.hermeskotlin.core.gateway.GatewayUrl
import dev.hermeskotlin.core.network.ApiResult
import dev.hermeskotlin.core.sessions.SeenChats
import dev.hermeskotlin.core.sessions.SessionMessage
import dev.hermeskotlin.core.sessions.SessionSummary
import dev.hermeskotlin.core.sessions.SessionsApi
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** The list and the read positions of just its unread chats. Never advance a user's read marker for a silent wake. */
internal data class CheckedChats(val rows: List<SessionSummary>, val unread: Map<String, Double>, val pending: Set<String>)

/**
 * Whether an unread chat has something to show, from its history: a turn that ended silently leaves none. Shared by
 * the sidebar, other chats and share sheet. A history page is heavy (tool results, reasoning), so what was read is
 * kept, and a chat that moves on is read only from where the last look ended.
 */
internal class UnreadChats(
    private val api: SessionsApi,
    /** Counts the list's successful reads: what couldn't be read or settled is tried again after the next one. */
    private val listsRead: StateFlow<Int>,
) {
    /** A chat since it was last read. */
    private data class Check(val gateway: GatewayUrl, val profile: String?, val id: String, val read: Double)

    /**
     * The part of a list row that moves with its history; a new title says nothing about replies. Two lists can hold
     * the same chat, one of them older: that one never asks for another look.
     */
    private class Stamp(row: SessionSummary) {
        val messages = row.messageCount ?: 0
        val activityAt = row.activityAt ?: 0.0
        fun isBehind(row: Stamp) = compareValuesBy(row, this, { it.activityAt }, { it.messages }) > 0
        /** An undo or a compression: the count goes down, the activity doesn't. */
        fun hadMore(row: Stamp) = row.messages < messages && row.activityAt >= activityAt
    }

    private enum class Answer { Reply, Silent, Unsure }

    private data class History(
        /** The list row that [answer] is for; null before the first answer. */
        val stamp: Stamp? = null,
        val answer: Answer? = null,
        /** The rows read so far, from the newest back without a gap. None of them shows anything. */
        val silent: Set<Long> = emptySet(),
        /** The list row's message count when [silent] was read, to know how many rows have come since. */
        val messages: Int = 0,
        /** Those of them with a tool call whose result wasn't stored yet: it can still bring a picture. */
        val unanswered: List<SessionMessage> = emptyList(),
        /** What reading back as far as it goes came to; null while there are older rows to read. */
        val end: Answer? = null,
        /** [listsRead] when a read failed or fell short, to try again after the next one. */
        val retryAfter: Int? = null,
        /** How many rows a history had that fell short: once it has as many again, it is taken as it is. */
        val fellShort: Int? = null,
    )

    private class Listed(
        val rows: List<SessionSummary>,
        val seen: SeenChats?,
        val running: Map<String, Boolean>,
        private val scope: Pair<GatewayUrl, String?>?,
    ) {
        /** The unread chats whose history can be checked: those with a shared read time, and not marked unread. */
        val checks: Map<Check, SessionSummary> = rows.filter { checkOf(it) != null }.groupBy { it.id }.values
            .map { same -> same.maxWith(compareBy({ it.activityAt }, { it.lastReadAt })) }.associateBy { checkOf(it)!! }

        fun checkOf(row: SessionSummary): Check? {
            val shared = row.lastReadAt
            if (scope == null || seen?.readUpTo(row) == null || shared == null || !shared.isFinite() || shared <= 0 ||
                shared <= (seen.markedUnread[row.id] ?: -1.0)
            ) return null
            return Check(scope.first, scope.second, row.id, shared)
        }
    }

    private val histories = MutableStateFlow<Map<Check, History>>(emptyMap())
    private val lock = Mutex()

    /** [running]: chats with a turn under way. They show no dot, so their history waits for the turn's end. */
    @OptIn(ExperimentalCoroutinesApi::class)
    fun watch(
        rows: Flow<List<SessionSummary>>,
        seen: Flow<SeenChats?>,
        bound: Flow<Pair<GatewayUrl, String?>?>,
        running: Flow<Map<String, Boolean>> = flowOf(emptyMap()),
    ): Flow<CheckedChats> = bound.distinctUntilChanged().flatMapLatest { scope ->
        channelFlow {
            val latest = MutableStateFlow<Listed?>(null)
            val lists = latest.filterNotNull()
            launch {
                combine(rows, seen, running) { rows, seen, running -> Listed(rows, seen, running, scope) }.collect { latest.value = it }
            }
            launch {
                combine(lists, histories) { list, histories -> list.checked(histories) }
                    .distinctUntilChanged().collect { send(it) }
            }
            // The list moves every few seconds while agents work. It never cuts a read short: that would only
            // start the same download over.
            combine(lists, listsRead) { _, _ -> }.conflate().collect {
                while (true) {
                    val due = lists.first().due().ifEmpty { break }
                    for (check in due) {
                        val row = lists.first().checks[check] ?: continue
                        coroutineScope {
                            val reading = launch { lock.withLock { if (isDue(check, row)) look(check, row) } }
                            // Read, marked or gone meanwhile: nobody waits for it.
                            val left = launch {
                                lists.first { check !in it.checks }
                                reading.cancel()
                            }
                            reading.join()
                            left.cancel()
                        }
                    }
                }
            }
        }
    }

    private fun Listed.checked(histories: Map<Check, History>): CheckedChats {
        val unread = mutableMapOf<String, Double>()
        for (row in rows) if (checkOf(row) == null) seen?.readUpTo(row)?.let { unread[row.id] = it }
        val pending = mutableSetOf<String>()
        for ((check, row) in checks) {
            val history = histories[check]
            // Unsure keeps the summary's word for it.
            if (history?.answer == Answer.Reply || history?.answer == Answer.Unsure) unread[row.id] = check.read
            if (history.isBehind(row)) pending += row.id
        }
        return CheckedChats(rows, unread, pending)
    }

    private fun Listed.due(): List<Check> = checks.filter { (check, row) -> running[row.id] != true && isDue(check, row) }.keys.toList()

    private fun isDue(check: Check, row: SessionSummary): Boolean {
        val history = histories.value[check]
        return history.isBehind(row) || history?.retryAfter != null && history.retryAfter != listsRead.value
    }

    /** The chat moved on since the answer. A reply stays one until the chat is read, unless rows were taken back. */
    private fun History?.isBehind(row: SessionSummary): Boolean {
        val stamp = this?.stamp ?: return true
        return if (answer == Answer.Reply) stamp.hadMore(Stamp(row)) else stamp.isBehind(Stamp(row))
    }

    private suspend fun look(check: Check, row: SessionSummary) {
        val stamp = Stamp(row)
        val last = histories.value[check]
        // An undo or a compression changed the rows themselves, so nothing read before counts.
        val known = last?.takeUnless { it.stamp?.hadMore(stamp) == true } ?: History()
        var joined = known.silent.isEmpty()
        var rows = emptyList<SessionMessage>()
        var offset = 0
        // The new rows and one that is known, to see that nothing lies between them.
        var limit = if (joined) FIRST_ROWS else (stamp.messages - known.messages + 1).coerceIn(1, PAGE_ROWS)
        while (true) {
            val result = api.messages(check.gateway, row.id, limit, check.profile, offset = offset, inlineImages = false)
            val history = (result as? ApiResult.Success)?.value
            if (history == null) {
                val reached = histories.value[check] ?: known
                return save(check, reached.copy(stamp = stamp, answer = Answer.Unsure, retryAfter = listsRead.value))
            }
            val page = history.messages
            val newer = page.filter { message -> message.timestamp?.let { it.isFinite() && it > check.read } == true }
            rows = newer + rows
            val read = known.unanswered + rows
            if (newer.any { !it.isHidden && it.imageCount > 0 } || historyToMessages(read).any { it.visibleActivity() }) {
                return save(check, History(stamp, Answer.Reply))
            }
            val met = newer.any { it.id in known.silent }
            joined = joined || met
            val ids = rows.mapNotNullTo(mutableSetOf()) { it.id }
            val silent = if (joined) known.silent + ids else ids
            val total = offset + page.size
            // A history that lags behind the list may not yet hold the turn that bumped the summary, and a chat that was
            // just compressed answers under its new id before the list has it.
            if (history.sessionId != row.id || offset == 0 && newer.isEmpty() || page.size < limit && stamp.messages > total) {
                val again = last?.fellShort == total && last.stamp?.isBehind(stamp) == false
                return save(
                    check,
                    History(
                        stamp, Answer.Unsure, silent, stamp.messages, read.unanswered(),
                        retryAfter = listsRead.value.takeUnless { again }, fellShort = total,
                    ),
                )
            }
            offset = if (joined) maxOf(total, silent.size) else total
            val end = when {
                page.any { it.timestamp?.isFinite() != true } -> Answer.Unsure
                newer.size < page.size || page.size < limit -> Answer.Silent
                met && known.end != null -> known.end
                offset >= MAX_ROWS -> Answer.Unsure
                else -> null
            }
            if (end != null) return save(check, History(stamp, end, silent, stamp.messages, read.unanswered(), end))
            // Kept page by page, so a look cut short goes on from here.
            if (joined) save(check, known.copy(silent = silent, messages = stamp.messages, unanswered = read.unanswered()))
            limit = minOf(PAGE_ROWS, MAX_ROWS - offset)
        }
    }

    /** Drops what was kept from before the chat was last read. */
    private fun save(check: Check, history: History) = histories.update { all ->
        all.filterKeys { it.read >= check.read || it.copy(read = check.read) != check } + (check to history)
    }

    private fun List<SessionMessage>.unanswered(): List<SessionMessage> {
        val results = mapNotNullTo(mutableSetOf()) { it.toolCallId }
        return filter { row -> row.storedToolCalls.any { it.id != null && it.id !in results } }.distinct()
    }

    private fun ChatMessage.visibleActivity(): Boolean = when (this) {
        is ChatMessage.User -> !hidden
        is ChatMessage.Assistant -> text.isNotBlank() || commentary.isNotEmpty() || tools.any { it.generatedImage != null }
        else -> true
    }

    internal companion object {
        /** Most replies are among a chat's last few rows, so a look starts with these. */
        const val FIRST_ROWS = 10
        private const val PAGE_ROWS = 60

        /** After this many silent rows the summary's word stands: older ones aren't worth the download. */
        private const val MAX_ROWS = 240
    }
}
