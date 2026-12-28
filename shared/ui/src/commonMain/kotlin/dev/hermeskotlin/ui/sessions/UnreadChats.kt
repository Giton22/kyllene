package dev.hermeskotlin.ui.sessions

import dev.hermeskotlin.core.chat.ChatMessage
import dev.hermeskotlin.core.chat.historyToMessages
import dev.hermeskotlin.core.gateway.GatewayUrl
import dev.hermeskotlin.core.network.ApiResult
import dev.hermeskotlin.core.sessions.SeenChats
import dev.hermeskotlin.core.sessions.SessionSummary
import dev.hermeskotlin.core.sessions.SessionsApi
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.transformLatest
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock

/** The list and the read positions of just its unread chats. Never advance a user's read marker for a silent wake. */
internal data class CheckedChats(val rows: List<SessionSummary>, val unread: Map<String, Double>, val pending: Set<String>)

/** Shared by the sidebar, other chats and share sheet. Check the same snapshot only once across collectors. */
internal class UnreadChats(
    private val api: SessionsApi,
    /** Reads take turns with other lists', when there are many of them. */
    private val turns: Semaphore? = null,
) {
    private data class Check(val scope: Pair<GatewayUrl, String?>, val row: SessionSummary, val read: Double)
    private val checked = linkedMapOf<Check, Boolean>()
    private val lock = Mutex()

    /** With [ask] false the gateway isn't asked about any chat, so those it would be stay pending. */
    @OptIn(ExperimentalCoroutinesApi::class)
    fun watch(
        rows: Flow<List<SessionSummary>>,
        seen: Flow<SeenChats?>,
        bound: Flow<Pair<GatewayUrl, String?>?>,
        refreshes: Flow<ListRead>,
        ask: Boolean = true,
    ) =
        combine(rows, seen, bound, ::Triple).distinctUntilChanged().transformLatest { (list, read, scope) ->
            val unread = mutableMapOf<String, Double>()
            val pending = mutableListOf<Check>()
            for (row in list) {
                val at = read?.readUpTo(row) ?: continue
                val shared = row.lastReadAt
                if (scope == null || shared == null || !shared.isFinite() || shared <= 0 ||
                    shared <= (read.markedUnread[row.id] ?: -1.0)
                ) {
                    unread[row.id] = at
                    continue
                }
                val check = Check(scope, row, shared)
                when (checked[check]) {
                    true -> unread[row.id] = at
                    false -> Unit
                    null -> pending += check
                }
            }
            val checking = pending.mapTo(mutableSetOf()) { it.row.id }
            emit(CheckedChats(list, unread.toMap(), checking.toSet()))
            while (ask && pending.isNotEmpty()) {
                val remaining = pending.iterator()
                while (remaining.hasNext()) {
                    val check = remaining.next()
                    val visible = lock.withLock {
                        checked[check] ?: visibleSinceRead(check)?.also {
                            if (checked.size >= 256) checked.remove(checked.keys.first())
                            checked[check] = it
                        }
                    }
                    // Keep the summary on incomplete history and retry only after a successful list refresh.
                    if (visible != null) remaining.remove()
                    val id = check.row.id
                    checking.remove(id)
                    if (visible == false) unread.remove(id) else unread[id] = check.read
                    emit(CheckedChats(list, unread.toMap(), checking.toSet()))
                }
                if (pending.isNotEmpty()) refreshes.first { it is ListRead.Done }
            }
        }

    private suspend fun visibleSinceRead(check: Check): Boolean? {
        val (url, profile) = check.scope
        val row = check.row
        val limit = 60
        repeat(4) { page ->
            val result = turns.inTurn { api.messages(url, row.id, limit, profile, offset = page * limit, inlineImages = false) }
            val history = (result as? ApiResult.Success)?.value ?: return null
            if (history.sessionId != row.id || history.messages.isEmpty()) return null
            val rows = history.messages
            val newer = rows.filter { (it.timestamp?.takeIf(Double::isFinite) ?: return null) > check.read }
            // A stale history response may not yet contain the turn that bumped the summary.
            if (page == 0 && newer.isEmpty()) return null
            if (newer.any { !it.isHidden && it.imageCount > 0 }) return true
            if (historyToMessages(newer).any { it.visibleActivity() }) return true
            if (rows.size < limit) {
                if ((row.messageCount ?: 0) > page * limit + rows.size) return null
                return false
            }
            if (newer.size < rows.size) return false
        }
        return null
    }

    private fun ChatMessage.visibleActivity(): Boolean = when (this) {
        is ChatMessage.User -> !hidden
        is ChatMessage.Assistant -> text.isNotBlank() || commentary.isNotEmpty() || tools.any { it.generatedImage != null }
        else -> true
    }
}
