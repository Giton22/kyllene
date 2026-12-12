package dev.hermeskotlin.core.chat

import dev.hermeskotlin.core.cache.OfflineCache
import dev.hermeskotlin.core.gateway.GatewayUrl
import dev.hermeskotlin.core.sessions.SessionMessage
import kotlinx.coroutines.flow.Flow

data class ChatFilesHistoryResult(
    val entries: List<SharedChatMedia>,
    val hasOlder: Boolean,
    val failed: Boolean,
)

/** Reads stored media for one open Chat Files screen without changing transcript paging. */
class ChatFilesHistory(
    private val index: OfflineCache.ChatFiles? = null,
    private val readPage: suspend (offset: Int, limit: Int) -> List<SessionMessage>?,
) {
    private var rows = emptyList<SessionMessage>()
    private val seenRows = mutableSetOf<Any>()
    private var offset = 0
    private var entries = emptyList<SharedChatMedia>()
    private var hasOlder = true

    /** Looks for [count] matches, keeping the other files and any overflow for later tab or page changes. */
    suspend fun loadThrough(
        count: Int,
        onIndexed: suspend (ChatFilesHistoryResult) -> Unit = {},
        matches: (ReplyMedia) -> Boolean,
    ): ChatFilesHistoryResult {
        // One extra local match keeps Show more available even at the end of a reset transcript.
        val saved = index?.read(count + 1).orEmpty()
        fun combined() = if (saved.isEmpty()) entries else
            (entries + saved).sortedByDescending { it.timestamp }.distinctBy { it.media.source }
        var available = combined()
        if (saved.isNotEmpty() && hasOlder) onIndexed(ChatFilesHistoryResult(available, hasOlder, failed = false))
        repeat(MAX_PAGES_PER_LOAD) {
            if (!hasOlder || offset > 0 && available.count { matches(it.media) } >= count) {
                return ChatFilesHistoryResult(available, hasOlder, failed = false)
            }
            val page = readPage(offset, HISTORY_PAGE) ?: return ChatFilesHistoryResult(available, hasOlder, failed = true)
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
            val found = sharedChatMedia(historyToMessages(completeRows))
            val previous = entries
            entries = found
            available = combined()
            if (index != null) {
                val known = previous.toHashSet()
                index.record(found.filterNot { it in known })
            }
        }
        return ChatFilesHistoryResult(available, hasOlder, failed = false)
    }
}

private const val MAX_PAGES_PER_LOAD = 4

/** Follow the same completed replies that the chat displays, including older pages the reader opens. */
internal suspend fun OfflineCache.indexChatFiles(gateway: GatewayUrl, profile: String?, states: Flow<ChatState>) {
    var previous = emptyList<ChatMessage>()
    var owner: String? = null
    states.collect { state ->
        val id = state.storedSessionId ?: return@collect
        val messages = state.messages
        if (owner == id && messages === previous) return@collect
        if (owner != id) previous = emptyList()
        owner = id
        val changed = messages.filterIndexed { position, message ->
            message is ChatMessage.Assistant && !message.streaming && previous.getOrNull(position) !== message
        }
        previous = messages
        if (changed.isNotEmpty()) {
            chatFiles(gateway, profile, id).record(sharedChatMedia(changed, unservableEchoes(messages)))
        }
    }
}
