package dev.hermeskotlin.core.chat

import dev.hermeskotlin.core.sessions.SessionMessage

data class ChatFilesHistoryResult(
    val entries: List<SharedChatMedia>,
    val hasOlder: Boolean,
    val failed: Boolean,
)

/** Reads stored media for one open Chat Files screen without changing transcript paging. */
class ChatFilesHistory(private val readPage: suspend (offset: Int, limit: Int) -> List<SessionMessage>?) {
    private var rows = emptyList<SessionMessage>()
    private val seenRows = mutableSetOf<Any>()
    private var offset = 0
    private var entries = emptyList<SharedChatMedia>()
    private var hasOlder = true

    /** Looks for [count] matches, keeping the other files and any overflow for later tab or page changes. */
    suspend fun loadThrough(count: Int, matches: (ReplyMedia) -> Boolean): ChatFilesHistoryResult {
        repeat(MAX_PAGES_PER_LOAD) {
            if (!hasOlder || entries.count { matches(it.media) } >= count) {
                return ChatFilesHistoryResult(entries, hasOlder, failed = false)
            }
            val page = readPage(offset, HISTORY_PAGE) ?: return ChatFilesHistoryResult(entries, hasOlder, failed = true)
            hasOlder = page.size >= HISTORY_PAGE
            // New rows at the gateway can shift the offsets. Count every row read, including overlaps,
            // so walking backwards still makes progress, but only pass each stored row to the reducer once.
            offset += page.size
            rows = page.filter { row ->
                val key = row.id ?: row.messageUid
                key == null || seenRows.add(key)
            } + rows
            // Keep the cut turn's raw rows for the next page, which can supply its tool calls and prompt.
            val completeRows = if (hasOlder) rows.fromFirstTurn() else rows
            entries = sharedChatMedia(historyToMessages(completeRows))
        }
        return ChatFilesHistoryResult(entries, hasOlder, failed = false)
    }
}

private const val MAX_PAGES_PER_LOAD = 4
