package dev.hermeskotlin.ui.sessions

import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.runtime.snapshotFlow
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.hermeskotlin.core.auth.AuthApi
import dev.hermeskotlin.core.auth.AuthUser
import dev.hermeskotlin.core.cache.OfflineCache
import dev.hermeskotlin.core.chat.AttentionTracker
import dev.hermeskotlin.core.chat.DraftStore
import dev.hermeskotlin.core.chat.LastChatStore
import dev.hermeskotlin.core.chat.Waiting
import dev.hermeskotlin.core.sessions.SeenChats
import dev.hermeskotlin.core.sessions.SeenStore
import kotlinx.coroutines.flow.combine
import dev.hermeskotlin.core.connection.ConnectionState
import dev.hermeskotlin.core.connection.GatewayConnection
import dev.hermeskotlin.core.gateway.GatewayUrl
import dev.hermeskotlin.core.gateway.GatewayRepository
import dev.hermeskotlin.core.gateway.SavedGateway
import dev.hermeskotlin.core.media.MediaApi
import dev.hermeskotlin.core.network.ApiResult
import dev.hermeskotlin.core.network.errorMessage
import dev.hermeskotlin.core.profiles.ProfileRoster
import dev.hermeskotlin.core.profiles.ProfileStore
import dev.hermeskotlin.core.profiles.ProfilesApi
import dev.hermeskotlin.core.projects.FolderListing
import dev.hermeskotlin.core.projects.Project
import dev.hermeskotlin.core.projects.ProjectsApi
import dev.hermeskotlin.core.rpc.RpcException
import dev.hermeskotlin.core.sessions.SessionListFilter
import dev.hermeskotlin.core.sessions.CRON_SOURCE
import dev.hermeskotlin.core.sessions.ChatListGatewayFilter
import dev.hermeskotlin.core.sessions.ChatListPrefsStore
import dev.hermeskotlin.core.sessions.SessionSummary
import dev.hermeskotlin.core.sessions.SessionsApi
import dev.hermeskotlin.core.threads.ChatThread
import dev.hermeskotlin.core.threads.FreshChat
import dev.hermeskotlin.core.threads.ThreadsRepository
import dev.hermeskotlin.core.threads.movedPast
import dev.hermeskotlin.core.threads.ordered
import dev.hermeskotlin.core.threads.renamed
import dev.hermeskotlin.core.threads.withoutThread
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.isActive
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch
import kotlin.time.Clock
import dev.hermeskotlin.ui.resources.*
import org.jetbrains.compose.resources.StringResource

data class SessionsUiState(
    val sessions: List<SessionSummary> = emptyList(),
    val filter: SessionListFilter = SessionListFilter.Recent,
    /** Nothing loaded yet for this filter. */
    val loading: Boolean = true,
    val refreshing: Boolean = false,
    val loadingMore: Boolean = false,
    val canLoadMore: Boolean = false,
    /**
     * Where the next page starts in the gateway's list: the rows it has paged through, not the rows held, since it
     * appends every pinned chat a page missed after that page's rows.
     */
    val nextOffset: Int = 0,
    /** The list itself failed to load. */
    val error: String? = null,
    /** When the rows shown were saved on this device (epoch ms): the gateway couldn't be read. Null once it has been. */
    val savedCopyAt: Long? = null,
    /** Results for the search box; null while it is empty. */
    val searchResults: List<SessionSummary>? = null,
    /** The words [searchResults] answer, trimmed; a box typed on since holds results for something else. */
    val searchedFor: String? = null,
    val searching: Boolean = false,
    /** One-off feedback for a failed row action, cleared by [SessionsViewModel.dismissMessage]. */
    val message: Said? = null,
    val sessionExpired: Boolean = false,
    /** The last archive or unarchive, which "Undo" can take back for a few seconds. */
    val undo: ArchiveUndo? = null,
    /** The gateway's projects that have chats; empty when it has none or the read hasn't come in. */
    val projects: List<Project> = emptyList(),
    /** The project list was read, so a project can be made here even before there are any. */
    val canMakeProjects: Boolean = false,
    /** The project the recent list is narrowed to; null for every chat. */
    val project: Project? = null,
    /** [project]'s chats; null while they load (or with no project picked). */
    val projectSessions: List<SessionSummary>? = null,
    /** How the chats are ordered. */
    val sort: ChatSort = ChatSort.Recent,
    /** The chats narrowed to one source, or to any when null. */
    val source: String? = null,
    /** The chats narrowed to one model, or to any when null. */
    val model: String? = null,
    /** Leaves out the scheduled jobs' runs. */
    val hideScheduled: Boolean = false,
    /** The pinned chats sit first; off, they stay where the order puts them. */
    val pinsFirst: Boolean = true,
) {
    /** The recent list as it shows: [project]'s chats, or every loaded chat. */
    val listed: List<SessionSummary> get() = if (project != null) projectSessions.orEmpty() else sessions
}

/** One row's original position in each list before it was archived (or unarchived), so Undo can put it back. */
data class ArchivedRow(
    val session: SessionSummary,
    val index: Int,
    val searchIndex: Int,
    val projectIndex: Int = -1,
)

/**
 * [session] (and every row in [rows] for a bulk action) as it was before it was archived (or unarchived), where it
 * sat in the list and in the search results for [query], and the list it was in ([gateway], [profile], [filter]).
 * [atMillis]: when the gateway agreed, so the offer doesn't start over when the screen comes back.
 */
data class ArchiveUndo(
    val session: SessionSummary,
    val index: Int,
    val searchIndex: Int,
    /** The project the list was narrowed to, and where the row sat in it. */
    val projectId: String? = null,
    val projectIndex: Int = -1,
    val gateway: GatewayUrl? = null,
    val profile: String? = null,
    val filter: SessionListFilter = SessionListFilter.Recent,
    val query: String = "",
    val atMillis: Long = 0,
    val rows: List<ArchivedRow> = listOf(ArchivedRow(session, index, searchIndex, projectIndex)),
) {
    /** How many chats were archived or unarchived together. */
    val count: Int get() = rows.size

    /** What happened, for the toast: Archived, or Unarchived. */
    val message: StringResource get() = if (session.archived) Res.string.sessions_unarchived else Res.string.sessions_archived
}

/** The recent list narrowed to what's running, or to chats waiting on the user or with a reply not yet read. */
enum class AttentionFilter(val label: StringResource) {
    All(Res.string.sessions_filter_all),
    Running(Res.string.sessions_status_running),
    NeedsAttention(Res.string.sessions_filter_needs_you),
    Unread(Res.string.sessions_filter_unread),
    Pinned(Res.string.sessions_filter_pinned),
    Drafts(Res.string.sessions_filter_drafts),
}

/**
 * What a row says about its chat besides the title, in words. [running]: a turn is going right now. [unread]:
 * activity since the chat was last read, which a running turn's own prompt, tool calls and heartbeats are too.
 */
data class RowStatus(val waiting: Waiting? = null, val unread: Boolean = false, val running: Boolean = false) {
    /** A reply not yet read: a running turn isn't one until it ends, as in Hermes Desktop. */
    val newReply: Boolean get() = unread && !running
    val needsAttention: Boolean get() = waiting != null || newReply
}

/**
 * What a row's menu offers for its read state: Mark read (false) for a chat with a reply not yet read, Mark unread
 * (true) for one with nothing new, or neither (null) while a turn runs in it. The chat that's [open] is being read,
 * so it can't be marked unread.
 */
internal fun RowStatus?.readMark(open: Boolean): Boolean? = when {
    this?.running == true -> null
    this?.unread == true -> false
    open -> null
    else -> true
}

/**
 * The chats being read, which can't be marked unread: the one open in the chat's place ([openSessionId]), also while
 * a page covers it, as going back to it doesn't read it again, and those open in windows of their own ([windowed]).
 */
internal fun chatsBeingRead(openSessionId: String?, windowed: Set<String>): Set<String> = windowed + listOfNotNull(openSessionId)

/** The gateway and profile a list is of; null [profile] is the gateway's launch profile. */
data class ListBinding(val gateway: SavedGateway, val profile: String?)

/** A read of the list from the gateway, or the list no longer standing for the gateway's chats. */
sealed interface ListRead {
    /** Asked of [gateway] for [profile]'s chats in [filter]. */
    data class Asked(val gateway: GatewayUrl, val profile: String?, val filter: SessionListFilter) : ListRead

    /** The read of [filter] came back with the rows. */
    data class Done(val filter: SessionListFilter) : ListRead

    /** The link went: events may be missed meanwhile, so the list must be read again before it counts. */
    data object Stale : ListRead
}

/**
 * Another signed-in gateway's chat list, as the sidebar last read it: its rows and the profile they are of.
 * No live socket is held for it, so its rows have no running, waiting or read marks; they are opened by switching
 * to that gateway.
 */
data class GatewayChats(
    val gateway: SavedGateway,
    val profile: String?,
    val sessions: List<SessionSummary> = emptyList(),
    val loading: Boolean = true,
)

/**
 * Stored-session browser: list (REST, paged), search, and row actions. Refetches when the gateway
 * broadcasts `sessions.changed` / `session.title`, and after each reconnect (events may have been missed).
 * Marks chats waiting on the user ([AttentionTracker]) and ones with a reply not yet read ([SeenStore]).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SessionsViewModel(
    private val api: SessionsApi,
    private val auth: AuthApi,
    private val connection: GatewayConnection,
    private val lastChats: LastChatStore,
    private val profiles: ProfilesApi,
    attention: AttentionTracker,
    private val seenStore: SeenStore,
    private val drafts: DraftStore,
    private val projectsApi: ProjectsApi,
    /** The threads, shared with the open chat so `/new` there starts its thread fresh. */
    private val threadsRepo: ThreadsRepository,
    /** The list as last read, shown while the gateway can't be. */
    private val cache: OfflineCache? = null,
    /** Makes a new project's folder on the gateway's machine. */
    private val files: MediaApi? = null,
    /** Saves the filters and order for the next launch, and reads them back. */
    private val listPrefs: ChatListPrefsStore? = null,
    /** The saved gateways: the other signed-in ones' chats are listed beside the bound gateway's. */
    private val gateways: GatewayRepository? = null,
    /** The profile picked on each gateway, whose other gateways' chats are listed. */
    private val profileStore: ProfileStore? = null,
) : ViewModel() {

    /** Stamps an archive's undo offer, so it runs out on time even if the screen goes and comes back. */
    internal var clock: Clock = Clock.System

    val connectionState: StateFlow<ConnectionState> = connection.state

    /** The profile's threads, in their order. */
    val threads: StateFlow<List<ChatThread>> = threadsRepo.threads

    private val bound = MutableStateFlow<Pair<GatewayUrl, String?>?>(null)

    /** The gateway and profile the list (and its projects) are of; null before the first. */
    val listedFor: StateFlow<Pair<GatewayUrl, String?>?> = bound.asStateFlow()

    private val _attentionFilter = MutableStateFlow(AttentionFilter.All)
    val attentionFilter: StateFlow<AttentionFilter> = _attentionFilter.asStateFlow()

    /** What the user has read of the listed chats; null until bound. */
    internal val seen: StateFlow<SeenChats?> = bound
        .flatMapLatest { scope -> scope?.let { (url, profile) -> seenStore.seen(url, profile) } ?: flowOf(null) }
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    /** How far [session] had been read before it is opened, when it has new messages since. */
    fun readUpTo(session: SessionSummary): Double? = seen.value?.readUpTo(session)

    private val waiting = attention.waiting
    private val running = attention.running
    private val requestsByChat = attention.requestsByChat

    fun setAttentionFilter(filter: AttentionFilter) {
        editedFilter = true
        _attentionFilter.value = filter
        saveListPrefs(saveFilter = true)
    }

    fun setSort(sort: ChatSort) {
        editedSort = true
        _state.update { it.copy(sort = sort) }
        saveListPrefs(saveSort = true)
    }

    fun setSource(source: String?) {
        editedSource = true
        val pickingCron = source == CRON_SOURCE
        if (pickingCron) editedHideScheduled = true
        _state.update {
            it.copy(source = source, hideScheduled = if (pickingCron) false else it.hideScheduled)
        }
        saveListPrefs(saveHideScheduled = pickingCron, saveSource = true)
    }

    fun setModel(model: String?) {
        editedModel = true
        _state.update { it.copy(model = model) }
        saveListPrefs(saveModel = true)
    }

    /** Leaves out the scheduled jobs' runs; a source filter on cron goes with it, so the list can't end up empty. */
    fun setHideScheduled(hide: Boolean) {
        editedHideScheduled = true
        var clearedSource = false
        _state.update {
            val clearSource = hide && it.source == CRON_SOURCE
            clearedSource = clearSource
            it.copy(hideScheduled = hide, source = if (clearSource) null else it.source)
        }
        if (clearedSource) editedSource = true
        saveListPrefs(saveHideScheduled = true, saveSource = clearedSource)
    }

    fun setPinsFirst(pins: Boolean) {
        editedPinsFirst = true
        _state.update { it.copy(pinsFirst = pins) }
        saveListPrefs(savePinsFirst = true)
    }

    /** Back to the gateway's own order and every chat, as a fresh list shows. */
    fun resetListFilters() {
        editedSort = true
        editedFilter = true
        editedHideScheduled = true
        editedPinsFirst = true
        editedSource = true
        editedModel = true
        _attentionFilter.value = AttentionFilter.All
        _state.update { it.copy(sort = ChatSort.Recent, source = null, model = null, hideScheduled = false, pinsFirst = true) }
        saveListPrefs(
            saveSort = true,
            saveFilter = true,
            saveHideScheduled = true,
            savePinsFirst = true,
            saveSource = true,
            saveModel = true,
        )
    }

    private val _user = MutableStateFlow<AuthUser?>(null)
    val user: StateFlow<AuthUser?> = _user.asStateFlow()

    private val _roster = MutableStateFlow<ProfileRoster?>(null)

    /** The gateway's profiles; null until loaded (or when the gateway doesn't list them). */
    val roster: StateFlow<ProfileRoster?> = _roster.asStateFlow()
    private var profilesJob: Job? = null
    private var profilesFor: GatewayUrl? = null

    private val _state = MutableStateFlow(SessionsUiState())
    val state: StateFlow<SessionsUiState> = _state.asStateFlow()

    private val _otherGateways = MutableStateFlow<List<GatewayChats>>(emptyList())

    /**
     * The chats of the other signed-in gateways, in their saved order. Each list is read again while the sidebar
     * is open (every [OTHERS_EVERY_MS]) and when the list is refreshed; no live socket is held for them.
     */
    val otherGateways: StateFlow<List<GatewayChats>> = _otherGateways.asStateFlow()
    private var othersLoop: Job? = null
    private var othersJob: Job? = null
    private val unreadChats = UnreadChats(api)
    internal fun checkedChats(rows: Flow<List<SessionSummary>>) = unreadChats.watch(rows, seen, bound, listReads)

    /** Whether the list is on screen ([setVisible]): the sidebar stays composed while closed. */
    private val visible = MutableStateFlow(false)

    /**
     * Each listed chat's status by id; chats with nothing to say are left out. Only listed chats get one:
     * the gateway's live list spans every profile. Worked out only while the list shows, so the gateway is
     * asked for live statuses only then; hidden, the last statuses stand.
     */
    val statuses: StateFlow<Map<String, RowStatus>> = visible.flatMapLatest { shown ->
        if (!shown) return@flatMapLatest emptyFlow()
        val chats = checkedChats(_state.map { it.sessions + it.searchResults.orEmpty() + it.projectSessions.orEmpty() })
        combine(chats, waiting, running) { checked, waiting, running ->
            checked.rows.mapNotNull { session ->
                RowStatus(waiting[session.id], session.id in checked.unread, running[session.id] == true)
                    .takeIf { it.needsAttention || it.running }?.let { session.id to it }
            }.toMap()
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_AFTER_MS), emptyMap())

    private val _binding = MutableStateFlow<ListBinding?>(null)

    /** The gateway and profile whose chats are listed ([bind]); null until bound. */
    val binding: StateFlow<ListBinding?> = _binding.asStateFlow()

    private val _listReads = MutableSharedFlow<ListRead>(extraBufferCapacity = 16)

    /** Each read of the list from the gateway, as it is asked for and once it has come back, and each time the link goes. */
    val listReads: SharedFlow<ListRead> = _listReads.asSharedFlow()

    /** The list is on screen (the sidebar open or docked), or no longer is. */
    fun setVisible(shown: Boolean) {
        visible.value = shown
        if (shown && _state.value.filter == SessionListFilter.Recent) loadProjects(force = projectsStale)
        if (shown) startOtherGateways() else stopOtherGateways()
    }

    /** Reads the other signed-in gateways' lists while the sidebar is open, and stops when it closes. */
    private fun startOtherGateways() {
        if (gateways == null || othersLoop?.isActive == true) return
        othersLoop = viewModelScope.launch {
            while (isActive && visible.value) {
                loadOtherGateways()
                delay(OTHERS_EVERY_MS)
            }
        }
    }

    private fun stopOtherGateways() {
        othersLoop?.cancel()
        othersLoop = null
        othersJob?.cancel()
        othersJob = null
    }

    /** Asks the other signed-in gateways for their lists again, e.g. on pull to refresh or after a gateway change. */
    fun refreshOtherGateways() {
        if (gateways == null || !visible.value) return
        if (othersJob?.isActive == true) return
        othersJob = viewModelScope.launch { loadOtherGateways() }
    }

    /**
     * Lists the chats of every signed-in gateway but the bound one, each with the profile picked on it. A gateway
     * that can't be read keeps its rows from before, or shows none (and the bound gateway's list beside it).
     */
    private suspend fun loadOtherGateways() {
        val repo = gateways ?: return
        val scope = bound.value ?: return
        val list = repo.all()
        // Another gateway or profile was bound while the saved ones were read: this one's for the old list.
        if (bound.value != scope) return
        val others = list.ordered.filter { it.gatewayUrl != scope.first && auth.hasStoredSession(it.gatewayUrl) }
        // Keeps the rows read before while they load again, with the profile each was read in.
        val known = _otherGateways.value.associateBy { it.gateway.url }
        val profileOf = others.associate { it.url to profileStore?.get(it.gatewayUrl) }
        if (bound.value != scope) return
        _otherGateways.value = others.map { gw ->
            known[gw.url]?.takeIf { it.profile == profileOf[gw.url] } ?: GatewayChats(gw, profileOf[gw.url])
        }
        if (others.isEmpty()) return
        val results = coroutineScope {
            others.map { gw ->
                val profile = profileOf[gw.url]
                async { gw to api.list(gw.gatewayUrl, filter = SessionListFilter.Recent, profile = profile) }
            }.awaitAll()
        }
        // A gateway, profile or sign-out since: what came back is of the old list.
        if (bound.value != scope) return
        _otherGateways.value = results.map { (gw, result) ->
            val profile = profileOf[gw.url]
            when (result) {
                is ApiResult.Success -> GatewayChats(gw, profile, result.value.sessions.filter { SessionListFilter.Recent.shows(it) }, loading = false)
                // A gateway that stopped answering keeps what it showed; a gateway not signed in by now is left out.
                else -> GatewayChats(gw, profile, known[gw.url]?.sessions.orEmpty(), loading = false)
            }
        }
    }

    val query = TextFieldState()

    private var gateway: SavedGateway? = null

    /** The profile whose sessions are listed; null is the gateway's launch profile. */
    private var profile: String? = null
    private var loadJob: Job? = null
    /** Active bulk mutations: suppresses mid-batch `sessions.changed` reloads so optimistic state isn't reverted. */
    private var bulkInFlight = 0
    private var deferredReload = false
    /** Session ids currently being mutated by an in-flight bulk call, preventing duplicate double-tap requests. */
    private val inFlightBulkIds = mutableSetOf<String>()
    /** Chats marked read or unread that the gateway hasn't answered for yet; another tap on one meanwhile does nothing. */
    private val markingRead = mutableSetOf<String>()
    /** Chats currently being moved to another project, preventing duplicate or racing move calls. */
    private val movingIds = mutableSetOf<String>()

    /** When the rows showing were saved on the device (epoch ms); null once the gateway's list replaced them. */
    private var savedShownAt: Long? = null

    /** Sessions with unsent text in their composer, marked "Draft" in the list. */
    val draftChats: StateFlow<Set<String>> = bound
        .flatMapLatest { scope -> scope?.let { (url, profile) -> drafts.chatsWithDrafts(url, profile) } ?: flowOf(emptySet()) }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptySet())

    init {
        observeServerChanges()
        observeSearch()
        markCaughtUpSeen()
        restoreListPrefs()
    }

    /** Per-field guards so an edit before async prefs restore never gets clobbered or wipes unrelated saved prefs. */
    private var editedSort = false
    private var editedFilter = false
    private var editedHideScheduled = false
    private var editedPinsFirst = false
    private var editedSource = false
    private var editedModel = false
    private var restoreGatewayJob: Job? = null

    private fun listScopeKey(url: GatewayUrl, profile: String?): String =
        url.value + (profile?.let { "#$it" } ?: "")

    /** Puts back the filters and order saved from the last launch, skipping any field already edited here. */
    private fun restoreListPrefs() {
        val store = listPrefs ?: return
        viewModelScope.launch {
            val saved = store.read()
            val savedSort = saved.sort?.let { name -> ChatSort.entries.find { it.name == name } } ?: ChatSort.Recent
            val savedFilter = saved.filter?.let { name -> AttentionFilter.entries.find { it.name == name } } ?: AttentionFilter.All
            val savedHideScheduled = saved.hideScheduled ?: false
            val savedPinsFirst = saved.pinsFirst ?: true
            _state.update { current ->
                val hideScheduled = if (editedHideScheduled || (editedSource && current.source == CRON_SOURCE)) {
                    current.hideScheduled
                } else {
                    savedHideScheduled
                }
                val source = if (hideScheduled && current.source == CRON_SOURCE) null else current.source
                current.copy(
                    sort = if (editedSort) current.sort else savedSort,
                    hideScheduled = hideScheduled,
                    source = source,
                    pinsFirst = if (editedPinsFirst) current.pinsFirst else savedPinsFirst,
                )
            }
            if (!editedFilter) _attentionFilter.value = savedFilter
        }
    }

    /** Puts back the source and model saved for [scope], unless edited here since it was bound. */
    private fun restoreGatewayFilter(scope: Pair<GatewayUrl, String?>) {
        val store = listPrefs ?: return
        editedSource = false
        editedModel = false
        restoreGatewayJob?.cancel()
        restoreGatewayJob = viewModelScope.launch {
            val saved = store.read().byGateway[listScopeKey(scope.first, scope.second)] ?: return@launch
            if (bound.value != scope) return@launch
            _state.update { current ->
                val nextSource = if (editedSource) current.source else saved.source?.takeUnless { current.hideScheduled && it == CRON_SOURCE }
                val nextModel = if (editedModel) current.model else saved.model
                current.copy(source = nextSource, model = nextModel)
            }
        }
    }

    /**
     * Saves only the fields modified by the caller, so an early edit before async restore finishes never overwrites
     * other saved preferences or another gateway/profile's source and model.
     */
    private fun saveListPrefs(
        saveSort: Boolean = false,
        saveFilter: Boolean = false,
        saveHideScheduled: Boolean = false,
        savePinsFirst: Boolean = false,
        saveSource: Boolean = false,
        saveModel: Boolean = false,
    ) {
        val store = listPrefs ?: return
        val state = _state.value
        val filter = _attentionFilter.value
        val scopeKey = bound.value?.let { (url, profile) -> listScopeKey(url, profile) }
        viewModelScope.launch {
            store.edit { saved ->
                val byGateway = if ((!saveSource && !saveModel) || scopeKey == null) {
                    saved.byGateway
                } else {
                    val existing = saved.byGateway[scopeKey] ?: ChatListGatewayFilter()
                    val updated = existing.copy(
                        source = if (saveSource) state.source else existing.source,
                        model = if (saveModel) state.model else existing.model,
                    )
                    saved.byGateway + (scopeKey to updated)
                }
                saved.copy(
                    sort = if (saveSort) state.sort.name else saved.sort,
                    filter = if (saveFilter) filter.name else saved.filter,
                    hideScheduled = if (saveHideScheduled) state.hideScheduled else saved.hideScheduled,
                    pinsFirst = if (savePinsFirst) state.pinsFirst else saved.pinsFirst,
                    byGateway = byGateway,
                )
            }
        }
    }

    /**
     * The open chat read to its end: what its row says it holds counts as seen, by the gateway's clock, so a reply
     * stamped on this phone or activity after its last message doesn't leave it marked new.
     */
    private fun markCaughtUpSeen() {
        viewModelScope.launch {
            val listed = _state.map { it.sessions + it.projectSessions.orEmpty() }.distinctUntilChanged()
            combine(bound, seenStore.caughtUp, listed) { scope, caught, rows ->
                val (url, profile) = scope ?: return@combine null
                if (caught == null || caught.gateway != url || caught.profile != profile) return@combine null
                rows.firstOrNull { it.id == caught.sessionId }?.let { Triple(url, profile, it) }
            }.distinctUntilChanged().collect { found ->
                val (url, profile, row) = found ?: return@collect
                seenStore.markSeen(url, row, profile)
            }
        }
    }

    /** Idempotent: binds to [gateway] and [profile] and loads the first page once. */
    fun bind(gateway: SavedGateway, profile: String? = null) {
        if (this.gateway == gateway && this.profile == profile) return
        val newGateway = this.gateway != gateway
        this.gateway = gateway
        this.profile = profile
        bound.value = gateway.gatewayUrl to profile
        threadsRepo.bind(gateway.gatewayUrl, profile)
        // The order and switches picked stay across a gateway or profile; the source and model filters were of the
        // old list and come back from the ones saved for this gateway.
        _state.value = SessionsUiState(
            sort = _state.value.sort,
            hideScheduled = _state.value.hideScheduled,
            pinsFirst = _state.value.pinsFirst,
        )
        savedShownAt = null
        if (newGateway) {
            // Another gateway's list was read beside the old one's; this one's reads its own next.
            _otherGateways.value = emptyList()
            refreshOtherGateways()
        }
        // The last list's projects mean nothing here; ask afresh.
        projectsJob?.cancel()
        projectSessionsJob?.cancel()
        projectsAskedAt = 0
        projectsAgain = false
        selectAfterLoad = null
        _binding.value = ListBinding(gateway, profile)
        load(refresh = false)
        if (newGateway) {
            _user.value = null
            _roster.value = null
            viewModelScope.launch {
                val user = (auth.me(gateway.gatewayUrl) as? ApiResult.Success)?.value ?: return@launch
                if (this@SessionsViewModel.gateway == gateway) _user.value = user
            }
            refreshProfiles()
        }
        restoreGatewayFilter(gateway.gatewayUrl to profile)
    }

    /** Refetches the profile list, e.g. when the account sheet opens (one may have been added on the host). */
    fun refreshProfiles() {
        val url = gateway?.gatewayUrl ?: return
        // One read at a time: the socket connecting while the first is out would only ask again.
        if (profilesJob?.isActive == true && profilesFor == url) return
        profilesFor = url
        profilesJob = viewModelScope.launch {
            val roster = (profiles.roster(url) as? ApiResult.Success)?.value ?: return@launch
            // Another gateway taken up meanwhile has its own profiles.
            if (gateway?.gatewayUrl == url) _roster.value = roster
        }
    }

    fun refresh() {
        refreshOtherGateways()
        load(refresh = true)
    }

    /** Background refetch without the spinner, e.g. when the list becomes visible again. */
    fun refreshQuietly() = reloadUnlessBulk()

    /**
     * A reload nobody asked for (a list event, a reconnect, the list showing again): held until a bulk action's
     * calls are all in, since the gateway's list read before then still has the rows that action took out.
     */
    private fun reloadUnlessBulk() {
        if (bulkInFlight > 0) deferredReload = true else load(refresh = false)
    }

    fun setFilter(filter: SessionListFilter) {
        if (filter == _state.value.filter) return
        // The picked project stays for the way back; the archive isn't split by project.
        savedShownAt = null
        _state.update {
            SessionsUiState(
                filter = filter,
                projects = it.projects,
                canMakeProjects = it.canMakeProjects,
                project = it.project,
                projectSessions = it.projectSessions,
                sort = it.sort,
                source = it.source,
                model = it.model,
                hideScheduled = it.hideScheduled,
                pinsFirst = it.pinsFirst,
            )
        }
        load(refresh = false)
    }

    /** Narrows the recent list to [project]'s chats, or shows every chat again with null. */
    fun selectProject(project: Project?) {
        if (project?.id == _state.value.project?.id) return
        _state.update { it.copy(project = project, projectSessions = null) }
        loadProjectSessions()
    }

    /**
     * Makes a project named [name] over [folder] and shows its chats; [onDone] runs once it's made, or with the
     * gateway's reason it wasn't (a folder another project has, say), so a form can stay open on the error.
     */
    fun createProject(name: String, folder: String?, onDone: (error: Said?) -> Unit) {
        val scope = bound.value
        viewModelScope.launch {
            var id: String? = null
            val error = projectCall { id = projectsApi.create(scope?.second, name, folder) }
            onDone(error)
            if (error == null && bound.value == scope) {
                // Saving a folder as a project gives it a new id, so the picked chip would drop without this.
                selectAfterLoad = id
                loadProjects(force = true)
            }
        }
    }

    /** Renames a project the user made; the chip shows the new name at once and goes back if the gateway says no. */
    fun renameProject(project: Project, name: String) {
        val scope = bound.value
        val label = name.trim()
        _state.update { it.withProjectLabel(project.id, label) }
        viewModelScope.launch {
            val error = projectCall { projectsApi.rename(scope?.second, project.id, name) }
            // Put the old name back here: the tree below isn't asked while the gateway is away.
            if (error != null) _state.update { it.withProjectLabel(project.id, project.label, unless = label).copy(message = error) }
            if (bound.value == scope) loadProjects(force = true)
        }
    }

    /**
     * Moves [session] to [project] (`session.mutate` `workspace` on a session authority, `session.workspace.move` on
     * legacy gateways): projects group chats by the folder they work in, so the gateway re-homes the chat to this
     * one's and it leaves the project it was in. A chat whose turn is running cannot move (its turn's folder was fixed
     * when it started), so it goes once it stops.
     */
    fun moveToProject(session: SessionSummary, project: Project) {
        val cwd = project.path ?: return
        val scope = bound.value
        if (!movingIds.add(session.id)) return
        viewModelScope.launch {
            try {
                val error = try {
                    projectsApi.moveSession(scope?.second, session.id, cwd)
                    null
                } catch (e: CancellationException) {
                    throw e
                } catch (e: RpcException) {
                    when {
                        e.reason == SESSION_BUSY -> said(Res.string.sessions_move_running)
                        e.reason != null && e.message == e.reason -> said(Res.string.sessions_move_failed)
                        else -> saidOr(e.message, said(Res.string.sessions_move_failed))
                    }
                } catch (e: Exception) {
                    saidOr(e.message, said(Res.string.sessions_move_failed))
                }
                if (bound.value != scope) return@launch
                if (error != null) {
                    _state.update { it.copy(message = error) }
                    return@launch
                }
                _state.update { state ->
                    state.copy(
                        searchResults = state.searchResults?.map { row ->
                            if (row.id == session.id) row.copy(cwd = cwd) else row
                        },
                    )
                }
                // No event says a chat changed projects: ask for the tree once, and reload the list quietly.
                load(refresh = false, forceProjects = true)
                if (_state.value.filter != SessionListFilter.Recent) loadProjects(force = true)
            } finally {
                movingIds -= session.id
            }
        }
    }

    /** Deletes a project the user made. Its chats stay; the list shows every chat again if it was narrowed to it. */
    fun deleteProject(project: Project) {
        val scope = bound.value
        viewModelScope.launch {
            val error = projectCall { projectsApi.delete(scope?.second, project.id) }
            if (error != null) {
                _state.update { it.copy(message = error) }
                return@launch
            }
            _state.update { state ->
                val wasOpen = state.project?.id == project.id
                state.copy(
                    projects = state.projects.filterNot { it.id == project.id },
                    project = state.project.takeUnless { wasOpen },
                    projectSessions = state.projectSessions.takeUnless { wasOpen },
                )
            }
            if (bound.value == scope) loadProjects(force = true)
        }
    }

    /** The folders in [dir] on the gateway's machine starting with [prefix], for picking a project's folder; throws when it can't ask. */
    suspend fun projectFolders(dir: String, prefix: String): FolderListing =
        projectsApi.folders(bound.value?.second, dir, prefix)

    /** Makes the folder [name] in [dir] on the gateway's machine; answers why not, or null once it's there. */
    suspend fun makeProjectFolder(dir: String, name: String): Said? {
        val url = bound.value?.first ?: return said(Res.string.sessions_not_connected)
        val api = files ?: return said(Res.string.sessions_cant_make_folders)
        return api.makeFolder(url, FolderPath.picked(FolderPath.child(dir, name))).errorMessage.verbatim()
    }

    /** [id]'s chip and the picked project renamed to [label]; with [unless], only while they still show that. */
    private fun SessionsUiState.withProjectLabel(id: String, label: String, unless: String? = null): SessionsUiState {
        fun Project.relabeled() = if (this.id == id && (unless == null || this.label == unless)) copy(label = label) else this
        return copy(projects = projects.map { it.relabeled() }, project = project?.relabeled())
    }

    /** Runs a project change; null when it went through, else what to tell the user. */
    private suspend fun projectCall(block: suspend () -> Unit): Said? = try {
        block()
        null
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        saidOr(e.message, said(Res.string.sessions_project_change_failed))
    }

    /** A project just made, to pick once the tree shows it. */
    private var selectAfterLoad: String? = null

    private var projectsJob: Job? = null
    private var projectSessionsJob: Job? = null

    /** When the projects were last asked for (epoch ms), to ask at most every [PROJECTS_EVERY_MS] on changes. */
    private var projectsAskedAt = 0L

    /** A change came in while the projects were being asked for; ask once more when that answer is in. */
    private var projectsAgain = false

    /** A change came in while the list was closed; ask at once when it opens, however recently the last ask was. */
    private var projectsStale = false

    /** The ask put off until [PROJECTS_EVERY_MS] since the last one is over. */
    private var projectsLater: Job? = null

    /**
     * The project list, again, since no event says a chat moved between projects. The gateway groups the
     * newest sessions each time, so this is asked only while the list shows, at most every
     * [PROJECTS_EVERY_MS] for a change, and at once on connect, on opening the list, or with [force].
     */
    private fun loadProjects(force: Boolean = false) {
        if (connection.state.value !is ConnectionState.Connected) return
        if (!force && !visible.value && _state.value.projects.isNotEmpty()) {
            projectsStale = true
            return
        }
        val now = getTimeMillis()
        val wait = projectsAskedAt + PROJECTS_EVERY_MS - now
        if (!force && wait > 0) {
            // Too soon to ask again, but the change still counts: ask once the wait is over.
            if (projectsLater?.isActive != true) projectsLater = viewModelScope.launch {
                delay(wait)
                if (visible.value) loadProjects(force = true) else projectsStale = true
            }
            return
        }
        projectsStale = false
        projectsLater?.cancel()
        if (projectsJob?.isActive == true) {
            projectsAgain = true
            return
        }
        val scope = bound.value
        projectsAskedAt = now
        projectsJob = viewModelScope.launch {
            val projects = try {
                projectsApi.projects(scope?.second)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // A failed read keeps what shows.
                null
            }
            if (projects != null && bound.value == scope) {
                // Only worth a filter when some chats are in a project, not all in Home.
                val shown = projects.takeIf { list -> list.any { !it.isNoProject } }.orEmpty()
                val made = selectAfterLoad
                _state.update { state ->
                    val picked = made?.let { id -> shown.firstOrNull { it.id == id } }
                        ?: state.project?.let { p -> shown.firstOrNull { it.id == p.id } }
                    state.copy(
                        projects = shown,
                        canMakeProjects = true,
                        project = picked,
                        projectSessions = state.projectSessions.takeIf { picked != null && picked.id == state.project?.id },
                    )
                }
                // An older answer may not have the new project yet; the next one will.
                if (made != null && _state.value.project?.id == made) selectAfterLoad = null
                loadProjectSessions()
            }
            if (projectsAgain) {
                projectsJob = null
                projectsAgain = false
                loadProjects(force = true)
            }
        }
    }

    private fun loadProjectSessions() {
        val project = _state.value.project ?: return
        val scope = bound.value
        // A newer ask replaces an older one, so a late answer can't bring back a row since archived.
        projectSessionsJob?.cancel()
        projectSessionsJob = viewModelScope.launch {
            val rows = try {
                projectsApi.sessions(scope?.second, project.id)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.update {
                    if (bound.value == scope && it.project?.id == project.id) {
                        it.copy(projectSessions = it.projectSessions ?: emptyList(), message = e.message.verbatim())
                    } else {
                        it
                    }
                }
                return@launch
            }
            _state.update { state ->
                if (bound.value != scope || state.project?.id != project.id) return@update state
                // The project's rows don't say which chats are pinned; the main list (pinned ones included) does.
                val pinned = state.sessions.filter { it.pinned }.mapTo(HashSet()) { it.id }
                state.copy(projectSessions = rows.map { if (it.id in pinned) it.copy(pinned = true) else it })
            }
        }
    }

    fun loadMore() {
        val current = _state.value
        val url = gateway?.gatewayUrl ?: return
        if (!current.canLoadMore || current.loadingMore || loadJob?.isActive == true) return
        _state.update { it.copy(loadingMore = true) }
        loadJob = viewModelScope.launch {
            val result = api.list(url, offset = current.nextOffset, filter = current.filter, profile = profile)
            _state.update { state ->
                when (result) {
                    is ApiResult.Success -> {
                        val known = state.sessions.mapTo(HashSet()) { it.id }
                        // Pins the gateway appends come back on every page.
                        val fresh = result.value.sessions.filter { it.id !in known && state.filter.shows(it) }
                        // From where the list stands now: a row archived or deleted meanwhile moved it.
                        val next = state.nextOffset + SessionsApi.PAGE_SIZE
                        state.copy(
                            sessions = state.sessions + fresh,
                            nextOffset = next,
                            loadingMore = false,
                            // A page with nothing new means the server's total counts rows the list never returns.
                            canLoadMore = fresh.isNotEmpty() && next < result.value.total,
                        )
                    }
                    else -> state.copy(loadingMore = false, message = result.errorMessage.verbatim(), sessionExpired = result.isExpired)
                }
            }
        }
    }

    fun retryConnection() = connection.retry()

    fun dismissMessage() = _state.update { it.copy(message = null) }

    /** Clears the expiry flag once a screen has acted on it; the view model outlives the screen, so
     *  leaving it set would bounce the next mount after a fresh sign-in. */
    fun consumeSessionExpired() = _state.update { it.copy(sessionExpired = false) }

    /** [onRenamed] runs once the gateway has taken the new title. */
    fun rename(session: SessionSummary, title: String, onRenamed: () -> Unit = {}) = mutate(
        apply = { list -> list.map { if (it.id == session.id) it.copy(title = title.ifBlank { null }) else it } },
        call = { url, profile -> api.rename(url, session.id, title.trim(), profile) },
        onSuccess = { onRenamed() },
    )

    fun togglePinned(session: SessionSummary) = mutate(
        apply = { list -> list.map { if (it.id == session.id) it.copy(pinned = !session.pinned) else it } },
        call = { url, profile -> api.setPinned(url, session.id, !session.pinned, profile) },
    )

    /**
     * Marks [session] unread, or read, here and on the gateway, which shares it with every client. The row shows it
     * at once and goes back if the gateway says no. A gateway too old to keep read state takes the call without
     * keeping it, so the mark here holds on its own until the chat is read.
     */
    fun setUnread(session: SessionSummary, unread: Boolean) {
        val scope = bound.value ?: return
        val (url, profile) = scope
        if (!markingRead.add(session.id)) return
        // The row as the gateway will have it, for a chat it already called unread (or read): a watermark of zero
        // is an explicit mark-unread.
        updateRow(session.id) {
            it.copy(unread = unread, lastReadAt = it.lastReadAt?.let { at -> if (unread) 0.0 else maxOf(at, it.activityAt ?: at) })
        }
        viewModelScope.launch {
            try {
                val before = seenStore.seen(url, profile).first()
                if (unread) seenStore.markUnread(url, session.id, session.lastReadAt, profile) else seenStore.markSeen(url, session, profile)
                val result = api.setUnread(url, session.id, unread, profile)
                if (result is ApiResult.Success) return@launch
                seenStore.restore(url, session.id, before, profile)
                // Another gateway or profile listed meanwhile has rows of its own, and nothing to say about this one.
                if (bound.value != scope) return@launch
                updateRow(session.id) { it.copy(unread = session.unread, lastReadAt = session.lastReadAt) }
                _state.update { it.copy(message = result.errorMessage.verbatim(), sessionExpired = result.isExpired) }
            } finally {
                markingRead -= session.id
            }
        }
    }

    /** Changes the row [id] wherever it shows: the list, the search results and the project's chats. */
    private fun updateRow(id: String, change: (SessionSummary) -> SessionSummary) = _state.update { state ->
        fun List<SessionSummary>.changed() = map { if (it.id == id) change(it) else it }
        state.copy(
            sessions = state.sessions.changed(),
            searchResults = state.searchResults?.changed(),
            projectSessions = state.projectSessions?.changed(),
        )
    }

    /**
     * Archiving moves the row to the other filter, so it leaves the current list either way. Once the
     * gateway agrees, [SessionsUiState.undo] offers to put it back.
     */
    fun toggleArchived(session: SessionSummary) {
        val before = _state.value
        val index = before.sessions.indexOfFirst { it.id == session.id }
        val searchIndex = before.searchResults?.indexOfFirst { it.id == session.id } ?: -1
        val projectIndex = before.projectSessions?.indexOfFirst { it.id == session.id } ?: -1
        // A chat in no list (opened from a notification, or from the archive and then this list) is only
        // a guess as to whether it's archived; undoing that guess could unarchive a chat the user archived.
        val undo = if (index < 0 && searchIndex < 0 && projectIndex < 0) null else ArchiveUndo(
            session = session,
            index = index,
            searchIndex = searchIndex,
            projectId = before.project?.id,
            projectIndex = projectIndex,
            gateway = gateway?.gatewayUrl,
            profile = profile,
            filter = before.filter,
            query = query.text.toString(),
            atMillis = clock.now().toEpochMilliseconds(),
        )
        mutate(
            apply = { list -> list.filterNot { it.id == session.id } },
            call = { url, profile -> api.setArchived(url, session.id, !session.archived, profile) },
            // Not when the list moved on (another profile, gateway or filter) while the gateway answered.
            onSuccess = { if (undo != null && isCurrent(undo)) offer(undo) },
        )
    }

    /**
     * Takes [undo] back: the row (or rows) return to where they were. [undo] is the offer the toast shows, which
     * it keeps while it fades out, after [dismissUndo] has already cleared it. Only the latest offer, and only
     * once: an offer that was replaced or already taken back does nothing.
     */
    fun undoArchive(undo: ArchiveUndo) {
        // By value: the toast's state keeps the old instance when an equal offer replaces it.
        if (undo != lastOffer) return
        lastOffer = null
        _state.update { it.copy(undo = null) }
        if (!isCurrent(undo)) return
        val url = gateway?.gatewayUrl ?: return
        val activeProfile = profile
        // A reload that started before the undo would bring back the list without the row.
        cancelLoadForBulk()
        val sameSearch = query.text.toString() == undo.query
        val sameProject = _state.value.project?.id == undo.projectId
        val rows = undo.rows
        val sortedMain = rows.filter { it.index >= 0 }.sortedBy { it.index }
        val sortedSearch = rows.filter { it.searchIndex >= 0 }.sortedBy { it.searchIndex }
        val sortedProject = rows.filter { it.projectIndex >= 0 }.sortedBy { it.projectIndex }
        _state.update { state ->
            state.withSessions(
                sortedMain.fold(state.sessions) { acc, r ->
                    if (acc.any { it.id == r.session.id }) acc else acc.withRowAt(r.session, r.index)
                },
            ).copy(
                searchResults = state.searchResults?.let { list ->
                    if (!sameSearch) list else sortedSearch.fold(list) { acc, r ->
                        if (acc.any { it.id == r.session.id }) acc else acc.withRowAt(r.session, r.searchIndex)
                    }
                },
                projectSessions = state.projectSessions?.let { list ->
                    if (!sameProject) list else sortedProject.fold(list) { acc, r ->
                        if (acc.any { it.id == r.session.id }) acc else acc.withRowAt(r.session, r.projectIndex)
                    }
                },
            )
        }
        val undoIds = rows.mapTo(LinkedHashSet()) { it.session.id }
        bulkInFlight++
        inFlightBulkIds += undoIds
        viewModelScope.launch {
            try {
                val failed = HashSet<String>()
                var lastError: String? = null
                var expired = false
                for (row in rows) {
                    val result = api.setArchived(url, row.session.id, row.session.archived, activeProfile)
                    if (result !is ApiResult.Success) {
                        failed += row.session.id
                        lastError = result.errorMessage
                        if (result.isExpired) expired = true
                    }
                }
                if (failed.isNotEmpty() && isCurrent(undo)) {
                    _state.update { state ->
                        state.withSessions(state.sessions.filterNot { it.id in failed }).copy(
                            searchResults = state.searchResults?.filterNot { it.id in failed },
                            projectSessions = state.projectSessions?.filterNot { it.id in failed },
                            message = lastError.verbatim(),
                            sessionExpired = expired,
                        )
                    }
                } else if (expired && gateway?.gatewayUrl == url) {
                    _state.update { it.copy(sessionExpired = true) }
                }
            } finally {
                finishBulk(undoIds)
            }
        }
    }

    /** Pins or unpins every chat in [targets] that isn't already in that state; rolls back any row that fails. */
    fun setPinnedMany(targets: List<SessionSummary>, pinned: Boolean) {
        val url = gateway?.gatewayUrl ?: return
        val activeProfile = profile
        val scope = bound.value
        val toChange = targets.distinctBy { it.id }.filter { it.pinned != pinned && it.id !in inFlightBulkIds }
        if (toChange.isEmpty()) return
        cancelLoadForBulk()
        val ids = toChange.mapTo(HashSet()) { it.id }
        _state.update { state ->
            fun List<SessionSummary>.patched() = map { if (it.id in ids) it.copy(pinned = pinned) else it }
            state.copy(
                sessions = state.sessions.patched(),
                searchResults = state.searchResults?.patched(),
                projectSessions = state.projectSessions?.patched(),
            )
        }
        bulkInFlight++
        inFlightBulkIds += ids
        viewModelScope.launch {
            try {
                val failed = HashSet<String>()
                var lastError: String? = null
                var expired = false
                for (session in toChange) {
                    val result = api.setPinned(url, session.id, pinned, activeProfile)
                    if (result !is ApiResult.Success) {
                        failed += session.id
                        lastError = result.errorMessage
                        if (result.isExpired) expired = true
                    }
                }
                if (failed.isNotEmpty() && bound.value == scope) {
                    _state.update { state ->
                        fun List<SessionSummary>.reverted() = map { if (it.id in failed) it.copy(pinned = !pinned) else it }
                        state.copy(
                            sessions = state.sessions.reverted(),
                            searchResults = state.searchResults?.reverted(),
                            projectSessions = state.projectSessions?.reverted(),
                            message = lastError.verbatim(),
                            sessionExpired = expired,
                        )
                    }
                } else if (expired && gateway?.gatewayUrl == url) {
                    _state.update { it.copy(sessionExpired = true) }
                }
            } finally {
                finishBulk(ids)
            }
        }
    }

    /**
     * Archives or unarchives every chat in [targets]; rows leave the current list at once, failed ones return to
     * their slots, and Undo puts every succeeded row back in one tap.
     */
    fun setArchivedMany(targets: List<SessionSummary>, archived: Boolean) {
        val url = gateway?.gatewayUrl ?: return
        val activeProfile = profile
        val scope = bound.value
        val toChange = targets.distinctBy { it.id }.filter { it.archived != archived && it.id !in inFlightBulkIds }
        if (toChange.isEmpty()) return
        cancelLoadForBulk()
        val before = _state.value
        val captured = toChange.map { s ->
            ArchivedRow(
                session = s,
                index = before.sessions.indexOfFirst { it.id == s.id },
                searchIndex = before.searchResults?.indexOfFirst { it.id == s.id } ?: -1,
                projectIndex = before.projectSessions?.indexOfFirst { it.id == s.id } ?: -1,
            )
        }
        val ids = toChange.mapTo(HashSet()) { it.id }
        val savedQuery = query.text.toString()
        _state.update { state ->
            state.withSessions(state.sessions.filterNot { it.id in ids }).copy(
                searchResults = state.searchResults?.filterNot { it.id in ids },
                projectSessions = state.projectSessions?.filterNot { it.id in ids },
            )
        }
        bulkInFlight++
        inFlightBulkIds += ids
        viewModelScope.launch {
            try {
                val succeeded = mutableListOf<ArchivedRow>()
                val failed = mutableListOf<ArchivedRow>()
                var lastError: String? = null
                var expired = false
                for (row in captured) {
                    val result = api.setArchived(url, row.session.id, archived, activeProfile)
                    if (result is ApiResult.Success) {
                        succeeded += row
                    } else {
                        failed += row
                        lastError = result.errorMessage
                        if (result.isExpired) expired = true
                    }
                }
                if (bound.value != scope) {
                    if (expired && gateway?.gatewayUrl == url) _state.update { it.copy(sessionExpired = true) }
                    return@launch
                }
                val sameFilter = _state.value.filter == before.filter
                if (failed.isNotEmpty() && sameFilter) {
                    val restoreMain = failed.filter { it.index >= 0 }.sortedBy { it.index }
                    val restoreSearch = failed.filter { it.searchIndex >= 0 }.sortedBy { it.searchIndex }
                    val restoreProject = failed.filter { it.projectIndex >= 0 }.sortedBy { it.projectIndex }
                    val sameSearch = query.text.toString() == savedQuery
                    val sameProject = _state.value.project?.id == before.project?.id
                    _state.update { state ->
                        state.withSessions(
                            restoreMain.fold(state.sessions) { acc, r ->
                                if (acc.any { it.id == r.session.id }) acc else acc.withRowAt(r.session, r.index)
                            },
                        ).copy(
                            searchResults = state.searchResults?.let { list ->
                                if (!sameSearch) list else restoreSearch.fold(list) { acc, r ->
                                    if (acc.any { it.id == r.session.id }) acc else acc.withRowAt(r.session, r.searchIndex)
                                }
                            },
                            projectSessions = state.projectSessions?.let { list ->
                                if (!sameProject) list else restoreProject.fold(list) { acc, r ->
                                    if (acc.any { it.id == r.session.id }) acc else acc.withRowAt(r.session, r.projectIndex)
                                }
                            },
                            message = lastError.verbatim(),
                            sessionExpired = expired,
                        )
                    }
                } else if (expired) {
                    _state.update { it.copy(sessionExpired = true) }
                }
                val listed = succeeded.filter { it.index >= 0 || it.searchIndex >= 0 || it.projectIndex >= 0 }
                if (listed.isNotEmpty() && sameFilter) {
                    val first = listed.first()
                    val undo = ArchiveUndo(
                        session = first.session,
                        index = first.index,
                        searchIndex = first.searchIndex,
                        projectId = before.project?.id,
                        projectIndex = first.projectIndex,
                        gateway = url,
                        profile = activeProfile,
                        filter = before.filter,
                        query = savedQuery,
                        atMillis = clock.now().toEpochMilliseconds(),
                        rows = listed,
                    )
                    if (isCurrent(undo)) offer(undo)
                }
            } finally {
                finishBulk(ids)
            }
        }
    }

    /** Deletes every chat in [targets]; failed ones return to their slots and show why. */
    fun deleteMany(targets: List<SessionSummary>) {
        val url = gateway?.gatewayUrl ?: return
        val activeProfile = profile
        val scope = bound.value
        val toDelete = targets.distinctBy { it.id }.filter { it.id !in inFlightBulkIds }
        if (toDelete.isEmpty()) return
        cancelLoadForBulk()
        val before = _state.value
        val captured = toDelete.map { s ->
            ArchivedRow(
                session = s,
                index = before.sessions.indexOfFirst { it.id == s.id },
                searchIndex = before.searchResults?.indexOfFirst { it.id == s.id } ?: -1,
                projectIndex = before.projectSessions?.indexOfFirst { it.id == s.id } ?: -1,
            )
        }
        val ids = toDelete.mapTo(HashSet()) { it.id }
        val savedQuery = query.text.toString()
        _state.update { state ->
            state.withSessions(state.sessions.filterNot { it.id in ids }).copy(
                searchResults = state.searchResults?.filterNot { it.id in ids },
                projectSessions = state.projectSessions?.filterNot { it.id in ids },
            )
        }
        bulkInFlight++
        inFlightBulkIds += ids
        viewModelScope.launch {
            try {
                val failed = mutableListOf<ArchivedRow>()
                var lastError: String? = null
                var expired = false
                for (row in captured) {
                    val result = api.delete(url, row.session.id, activeProfile)
                    if (result is ApiResult.Success) {
                        lastChats.forget(url, row.session.id, activeProfile)
                        cache?.forgetChat(url, activeProfile, row.session.id)
                    } else {
                        failed += row
                        lastError = result.errorMessage
                        if (result.isExpired) expired = true
                    }
                }
                if (failed.isNotEmpty() && bound.value == scope && _state.value.filter == before.filter) {
                    val restoreMain = failed.filter { it.index >= 0 }.sortedBy { it.index }
                    val restoreSearch = failed.filter { it.searchIndex >= 0 }.sortedBy { it.searchIndex }
                    val restoreProject = failed.filter { it.projectIndex >= 0 }.sortedBy { it.projectIndex }
                    val sameSearch = query.text.toString() == savedQuery
                    val sameProject = _state.value.project?.id == before.project?.id
                    _state.update { state ->
                        state.withSessions(
                            restoreMain.fold(state.sessions) { acc, r ->
                                if (acc.any { it.id == r.session.id }) acc else acc.withRowAt(r.session, r.index)
                            },
                        ).copy(
                            searchResults = state.searchResults?.let { list ->
                                if (!sameSearch) list else restoreSearch.fold(list) { acc, r ->
                                    if (acc.any { it.id == r.session.id }) acc else acc.withRowAt(r.session, r.searchIndex)
                                }
                            },
                            projectSessions = state.projectSessions?.let { list ->
                                if (!sameProject) list else restoreProject.fold(list) { acc, r ->
                                    if (acc.any { it.id == r.session.id }) acc else acc.withRowAt(r.session, r.projectIndex)
                                }
                            },
                            message = lastError.verbatim(),
                            sessionExpired = expired,
                        )
                    }
                } else if (expired && gateway?.gatewayUrl == url) {
                    _state.update { it.copy(sessionExpired = true) }
                }
            } finally {
                finishBulk(ids)
            }
        }
    }

    /**
     * Cancels an in-flight list load so stale pre-mutation rows cannot overwrite an optimistic bulk edit,
     * clears any active loading/refreshing spinners immediately, and schedules one fresh reload after the batch.
     */
    private fun cancelLoadForBulk() {
        val wasLoading = loadJob?.isActive == true
        loadJob?.cancel()
        if (wasLoading) {
            deferredReload = true
            _state.update { it.copy(loading = false, refreshing = false, loadingMore = false) }
        }
    }

    private fun finishBulk(ids: Set<String>) {
        inFlightBulkIds -= ids
        bulkInFlight = (bulkInFlight - 1).coerceAtLeast(0)
        if (bulkInFlight == 0 && deferredReload) {
            deferredReload = false
            load(refresh = false)
        }
    }

    private fun isCurrent(undo: ArchiveUndo): Boolean =
        undo.gateway == gateway?.gatewayUrl && undo.profile == profile && undo.filter == _state.value.filter

    /** The last offer of Undo, until it's taken back or replaced; [dismissUndo] leaves it for a toast fading out. */
    private var lastOffer: ArchiveUndo? = null

    private fun offer(undo: ArchiveUndo) {
        lastOffer = undo
        _state.update { it.copy(undo = undo) }
    }

    fun dismissUndo() = _state.update { it.copy(undo = null) }

    private fun List<SessionSummary>.withRowAt(row: SessionSummary, index: Int): List<SessionSummary> =
        if (index < 0) this else toMutableList().apply { add(index.coerceAtMost(size), row) }

    fun delete(session: SessionSummary) = mutate(
        apply = { list -> list.filterNot { it.id == session.id } },
        call = { url, profile ->
            api.delete(url, session.id, profile).also {
                if (it is ApiResult.Success) {
                    lastChats.forget(url, session.id, profile)
                    cache?.forgetChat(url, profile, session.id)
                }
            }
        },
    )

    /** Pins or unpins another gateway's chat, on that gateway and in the list. */
    fun togglePinned(gateway: SavedGateway, session: SessionSummary) = changeOtherChat(
        gateway, session.id, { profile -> api.setPinned(gateway.gatewayUrl, session.id, !session.pinned, profile) },
    ) { it.copy(pinned = !session.pinned) }

    /** Marks another gateway's chat unread, or read, there and on that gateway. */
    fun setUnread(gateway: SavedGateway, session: SessionSummary, unread: Boolean) = changeOtherChat(
        gateway, session.id, { profile -> api.setUnread(gateway.gatewayUrl, session.id, unread, profile) },
    ) { it.copy(unread = unread) }

    /** Renames another gateway's chat on its gateway and in the list. */
    fun rename(gateway: SavedGateway, session: SessionSummary, title: String) = changeOtherChat(
        gateway, session.id, { profile -> api.rename(gateway.gatewayUrl, session.id, title.trim(), profile) },
    ) { it.copy(title = title.ifBlank { null }) }

    /** Archives another gateway's chat: it leaves that gateway's recent list, which is the list shown of it. */
    fun toggleArchived(gateway: SavedGateway, session: SessionSummary) = changeOtherChat(
        gateway, session.id, { profile -> api.setArchived(gateway.gatewayUrl, session.id, !session.archived, profile) },
    ) { null }

    /** Deletes another gateway's chat on its gateway and from the list. */
    fun delete(gateway: SavedGateway, session: SessionSummary) = changeOtherChat(
        gateway, session.id, { profile -> api.delete(gateway.gatewayUrl, session.id, profile) },
    ) { null }

    /**
     * Asks [gateway] to make a change to its chat [sessionId], read in its list with the list's profile. The row
     * shows the change once the gateway agrees, or leaves the list when [change] drops it; a refusal says why.
     */
    private fun changeOtherChat(
        gateway: SavedGateway,
        sessionId: String,
        call: suspend (profile: String?) -> ApiResult<Unit>,
        change: (SessionSummary) -> SessionSummary?,
    ) {
        val list = _otherGateways.value.firstOrNull { it.gateway.url == gateway.url } ?: return
        if (list.sessions.none { it.id == sessionId }) return
        viewModelScope.launch {
            when (val result = call(list.profile)) {
                is ApiResult.Success -> _otherGateways.value = _otherGateways.value.map { read ->
                    if (read.gateway.url != gateway.url) read else read.copy(
                        sessions = read.sessions.mapNotNull { s -> if (s.id == sessionId) change(s) else s },
                    )
                }
                else -> _state.update { it.copy(message = result.errorMessage.verbatim(), sessionExpired = result.isExpired) }
            }
        }
    }

    /** Makes [session] a thread at the end of the Threads section; its chat is pinned so the gateway keeps it. */
    fun makeThread(session: SessionSummary) = threadAction(Res.string.sessions_thread_make_failed) {
        threadsRepo.makeThread(session)
        _state.update { state ->
            fun List<SessionSummary>.pinnedRow() = map { if (it.id == session.id) it.copy(pinned = true) else it }
            state.copy(sessions = state.sessions.pinnedRow(), projectSessions = state.projectSessions?.pinnedRow())
        }
    }

    /** Takes [thread] out of the Threads section; its chat stays, as a pinned chat. */
    fun removeThread(thread: ChatThread) = threadAction(Res.string.sessions_thread_remove_failed) {
        threadsRepo.change { it.withoutThread(thread.id) }
    }

    /** Names [thread] [name]; its chat is retitled to match. */
    fun renameThread(thread: ChatThread, name: String) = threadAction(Res.string.sessions_thread_rename_failed) {
        threadsRepo.rename(thread, name.trim())
        load(refresh = false)
    }

    /** Moves [thread] one place up or down, past [neighbour]: the thread next to it in the section as shown. */
    fun moveThread(thread: ChatThread, neighbour: ChatThread) = threadAction(Res.string.sessions_thread_move_failed) {
        threadsRepo.change { it.movedPast(thread.id, neighbour.id) }
    }

    /** Saves the threads in the order of [ids], as a drag left them. */
    fun reorderThreads(ids: List<String>) = threadAction(Res.string.sessions_thread_order_failed) {
        threadsRepo.change { it.ordered(ids) }
    }

    /**
     * Starts [thread] fresh: its chat is filed away in the archive under the thread's name and the time, and a new
     * one takes its place, which [onOpened] opens.
     */
    fun startFresh(thread: ChatThread, onOpened: (FreshChat) -> Unit) = threadAction(Res.string.sessions_thread_fresh_failed) {
        val fresh = threadsRepo.startFresh(thread)
        onOpened(fresh)
        load(refresh = false)
    }

    /** Runs a thread change; a failure is said in the list's message, [fallback] when it has no words of its own. */
    private fun threadAction(fallback: StringResource, block: suspend () -> Unit) {
        viewModelScope.launch {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.update { it.copy(message = saidOr(e.message, said(fallback))) }
            }
        }
    }

    private fun SessionsUiState.withSessions(rows: List<SessionSummary>): SessionsUiState {
        val was = sessions.mapTo(HashSet()) { row -> row.id }
        val now = rows.mapTo(HashSet()) { row -> row.id }
        // A row of the gateway's pages leaving (or coming back) moves the rows after it by one there too.
        val moved = rows.count { row -> row.id !in was && filter.pages(row) } -
            sessions.count { row -> row.id !in now && filter.pages(row) }
        return copy(sessions = rows, nextOffset = (nextOffset + moved).coerceAtLeast(0))
    }

    /** Optimistic row update: apply locally (list, search results, project), call the server, roll back on failure. */
    private fun mutate(
        apply: (List<SessionSummary>) -> List<SessionSummary>,
        call: suspend (GatewayUrl, String?) -> ApiResult<Unit>,
        applySearch: (List<SessionSummary>) -> List<SessionSummary> = apply,
        applyProject: (List<SessionSummary>) -> List<SessionSummary> = apply,
        onSuccess: () -> Unit = {},
    ) {
        val scope = bound.value ?: return
        val (url, profile) = scope
        val before = _state.value
        _state.update {
            it.withSessions(apply(it.sessions)).copy(
                searchResults = it.searchResults?.let(applySearch),
                projectSessions = it.projectSessions?.let(applyProject),
            )
        }
        viewModelScope.launch {
            val result = call(url, profile)
            if (bound.value != scope) return@launch
            if (result is ApiResult.Success) {
                onSuccess()
            } else {
                _state.update {
                    val sameFilter = it.filter == before.filter
                    it.copy(
                        sessions = if (sameFilter) before.sessions else it.sessions,
                        nextOffset = if (sameFilter) before.nextOffset else it.nextOffset,
                        searchResults = if (sameFilter && it.searchedFor == before.searchedFor) before.searchResults else it.searchResults,
                        projectSessions = before.projectSessions.takeIf { _ -> it.project?.id == before.project?.id } ?: it.projectSessions,
                        message = result.errorMessage.verbatim(),
                        sessionExpired = result.isExpired,
                    )
                }
            }
        }
    }

    private fun load(refresh: Boolean, forceProjects: Boolean = refresh) {
        val url = gateway?.gatewayUrl ?: return
        val profile = profile
        val filter = _state.value.filter
        // This may cancel a page fetch mid-flight, which would otherwise leave its spinner up for good.
        loadJob?.cancel()
        _state.update { (if (refresh) it.copy(refreshing = true) else it.copy(loading = it.sessions.isEmpty())).copy(loadingMore = false) }
        // Pull to refresh asks at once; a change from the gateway waits its turn.
        if (filter == SessionListFilter.Recent) loadProjects(force = forceProjects)
        loadJob = viewModelScope.launch {
            // Nothing showing yet: the list as last read, while the gateway is asked.
            val saved = if (_state.value.sessions.isEmpty()) cache?.savedList(url, profile, filter) else null
            if (saved != null) {
                // A list saved before pins or empty untitled rows were left out may still hold them.
                val rows = saved.sessions.filter(filter::shows)
                if (rows.isNotEmpty()) {
                    _state.update { state ->
                        if (state.filter != filter || state.sessions.isNotEmpty() || bound.value != url to profile) {
                            state
                        } else {
                            savedShownAt = saved.savedAt
                            state.copy(sessions = rows, nextOffset = rows.count(filter::pages), loading = false, canLoadMore = false)
                        }
                    }
                }
            }
            // Ask for as many rows as have been paged through, so a background refetch doesn't truncate the list.
            val limit = _state.value.nextOffset.coerceIn(SessionsApi.PAGE_SIZE, 100)
            val result = api.list(url, limit = limit, filter = filter, profile = profile)
            val rows = (result as? ApiResult.Success)?.value?.sessions?.filter(filter::shows)
            if (rows != null) cache?.saveList(url, profile, filter, rows)
            if (result is ApiResult.Success && filter == SessionListFilter.Recent) {
                threadsRepo.noteRows(url, profile, result.value.sessions)
                // Threads come over the socket; another device may have changed them.
                if (connection.state.value is ConnectionState.Connected) viewModelScope.launch { threadsRepo.refresh(force = refresh) }
            }
            _state.update { state ->
                if (state.filter != filter) return@update state
                if (result is ApiResult.Success) savedShownAt = null
                when (result) {
                    is ApiResult.Success -> state.copy(
                        sessions = rows.orEmpty(),
                        nextOffset = limit,
                        loading = false,
                        refreshing = false,
                        error = null,
                        canLoadMore = limit < result.value.total,
                        savedCopyAt = null,
                    )
                    else -> state.copy(
                        loading = false,
                        refreshing = false,
                        // A failed background refresh keeps the rows; only an empty list shows the error.
                        error = result.errorMessage.takeIf { state.sessions.isEmpty() },
                        message = result.errorMessage.takeIf { state.sessions.isNotEmpty() && refresh }.verbatim(),
                        sessionExpired = result.isExpired,
                        savedCopyAt = savedShownAt,
                    )
                }
            }
            if (result is ApiResult.Success) _listReads.tryEmit(ListRead.Done(filter))
        }
        _listReads.tryEmit(ListRead.Asked(url, profile, filter))
    }

    @OptIn(FlowPreview::class)
    private fun observeServerChanges() {
        viewModelScope.launch {
            connection.events
                .filter { it.type in REFRESH_EVENTS }
                .debounce(400)
                .collect {
                    reloadUnlessBulk()
                }
        }
        // Projects come over the socket, which may connect after the list (REST) has loaded.
        viewModelScope.launch {
            connection.state.map { it is ConnectionState.Connected }.distinctUntilChanged().filter { it }.collect {
                if (gateway != null && _state.value.filter == SessionListFilter.Recent) loadProjects(force = true)
                if (gateway != null) launch { threadsRepo.refresh(force = true) }
                // Profiles asked for while the gateway was out of reach never came: the chat's bot is named from them.
                if (gateway != null && _roster.value == null) refreshProfiles()
            }
        }
        viewModelScope.launch {
            var wasConnected = true
            connection.state.collect { state ->
                val connected = state is ConnectionState.Connected
                if (!connected) _listReads.tryEmit(ListRead.Stale)
                if (connected && !wasConnected) reloadUnlessBulk()
                wasConnected = connected
            }
        }
    }

    @OptIn(FlowPreview::class)
    private fun observeSearch() {
        viewModelScope.launch {
            snapshotFlow { query.text.toString().trim() }
                .distinctUntilChanged()
                .map { it.takeIf { q -> q.length >= MIN_QUERY } }
                .debounce { if (it == null) 0 else 300 }
                .collectLatest { q ->
                    val url = gateway?.gatewayUrl
                    if (q == null || url == null) {
                        _state.update { it.copy(searchResults = null, searchedFor = null, searching = false) }
                        return@collectLatest
                    }
                    _state.update { it.copy(searching = true) }
                    val result = api.search(url, q, profile = profile)
                    _state.update {
                        when (result) {
                            // The gateway looks through ids and message text; a chat's title is matched here too, among
                            // the chats already listed (its own and the other signed-in gateways').
                            is ApiResult.Success -> it.copy(
                                searchResults = (result.value + titleMatches(q, result.value)).distinctBy { row -> row.id },
                                searchedFor = q,
                                searching = false,
                            )
                            else -> it.copy(
                                searchResults = emptyList(),
                                searchedFor = q,
                                searching = false,
                                message = result.errorMessage.verbatim(),
                                sessionExpired = result.isExpired,
                            )
                        }
                    }
                }
        }
    }

    /**
     * The listed chats whose title has [query] in it, after [found] (the gateway's own hits), which they aren't
     * repeated from. Another gateway's chat is listed under its own key, as the sidebar lists it.
     */
    private fun titleMatches(query: String, found: List<SessionSummary>): List<SessionSummary> {
        val seen = found.mapTo(HashSet()) { it.id }
        val state = _state.value
        // The list showing (recent, archived or a project's), so a search doesn't show a chat the list would leave out.
        val own = (state.sessions + state.projectSessions.orEmpty())
            .filter { it.id !in seen && it.title?.contains(query, ignoreCase = true) == true }
        val ownSeen = seen + own.map { it.id }
        val other = _otherGateways.value.flatMap { list ->
            list.sessions
                .filter { it.title?.contains(query, ignoreCase = true) == true }
                .map { s -> s.copy(id = foreignKey(list.gateway.url, s.id)) }
                .filter { it.id !in ownSeen }
        }
        return own + other
    }

    private companion object {
        val REFRESH_EVENTS = setOf("sessions.changed", "session.title")
        const val MIN_QUERY = 2

        /** The gateway's reason (`data.reason`) for refusing a workspace move whose chat has a turn running. */
        const val SESSION_BUSY = "session_busy"

        /** Brief gaps (a screen rotating) keep the statuses collected. */
        const val STOP_AFTER_MS = 5_000L

        /** How often a change on the gateway may ask for the projects again; a turn changes sessions every 2 s. */
        const val PROJECTS_EVERY_MS = 30_000L

        /** How often the other signed-in gateways' lists are read again while the sidebar is open. */
        const val OTHERS_EVERY_MS = 30_000L
    }

    private fun getTimeMillis(): Long = Clock.System.now().toEpochMilliseconds()
}

private val ApiResult<*>.isExpired: Boolean get() = this == ApiResult.SessionExpired

/**
 * Whether [row] belongs in this list. The gateway appends every pinned chat a page missed to each page, archived or
 * not, so that a pin stays in reach from Recent; on Archived, the ones that aren't archived don't belong. On Recent,
 * empty untitled placeholders (such as rows from an offline cache saved before `min_messages=1` was sent) are left
 * out too.
 */
private fun SessionListFilter.shows(row: SessionSummary): Boolean = when (this) {
    SessionListFilter.Recent -> !row.isEmptyUntitled
    SessionListFilter.Archived -> row.archived
    SessionListFilter.BotSessions -> true
}

/** Whether [row] is one the gateway pages through for this list, and not only one of the pins it appends. */
private fun SessionListFilter.pages(row: SessionSummary): Boolean = row.archived == (this == SessionListFilter.Archived)
