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
    private var unfinished = emptyList<SessionMessage>()
    private val seenRows = mutableSetOf<Any>()
    private var offset = 0
    private val entries = linkedMapOf<String, SharedChatMedia>()
    private var hasOlder = true

    /** Looks for [count] matches, keeping the other files and any overflow for later tab or page changes. */
    suspend fun loadThrough(
        count: Int,
        images: Boolean? = null,
        onIndexed: suspend (ChatFilesHistoryResult) -> Unit = {},
    ): ChatFilesHistoryResult {
        // One extra local match keeps Show more available even at the end of a reset transcript.
        val saved = index?.read(count + 1, images).orEmpty()
        fun result(failed: Boolean = false): ChatFilesHistoryResult {
            val files = if (saved.isEmpty()) entries.values.toList() else
                (entries.values + saved).sortedByDescending { it.timestamp }.distinctBy { it.media.source }
            return ChatFilesHistoryResult(files, hasOlder, failed)
        }
        if (saved.isNotEmpty() && hasOlder) onIndexed(result())
        // An old local match cannot prove the intervening remote history has been checked.
        var remaining = count - entries.values.count { images == null || it.media.isImage == images }
        repeat(MAX_PAGES_PER_LOAD) {
            if (!hasOlder || remaining <= 0) return result()
            val page = readPage(offset, HISTORY_PAGE) ?: return result(failed = true)
            offset += page.size
            hasOlder = page.size >= HISTORY_PAGE
            // New messages can shift the offset. Keep only the split turn until its prompt arrives.
            val rows = page.filter { row -> (row.id ?: row.messageUid)?.let(seenRows::add) ?: true } + unfinished
            val complete = if (hasOlder) rows.fromFirstTurn(requirePrompt = true) else rows
            unfinished = rows.take(rows.size - complete.size)
            val added = sharedChatMedia(historyToMessages(complete)).filter { it.media.source !in entries }
            for (entry in added) entries[entry.media.source] = entry
            remaining -= added.count { images == null || it.media.isImage == images }
            index?.record(added)
        }
        return result()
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
