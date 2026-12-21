package dev.hermeskotlin.core.chat

import dev.hermeskotlin.core.sessions.SessionMessage

/**
 * Stored rows read per page: the newest on opening a chat, then older ones as the reader scrolls up. Rows count
 * tool results and each step of a turn, so a page holds a handful of turns.
 */
internal const val HISTORY_PAGE = 60

/** The most rows the dashboard hands out at once, for loading everything (to count rows for a branch). */
internal const val HISTORY_PAGE_MAX = 500

// A submitted prompt starts a turn even when hidden. Other hidden context can arrive mid-turn.
internal fun SessionMessage.isHiddenSubmission(): Boolean =
    role == "user" && isHidden && !displayMetadataObject(displayMetadata).string("submission_id").isNullOrBlank()

/**
 * A full page from its first prompt on: the rows before it are the tail of a turn the page cut in two. Shown, that
 * tail would be a reply of its own that merges into the turn's start, and changes key, once the page before loads;
 * left out, it comes whole with that page. A page without a prompt (one very long turn) is kept as it is unless the caller needs a complete turn.
 */
internal fun List<SessionMessage>.fromFirstTurn(requirePrompt: Boolean = false): List<SessionMessage> {
    // A user row the chat leaves out (a compaction reminder mid-turn, say) isn't a prompt.
    val first = indexOfFirst {
        it.isHiddenSubmission() || it.isHiddenReactionPrompt() || it.role == "user" && !it.isHidden && !TranscriptRows.leavesOut(it)
    }
    if (first < 0 && requirePrompt) return emptyList()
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
