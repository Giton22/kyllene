package dev.hermeskotlin.core.chat

import dev.hermeskotlin.core.sessions.SessionMessage

/**
 * Stored rows read per page: the newest on opening a chat, then older ones as the reader scrolls up. Rows count
 * tool results and each step of a turn, so a page holds a handful of turns.
 */
internal const val HISTORY_PAGE = 60

/** The most rows the dashboard hands out at once, for loading everything (to count rows for a branch). */
internal const val HISTORY_PAGE_MAX = 500

/** Bounds how many raw pages one displayable page read fetches: 50 pages of the dashboard's most is 25,000 rows. */
internal const val MAX_HISTORY_PAGES = 50

/** Displayable rows in [rows]: visible messages, steps and their tool results; hidden/wake rows don't count. */
internal fun List<SessionMessage>.displayableMessageCount(): Int = displayableIndices().size

/** A shared raw-page allowance so nested paging calls stay within one total bound. */
internal class PageBudget(var remaining: Int) {
    fun take(): Boolean {
        if (remaining <= 0) return false
        remaining--
        return true
    }
}

/**
 * Raw rows fetched for one displayable page, newest last: [rows] are all fetched rows in transcript order,
 * [rawCount] is how many raw rows from the requested offset they cover, [exhausted] says history started.
 */
internal data class DisplayablePage(
    val rows: List<SessionMessage>,
    val rawCount: Int,
    val exhausted: Boolean,
) {
    val hasOlderRaw: Boolean get() = !exhausted
}

/**
 * Reads raw pages until [need] displayable messages, history start or [maxPages]/[budget]; null on a failed read.
 * Repeated pages or a gateway ignoring offset end as history start. The kept rows are cut deterministically at the
 * quota and turn boundary so a page doesn't overshoot.
 */
internal suspend fun readDisplayablePage(
    fetch: suspend (offset: Int, limit: Int) -> List<SessionMessage>?,
    need: Int,
    limit: Int,
    startOffset: Int = 0,
    maxPages: Int = MAX_HISTORY_PAGES,
    budget: PageBudget? = null,
): DisplayablePage? {
    if (need <= 0 || limit <= 0) return DisplayablePage(emptyList(), 0, exhausted = true)
    var accumulated: List<SessionMessage> = emptyList()
    var offset = startOffset
    var pages = 0
    var rawExhausted = false
    var previous: List<SessionMessage>? = null
    while (pages < maxPages) {
        if (budget != null && !budget.take()) break
        val page = fetch(offset, limit) ?: return null
        pages++
        if (page.isEmpty()) {
            rawExhausted = true
            break
        }
        val firstId = page.firstOrNull()?.id
        if (page == previous || (firstId != null && firstId == previous?.firstOrNull()?.id)) {
            rawExhausted = true
            break
        }
        accumulated = page + accumulated
        previous = page
        if (page.size < limit) {
            rawExhausted = true
            break
        }
        if (accumulated.displayableMessageCount() >= need) break
        val nextOffset = offset + page.size
        if (nextOffset <= offset) {
            rawExhausted = true
            break
        }
        offset = nextOffset
    }
    val indices = accumulated.displayableIndices()
    var cut = false
    val startIndex = if (indices.size > need) {
        var start = indices[indices.size - need]
        if (!accumulated[start].isTurnStart()) {
            for (index in start - 1 downTo 0) {
                if (accumulated[index].isTurnStart()) {
                    start = index
                    break
                }
            }
        }
        if (start > 0) cut = true
        start
    } else 0
    val rows = if (startIndex > 0) accumulated.drop(startIndex) else accumulated
    return DisplayablePage(rows, rows.size, exhausted = rawExhausted && !cut)
}

private fun List<SessionMessage>.displayableIndices(): List<Int> {
    val visibleCalls = HashSet<String>()
    for (row in this) {
        if (row.role == "assistant" && row.displayKind != "failed_turn" &&
            historyToMessages(listOf(row)).any { it is ChatMessage.Assistant }
        ) {
            row.storedToolCalls.forEach { call -> call.id?.let { visibleCalls += it } }
        }
    }
    return indices.filter { index ->
        val row = this[index]
        when (row.role) {
            "user", "assistant" -> row.isVisibleInTranscript()
            "tool" -> row.toolCallId != null && row.toolCallId in visibleCalls
            else -> false
        }
    }
}

// A submitted prompt starts a turn even when hidden. Other hidden context can arrive mid-turn.
internal fun SessionMessage.isHiddenSubmission(): Boolean =
    role == "user" && isHidden && !displayMetadataObject(displayMetadata).string("submission_id").isNullOrBlank()

/**
 * Whether this row starts a turn: a visible prompt, a hidden submitted prompt, or a hidden reaction prompt. A user
 * row the chat leaves out (a compaction reminder mid-turn, say) isn't one.
 */
private fun SessionMessage.isTurnStart(): Boolean =
    isHiddenSubmission() || isHiddenReactionPrompt() ||
        role == "user" && !isHidden && !TranscriptRows.leavesOut(this)

/**
 * A full page from its first prompt on: the rows before it are the tail of a turn the page cut in two. Shown, that
 * tail would be a reply of its own that merges into the turn's start, and changes key, once the page before loads;
 * left out, it comes whole with that page. A page without a prompt (one very long turn) is kept as it is.
 */
internal fun List<SessionMessage>.fromFirstTurn(): List<SessionMessage> {
    val first = indexOfFirst { it.isTurnStart() }
    return if (first > 0) drop(first) else this
}

/**
 * The loaded rows with the newest [page] laid over their end: everything from the page's first row on is replaced,
 * which also drops rows an `/undo` took away. Null when the page doesn't reach back to a loaded row, so the older
 * rows can't be joined to it without a hole.
 */
internal fun List<SessionMessage>.withNewest(page: List<SessionMessage>): List<SessionMessage>? {
    if (isEmpty()) return page
    val firstId = page.firstOrNull()?.id ?: return null
    val at = indexOfFirst { it.id == firstId }
    return if (at >= 0) take(at) + page else null
}

/**
 * The loaded rows with a full newest [page] joined on. The page as read goes first: the turn it cuts in two may
 * start in the loaded rows, even when the page's first prompt is newer than all of them (a long turn since).
 * Rows that were themselves trimmed to a prompt may lack the page's first rows, so it's joined from its first
 * prompt then. Null when neither meets the loaded rows.
 */
internal fun List<SessionMessage>.withNewestFull(page: List<SessionMessage>): List<SessionMessage>? =
    if (isEmpty()) page.fromFirstTurn() else withNewest(page) ?: withNewest(page.fromFirstTurn())

/**
 * The loaded rows after [page], the newest page as read now (fetched [HISTORY_PAGE] at a time): the whole transcript
 * when it fit, else joined to what's loaded. Null when it can't be joined.
 */
internal fun List<SessionMessage>.afterNewestPage(page: List<SessionMessage>, limit: Int = HISTORY_PAGE): List<SessionMessage>? =
    if (page.size < limit) page else withNewestFull(page)

/** The loaded rows after [page], the newest displayable page now, whole when the transcript ended. */
internal fun List<SessionMessage>.afterNewestPage(page: DisplayablePage): List<SessionMessage>? =
    if (page.exhausted) page.rows else withNewestFull(page.rows)
