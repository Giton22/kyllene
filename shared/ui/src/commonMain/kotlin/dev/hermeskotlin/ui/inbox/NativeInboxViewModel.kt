package dev.hermeskotlin.ui.inbox

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.hermeskotlin.core.connection.ConnectionState
import dev.hermeskotlin.core.connection.GatewayConnection
import dev.hermeskotlin.core.gateway.SavedGateway
import dev.hermeskotlin.core.inbox.NativeInboxApi
import dev.hermeskotlin.core.inbox.NativeInboxItem
import dev.hermeskotlin.ui.resources.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** What the gateway's own Inbox shows, above the herald-push one. */
data class NativeInboxUiState(
    /** The gateway answered `inbox.list`; false until it has, and while it can't (no such call, or a first look that failed). */
    val supported: Boolean = false,
    val items: List<NativeInboxItem> = emptyList(),
    /** Every unread run on the gateway, which may be more than [items] (the list is cut at a page). */
    val unreadCount: Int = 0,
    /** A look at the gateway is under way. */
    val loading: Boolean = false,
    /** Why the last look failed, for a gateway that listed its Inbox before: what it listed then still shows. */
    val error: Words? = null,
    val message: Words? = null,
)

/** What the gateway Inbox's list can ask for. */
interface NativeInboxActions {
    /** Marks [item] read, or unread, for every client of the gateway. */
    fun setRead(item: NativeInboxItem, read: Boolean)

    /** Opens [item]'s run as a chat; counts it read once it is finished. */
    fun open(item: NativeInboxItem)
}

/**
 * The gateway's own Inbox (`inbox.list`, `inbox.read`), beside the herald-push one: it needs no plugin and no
 * Notifications anywhere, and its read state is the gateway's, shared with every other client. A gateway that
 * can't list it, or a first look that fails, leaves the section out; the herald-push Inbox goes on as it was.
 *
 * What a job delivered here shows whatever this phone follows of it (#666): Off, Inbox (quiet) and Notify say
 * what the herald-push feed takes in and what notifies, not which of the gateway's own reports are seen.
 *
 * Like [InboxViewModel], it outlives a gateway switch: [bind] to another gateway starts clean and drops whatever
 * was still coming for the last one.
 */
@OptIn(FlowPreview::class)
class NativeInboxViewModel(
    private val api: NativeInboxApi,
    private val connection: GatewayConnection,
) : ViewModel(), NativeInboxActions {

    private val _state = MutableStateFlow(NativeInboxUiState())
    val state: StateFlow<NativeInboxUiState> = _state.asStateFlow()

    private var bound: SavedGateway? = null
    private var generation = 0
    private var visible = false

    /** The gateway said it has no such call: not asked again until the link or the gateway changes. */
    private var missing = false

    /** Counts the read-state changes made here, so a list asked before one doesn't undo it. */
    private var edits = 0
    private var loadJob: Job? = null
    private var pendingNativeOpen: String? = null

    private val _opened = Channel<NativeInboxItem>(Channel.BUFFERED)

    /** Runs to open as chats, each handed over once. */
    val opened: Flow<NativeInboxItem> = _opened.receiveAsFlow()

    init {
        // A run finished on the gateway: cron output arrives as a session change, so look again, once for a burst.
        viewModelScope.launch {
            connection.events.filter { it.type == "sessions.changed" || it.type == "cron.changed" }
                .debounce(1_000)
                .collect { if (visible && bound != null) load() }
        }
        viewModelScope.launch {
            connection.state.map { it is ConnectionState.Connected }.distinctUntilChanged().collect { connected ->
                if (connected) missing = false
                if (connected && bound != null) load()
            }
        }
    }

    fun bind(gateway: SavedGateway) {
        if (bound == gateway) return
        val first = bound == null
        bound = gateway
        generation++
        missing = false
        pendingNativeOpen = null
        loadJob?.cancel()
        if (!first) _state.value = NativeInboxUiState()
        load()
    }

    /** Whether the page shows: it reads the gateway again when it comes into sight. */
    fun setVisible(visible: Boolean) {
        val was = this.visible
        this.visible = visible
        if (visible && !was && bound != null) load()
    }

    fun dismissMessage() = _state.update { it.copy(message = null) }

    /** Opens [sessionId]'s report once the list can show it (a tapped notification); a missing one does nothing. */
    fun requestOpen(sessionId: String) {
        _state.value.items.firstOrNull { it.sessionId == sessionId }?.let { open(it) } ?: run { pendingNativeOpen = sessionId; if (bound != null) load() }
    }

    private fun load() {
        if (bound == null || missing) return
        loadJob?.cancel()
        val gen = generation
        val editsBefore = edits
        loadJob = viewModelScope.launch {
            // A look cut short for this one may have left its spinner.
            if (connection.state.value !is ConnectionState.Connected) {
                _state.update { it.copy(loading = false) }
                return@launch
            }
            _state.update { it.copy(loading = true) }
            val result = runCatching { api.list() }
            if (gen != generation) return@launch
            // One asked before a read state was changed here would put it back: the change looks again itself.
            if (edits != editsBefore) {
                _state.update { it.copy(loading = false) }
                return@launch
            }
            result.onSuccess { inbox ->
                _state.update { it.copy(supported = true, items = inbox.items.sortedByDescending { it.deliveredAt ?: Double.NEGATIVE_INFINITY }, unreadCount = inbox.unreadCount, loading = false, error = null) }
                val wanted = pendingNativeOpen
                if (wanted != null) {
                    pendingNativeOpen = null
                    inbox.items.firstOrNull { it.sessionId == wanted }?.let { open(it) }
                }
            }.onFailure { e ->
                if (e is CancellationException) throw e
                if (NativeInboxApi.unsupported(e)) missing = true
                // What was listed stays through a read that failed this time; with nothing yet there is no section.
                _state.update {
                    when {
                        missing -> NativeInboxUiState()
                        it.supported -> it.copy(loading = false, error = wordsThen(Res.string.inbox_gateway_load_failed, e.message))
                        else -> it.copy(loading = false)
                    }
                }
            }
        }
    }

    override fun setRead(item: NativeInboxItem, read: Boolean) {
        val was = _state.value.items.firstOrNull { it.sessionId == item.sessionId }?.unread ?: return
        if (was == !read) return
        val gen = generation
        edits++
        _state.update { it.withUnread(item.sessionId, unread = !read) }
        viewModelScope.launch {
            runCatching { api.setRead(item.sessionId, read) }
                .onSuccess { unread ->
                    if (gen != generation) return@onSuccess
                    _state.update { it.withUnread(item.sessionId, unread) }
                    // What every other client did meanwhile, and the gateway's own count.
                    load()
                }
                .onFailure { e ->
                    if (e is CancellationException) throw e
                    if (gen != generation) return@onFailure
                    _state.update { it.withUnread(item.sessionId, was).copy(message = wordsThen(Res.string.inbox_gateway_read_failed, e.message)) }
                }
        }
    }

    override fun open(item: NativeInboxItem) {
        // A run still going has no result to have read yet.
        if (item.unread && !item.running) setRead(item, read = true)
        _opened.trySend(item)
    }

    /** [sessionId]'s run held as [unread], and the count moved with it. */
    private fun NativeInboxUiState.withUnread(sessionId: String, unread: Boolean): NativeInboxUiState {
        val was = items.firstOrNull { it.sessionId == sessionId } ?: return this
        if (was.unread == unread) return this
        val moved = if (unread) 1 else -1
        return copy(
            items = items.map { if (it.sessionId == sessionId) it.copy(unread = unread) else it },
            unreadCount = (unreadCount + moved).coerceAtLeast(0),
        )
    }
}
