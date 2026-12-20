package dev.hermeskotlin.ui.inbox

import dev.hermeskotlin.core.inbox.NativeInbox
import dev.hermeskotlin.core.inbox.NativeInboxApi
import dev.hermeskotlin.core.inbox.NativeInboxItem
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** What the gateway Inbox section shows: still asking, the runs it holds, or nothing (an old gateway). */
sealed interface NativeInboxState {
    /** No answer yet. */
    data object Loading : NativeInboxState

    /** The runs, newest first, and how many of all the gateway's runs are unread. */
    data class Loaded(val inbox: NativeInbox) : NativeInboxState

    /** This gateway has no native Inbox (or the login may not use it): the section hides. */
    data object Unsupported : NativeInboxState

    /** Asking failed this time; the herald feed below still stands. */
    data class Failed(val message: String) : NativeInboxState
}

/**
 * The gateway's own Inbox (`inbox.list`/`inbox.read`) for the Inbox page: the finished runs of the gateway's
 * cron jobs, with the read state the gateway itself keeps, so it agrees with the webapp and desktop on the same
 * gateway. Needs no Notifications anywhere registration and no per-job following on this phone: what a job
 * delivered to the gateway's Inbox shows here whatever this phone picks (see [InboxViewModel]').
 *
 * One load at a time, like the rest of the page: a refresh while one is running is dropped, and a read the user
 * taps while a load is running still applies. A gateway with no native Inbox hides the section rather than
 * erroring the whole page.
 */
class NativeInboxViewModel(
    private val api: NativeInboxApi,
    private val scope: CoroutineScope? = null,
) {
    private val owner = scope ?: CoroutineScope(kotlinx.coroutines.Dispatchers.Main.immediate + Job())

    private val _state = MutableStateFlow<NativeInboxState>(NativeInboxState.Loading)

    /** What the section shows. */
    val state: StateFlow<NativeInboxState> = _state.asStateFlow()

    // An optimistic read/unread flip still awaiting the gateway's answer, keyed by session: the count the page
    // shows follows the flip at once, and the answer (or a failed call) settles it.
    private val pending = mutableMapOf<String, Boolean>()

    /** Asks the gateway anew. A load already running makes this a no-op. */
    fun refresh() {
        if (_state.value is NativeInboxState.Loading) return
        _state.value = NativeInboxState.Loading
        load()
    }

    /** The first ask, when the page opens. */
    fun load() {
        owner.launch {
            try {
                val inbox = api.list()
                pending.clear()
                _state.value = NativeInboxState.Loaded(inbox)
            } catch (e: Exception) {
                _state.value = if (NativeInboxApi.unsupported(e)) {
                    NativeInboxState.Unsupported
                } else {
                    NativeInboxState.Failed(e.message ?: "Couldn't load the gateway's Inbox.")
                }
            }
        }
    }

    /** Marks [sessionId]'s run read (or unread, when [read] is false), optimistically; the gateway's answer settles it. */
    fun setRead(sessionId: String, read: Boolean) {
        val loaded = _state.value as? NativeInboxState.Loaded ?: return
        val item = loaded.inbox.items.firstOrNull { it.sessionId == sessionId } ?: return
        if (item.unread == !read) return
        pending[sessionId] = read
        _state.value = NativeInboxState.Loaded(applyPending(loaded.inbox))
        owner.launch {
            try {
                val unread = api.setRead(sessionId, read)
                pending -= sessionId
                val now = _state.value as? NativeInboxState.Loaded ?: return@launch
                _state.value = NativeInboxState.Loaded(
                    now.inbox.copy(items = now.inbox.items.map { row ->
                        if (row.sessionId == sessionId) row.copy(unread = unread) else row
                    }, unreadCount = countUnread(now.inbox)),
                )
            } catch (e: Exception) {
                pending -= sessionId
                val now = _state.value as? NativeInboxState.Loaded ?: return@launch
                val shown = applyPending(now.inbox)
                _state.value = NativeInboxState.Failed(shown.inbox.items.firstOrNull { it.sessionId == sessionId }?.let { "Couldn't change whether that report is read." } ?: e.message ?: "Couldn't change whether that report is read.")
                    .let { failed ->
                        // Keep the settled rows on screen under the failure, so a failed flip doesn't blank the list.
                        NativeInboxState.Loaded(shown.inbox).also { _state.value = failed }
                    }
            }
        }
    }

    // The rows with every still-awaiting flip applied, and the unread count that goes with them (the gateway's
    // own count, shifted by the flips not yet answered) — what the page shows while a flip is in flight.
    private fun applyPending(inbox: NativeInbox): NativeInbox {
        if (pending.isEmpty()) return inbox
        val items = inbox.items.map { row ->
            val read = pending[row.sessionId] ?: return@map row
            row.copy(unread = !read)
        }
        return inbox.copy(items = items, unreadCount = countUnread(inbox).coerceAtLeast(0))
    }

    // How many of the gateway's runs are unread, with the flips in [pending] not yet answered counted as asked:
    // the gateway's count, plus one for each unread flip on a read row and minus one for each read flip on an
    // unread row. Best-effort when the gateway counts a subset, which is all the count is used for.
    private fun countUnread(inbox: NativeInbox): Int {
        var count = inbox.unreadCount
        for (row in inbox.items) {
            val read = pending[row.sessionId] ?: continue
            if (read && row.unread) count--
            if (!read && !row.unread) count++
        }
        return count.coerceAtLeast(0)
    }
}
