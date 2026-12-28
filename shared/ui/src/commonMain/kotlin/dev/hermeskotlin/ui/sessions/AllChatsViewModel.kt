package dev.hermeskotlin.ui.sessions

import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import dev.hermeskotlin.core.connection.ConnectionState
import dev.hermeskotlin.core.connection.GatewayConnection
import dev.hermeskotlin.core.gateway.GatewayUrl
import dev.hermeskotlin.core.gateway.SavedGateway
import dev.hermeskotlin.core.profiles.ProfilesApi
import dev.hermeskotlin.core.projects.Project
import dev.hermeskotlin.core.projects.projectOf
import dev.hermeskotlin.core.sessions.ActiveSessions
import dev.hermeskotlin.core.sessions.AllProfilesGateway
import dev.hermeskotlin.core.sessions.ChatListPrefsStore
import dev.hermeskotlin.core.sessions.KnownProfile
import dev.hermeskotlin.core.sessions.SessionListFilter
import dev.hermeskotlin.core.sessions.SessionSummary
import dev.hermeskotlin.core.sessions.changedProfiles
import dev.hermeskotlin.ui.bots.BotsUiState
import dev.hermeskotlin.ui.chat.ChatTarget
import kotlin.time.Clock
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore

/** The runs the list of all profiles can show besides the chats, in the order the sheet offers them. */
internal val RUN_FILTERS = listOf(
    SessionListFilter.ScheduledRuns, SessionListFilter.WebhookRuns, SessionListFilter.KanbanRuns, SessionListFilter.AgentRuns,
)

/** Every list the list of all profiles can be made of, and saves for each of them. */
internal val PART_FILTERS = listOf(SessionListFilter.Chats) + RUN_FILTERS

data class AllChatsUiState(
    /** The gateway the list is of; null until bound. */
    val gateway: GatewayUrl? = null,
    /** The sidebar was left on all profiles, rather than on the one in use. */
    val chosen: Boolean = false,
    /** It lists the chats of all profiles: that was [chosen], and there is more than one. */
    val on: Boolean = false,
    /** The gateway's profiles, the hidden ones too. */
    val profiles: List<KnownProfile> = emptyList(),
    /** The gateway's launch profile by name, once known: elsewhere in the app a chat of it is one of no profile. */
    val launch: String? = null,
    /** The profiles the list is narrowed to, by name; empty for all of them. */
    val picked: Set<String> = emptySet(),
    val groupBy: ChatGrouping = ChatGrouping.Status,
    val sort: ChatSort = ChatSort.Recent,
    /** The runs shown besides the chats. */
    val runs: Set<SessionListFilter> = emptySet(),
    /** The chats to show, in order: of every profile that isn't hidden, before [picked] narrows them. */
    val chats: List<OwnedChat> = emptyList(),
    /** There are older chats than [chats], which only the grouping by date goes back to. */
    val olderByDate: Boolean = false,
    /** The search's results; null while nothing is searched for. */
    val results: List<OwnedChat>? = null,
    val searching: Boolean = false,
    /** The words every profile has answered for. */
    val searchedFor: String? = null,
    /** Nothing to show yet, and an answer still to come. */
    val loading: Boolean = true,
    val refreshing: Boolean = false,
    /** The profiles whose chats couldn't be read, when others' could: they show as last read, or not at all. */
    val unreadable: List<KnownProfile> = emptyList(),
    /** No profile could be read, and the chats are those saved on this device at this time (epoch ms). */
    val savedCopyAt: Long? = null,
    /** No profile could be read, and none has saved chats: what went wrong. */
    val error: String? = null,
    val canLoadMore: Boolean = false,
    /** The profiles, by name, with more chats than were read so far, of those the grouping goes back to. */
    val partlyRead: Set<String> = emptySet(),
    val loadingMore: Boolean = false,
    /** How many rows were read so far: it changes with every older page. */
    val rowsRead: Int = 0,
    val message: Said? = null,
    val sessionExpired: Boolean = false,
) {
    /** The profiles in the list. */
    val shown: List<KnownProfile> get() = profiles.filterNot { it.hidden }

    /** [chats] of the picked profiles. */
    val narrowed: List<OwnedChat> get() = if (picked.isEmpty()) chats else chats.filter { it.owner.profile.name in picked }
}

/**
 * The chats of all of a gateway's profiles in one list. Each profile's chats, and each kind of run that is switched on,
 * are a [SessionsViewModel] of their own ([ListPart]), so reading, paging, searching and changing a row go to the
 * profile it is of, as they do in the list of one profile. This puts their rows together.
 *
 * One call for every profile's chats would be fewer (`GET /api/profiles/sessions`), but a sign-in can be good for one
 * profile per call, and one slow profile would hold up the rest. Hermes Desktop asks per profile too.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AllChatsViewModel(
    private val connection: GatewayConnection,
    private val prefs: ChatListPrefsStore,
    private val profiles: ProfilesApi,
    private val active: ActiveSessions,
    private val newList: (ListPart) -> SessionsViewModel,
) : ViewModel() {

    internal var clock: Clock = Clock.System

    private data class Choices(
        /** How often everything was forgotten: what comes after is never taken for what was before, equal as it may look. */
        val beginning: Int = 0,
        val gateway: SavedGateway? = null,
        val on: Boolean = false,
        val profiles: List<KnownProfile> = emptyList(),
        /** See [AllProfilesGateway.launch]; null until the gateway said it. */
        val launch: String? = null,
        val picked: Set<String> = emptySet(),
        val groupBy: ChatGrouping = ChatGrouping.Status,
        val sort: ChatSort = ChatSort.Recent,
        val runs: Set<SessionListFilter> = emptySet(),
        /** The profile of the open chat, when it needs its own list ([setOpen]). */
        val open: String? = null,
        /** What was saved of these has been read. */
        val restored: Boolean = false,
    ) {
        /** With one profile there is nothing to put together, nor a menu to switch it off in. */
        val showing: Boolean get() = on && profiles.size > 1
    }

    private data class PartKey(val gateway: SavedGateway, val profile: KnownProfile, val filter: SessionListFilter)

    private class Part(val key: PartKey, val list: SessionsViewModel, private val changes: MutableSharedFlow<Unit>) {
        val owner = ChatOwner(key.gateway.gatewayUrl, key.profile)
        private val holder = ViewModelStore().apply { put("list", list) }

        /** Its rows may have changed on the gateway. */
        fun changed() {
            changes.tryEmit(Unit)
        }

        fun close() = holder.clear()
    }

    /** [part] as it is now. */
    private class PartState(val part: Part) {
        val list = part.list.state.value
        private val statuses = part.list.statuses.value
        private val drafts = part.list.draftChats.value
        val profile: KnownProfile get() = part.key.profile

        /** How far back it was read, when there is more below. */
        val backTo: Double? get() = if (list.canLoadMore) list.reachesBackTo ?: 0.0 else null

        fun owned(rows: List<SessionSummary>, projects: Map<String, List<Project>>): List<OwnedChat> = rows.map { row ->
            OwnedChat(
                owner = part.owner,
                filter = part.key.filter,
                session = row,
                status = statuses[row.id],
                draft = row.id in drafts,
                project = projects[profile.name]?.projectOf(row)?.takeUnless { it.isNoProject },
            )
        }
    }

    /** The search box: every profile in the list answers it. */
    val query = TextFieldState()

    private val choices = MutableStateFlow(Choices())
    private val launch = choices.map { it.launch }.stateIn(viewModelScope, SharingStarted.Eagerly, null)
    private var restoring: Job? = null

    /** The signed-in session everything here was read and typed in ([GatewayConnection.session]). */
    private var session = connection.session.value

    private val parts = MutableStateFlow<Map<PartKey, Part>>(emptyMap())
    private val turns = Semaphore(READS_AT_ONCE)

    /** The parts read since the list was opened. */
    private val settled = MutableStateFlow<Set<PartKey>>(emptySet())
    private val order = MutableStateFlow(SteadyOrder())

    private val visible = MutableStateFlow(false)

    /** Profiles the gateway said changed, not read again yet. */
    private val changedProfiles = MutableStateFlow<Set<String>>(emptySet())

    /** Some profile changed, and which one isn't known. */
    private val changedSomewhere = Channel<Unit>(Channel.CONFLATED)

    // Also while the sidebar is away: coming back to it after a sign-out must not find the last account's chats there.
    // Worked out from everything as it is by then, not one change after the other: what is saved of the profiles is found at
    // about the same moment, and the list would be drawn again in between for each of them.
    val state: StateFlow<AllChatsUiState> = parts.flatMapLatest { parts ->
        val lists = parts.values.flatMap { listOf(it.list.state, it.list.statuses, it.list.draftChats) }
        merge(choices, settled, order, *lists.toTypedArray()).conflate()
            .map { put(parts.values.map(::PartState), choices.value, settled.value, order.value) }
    }.stateIn(viewModelScope, SharingStarted.Eagerly, AllChatsUiState())

    /** The list whose archived chat can still be put back; the newest one's, when there are several. */
    internal val undoing: StateFlow<SessionsViewModel?> = parts.flatMapLatest { parts ->
        if (parts.isEmpty()) return@flatMapLatest flowOf(null)
        combine(parts.values.map { part -> part.list.state.map { it.undo to part.list } }) { lists ->
            lists.filter { (undo, _) -> undo != null }.maxByOrNull { (undo, _) -> undo!!.atMillis }?.second
        }
    }.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    init {
        viewModelScope.launch { choices.map(::kept).collect(::keepParts) }
        viewModelScope.launch { connection.session.collect { startOver() } }
        viewModelScope.launch {
            // Again on the next connection, or as the list opens, for as long as it hasn't said.
            combine(connection.state, choices.map { it.gateway.takeIf { _ -> it.showing && it.launch == null } }, visible, ::Triple)
                .distinctUntilChanged()
                .collectLatest { (state, gateway, _) -> if (gateway != null && state is ConnectionState.Connected) askLaunch(gateway) }
        }
        viewModelScope.launch {
            connection.events.filter { it.type == "sessions.changed" }.collect { event ->
                val names = event.changedProfiles()
                // A name that isn't known here may be the gateway's own for a profile that is.
                if (names != null && choices.value.profiles.mapTo(HashSet()) { it.name }.containsAll(names)) {
                    changedProfiles.update { it + names }
                } else {
                    changedSomewhere.trySend(Unit)
                }
            }
        }
        viewModelScope.launch {
            // Changes while the link was down were missed.
            connection.state.map { it is ConnectionState.Connected }.distinctUntilChanged().filter { it }
                .collect { changedSomewhere.trySend(Unit) }
        }
        viewModelScope.launch {
            combine(visible, connection.idle, choices) { visible, idle, choices -> visible && !idle && choices.showing }
                .distinctUntilChanged()
                .collectLatest { looking ->
                    parts.value.values.forEach { it.list.setVisible(looking) }
                    if (looking) keepRead()
                }
        }
        viewModelScope.launch {
            // An older gateway doesn't say whose the chat of a running turn is, and an imported profile has another's chat ids.
            combine(visible, choices) { visible, choices -> if (visible && choices.showing) choices.profiles.mapTo(HashSet()) { it.name } else emptySet() }
                .distinctUntilChanged()
                .collect { names -> active.nameOwners(this@AllChatsViewModel, names) }
        }
    }

    /** Has [gateway] say which profile it was launched as. One it has no name for ("custom") says nothing. */
    private suspend fun askLaunch(gateway: SavedGateway) {
        val said = profiles.launchProfile(gateway.gatewayUrl) ?: return
        if (choices.value.gateway != gateway) return
        choose { now -> if (now.profiles.any { it.name == said }) now.copy(launch = said) else now }
    }

    /** Signed out, or signed in to somewhere else: what was read, picked or typed until then isn't for whoever is next. */
    private fun startOver() {
        if (session == connection.session.value) return
        session = connection.session.value
        forget()
    }

    private fun forget() {
        restoring?.cancel()
        query.clearText()
        choices.update { Choices(it.beginning + 1, groupBy = it.groupBy, sort = it.sort, runs = it.runs, open = it.open) }
        // Now, not once the choices come round: nothing of before may show or be read in between.
        keepParts(emptyList())
        order.value = SteadyOrder()
    }

    /** Lists [gateway]'s profiles, if that is what the sidebar was left on there. */
    fun bind(gateway: SavedGateway) {
        startOver()
        if (choices.value.gateway == gateway) return
        forget()
        choices.update { it.copy(gateway = gateway) }
        restoring = viewModelScope.launch {
            val saved = prefs.read().allProfiles
            val here = saved.byGateway[gateway.gatewayUrl.value]
            choices.update { now ->
                now.copy(
                    on = here?.on ?: false,
                    profiles = here?.profiles.orEmpty(),
                    launch = here?.launch,
                    groupBy = ChatGrouping.entries.find { it.name == saved.groupBy } ?: ChatGrouping.Status,
                    sort = ChatSort.entries.find { it.name == saved.sort } ?: ChatSort.Recent,
                    runs = RUN_FILTERS.filterTo(LinkedHashSet()) { it.name in saved.runs },
                    restored = true,
                )
            }
        }
    }

    /** The list is on screen, or no longer is. */
    fun setVisible(shown: Boolean) {
        visible.value = shown
    }

    /** Puts the rows in order again, which otherwise keep their places while the list is open ([SteadyOrder]). */
    fun reorder() {
        order.value = SteadyOrder()
    }

    /** The gateway's profiles, as [bots] has them. */
    fun setProfiles(bots: BotsUiState) {
        // Another gateway's, or not read yet.
        if (bots.gateway == null || bots.gateway != choices.value.gateway?.gatewayUrl || bots.all.isEmpty()) return
        val profiles = knownProfiles(bots.all)
        choose { now ->
            // One that is hidden or gone has no chip left to take it out with.
            now.copy(profiles = profiles, picked = now.picked intersect profiles.filterNot { it.hidden }.mapTo(HashSet()) { it.name })
        }
    }

    /** Opens the chat [id] of [profile], or with no [id] a new one there. It goes by the profile's name, whoever the gateway runs as. */
    internal fun target(gateway: SavedGateway, profile: KnownProfile, id: String?, title: String?, readUpTo: Double? = null): ChatTarget =
        ChatTarget(gateway, id, title, profile = profile.name, readUpTo = readUpTo, launchByName = profile.name == choices.value.launch)

    /** Lists all profiles, or just the one in use. */
    fun setOn(on: Boolean) = choose { it.copy(on = on, picked = emptySet()) }

    /** Adds [profile] to those the list is narrowed to, or takes it out; null shows all of them. */
    fun pick(profile: KnownProfile?) = choices.update { now ->
        val picked = when {
            profile == null -> emptySet()
            profile.name in now.picked -> now.picked - profile.name
            else -> now.picked + profile.name
        }
        // All of them, one by one, is the same as all of them.
        now.copy(picked = picked.takeUnless { it.size == now.profiles.count { p -> !p.hidden } }.orEmpty())
    }

    fun setGroupBy(by: ChatGrouping) = choose { it.copy(groupBy = by) }

    fun setSort(sort: ChatSort) = choose { it.copy(sort = sort) }

    fun setRuns(filter: SessionListFilter, shown: Boolean) = choose { it.copy(runs = if (shown) it.runs + filter else it.runs - filter) }

    fun resetFilters() = choose { it.copy(sort = ChatSort.Recent, runs = emptySet()) }

    /** The list [chat] is in, which changes it and reads it; null once its profile has left the list. */
    internal fun listOf(chat: OwnedChat): SessionsViewModel? =
        parts.value.values.firstOrNull { it.owner.key == chat.owner.key && it.key.filter == chat.filter }?.list

    /**
     * [chat] is the open one, and the sidebar's list of one profile is of [listed]. That list is no place to change a chat of
     * another profile in, as it may have one with the same id. So the chat's own profile's list is kept for as long as it is
     * open, shown here or not. The launch profile by its name counts as another than the one that goes by none: the gateway
     * may have been started as a different one since. A bot's permanent chat isn't changed from its menu, so it needs none.
     */
    fun setOpen(chat: ChatTarget, listed: String?) = choices.update { now ->
        now.copy(open = chat.profile.takeIf { chat.bot == null && it != listed })
    }

    /** The lists of chats there are, by the name of their profile: of those shown, and the open chat's ([setOpen]). */
    internal val chatLists: StateFlow<Map<String, SessionsViewModel>> = parts
        .map { all -> all.values.filter { it.key.filter == SessionListFilter.Chats }.associate { it.key.profile.name to it.list } }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyMap())

    /** Reads [profile]'s chats again, as a menu opens on one of them: they are only kept up with while the list is looked at. */
    fun readAgain(profile: String?) = parts.value.values.filter { it.key.profile.name == profile }.forEach { it.changed() }

    fun refresh() {
        settled.value = emptySet()
        parts.value.values.forEach { it.list.refresh() }
    }

    /**
     * Reads older chats, a page of one profile at a time: the one whose pages go back the least, as nothing older than
     * those can show before it (see [downTo]).
     */
    fun loadMore() {
        val list = wanted(choices.value).mapNotNull(parts.value::get).map(::PartState)
            .behind(choices.value)?.part?.list ?: return
        viewModelScope.launch {
            // Its newest rows may just be read again, and a page asked for meanwhile is dropped.
            list.awaitRead()
            list.loadMore()
        }
    }

    fun dismissMessage() = parts.value.values.forEach { it.list.dismissMessage() }

    fun consumeSessionExpired() = parts.value.values.forEach { it.list.consumeSessionExpired() }

    /** Makes [change] and saves it, once what was saved before has been read. */
    private fun choose(change: (Choices) -> Choices): Job {
        val (beginning, gateway) = choices.value
        return viewModelScope.launch {
            if (gateway == null) return@launch
            restoring?.join()
            val before = choices.value
            if (before.gateway != gateway || before.beginning != beginning) return@launch
            val now = choices.updateAndGet(change)
            if (now == before) return@launch
            prefs.edit { saved ->
                saved.copy(
                    allProfiles = saved.allProfiles.copy(
                        groupBy = now.groupBy.name,
                        sort = now.sort.name,
                        runs = now.runs.mapTo(LinkedHashSet()) { it.name },
                        byGateway = saved.allProfiles.byGateway +
                            (gateway.gatewayUrl.value to AllProfilesGateway(on = now.on, profiles = now.profiles, launch = now.launch)),
                    ),
                )
            }
        }
    }

    private fun wanted(choices: Choices): List<PartKey> {
        val gateway = choices.gateway?.takeIf { choices.showing } ?: return emptyList()
        return choices.profiles.filterNot { it.hidden }.flatMap { profile ->
            PART_FILTERS.filter { it == SessionListFilter.Chats || it in choices.runs }.map { PartKey(gateway, profile, it) }
        }
    }

    /** The lists there have to be: those shown, and the open chat's own. */
    private fun kept(choices: Choices): List<PartKey> {
        val shown = wanted(choices)
        if (choices.gateway == null || !choices.restored || choices.open == null) return shown
        val profile = choices.profiles.find { it.name == choices.open } ?: KnownProfile(choices.open)
        return (shown + PartKey(choices.gateway, profile, SessionListFilter.Chats)).distinct()
    }

    private fun keepParts(wanted: List<PartKey>) {
        val before = parts.value
        parts.value = wanted.associateWith { before[it] ?: newPart(it) }
        (before.keys - wanted.toSet()).forEach { before.getValue(it).close() }
        settled.update { it intersect wanted.toSet() }
    }

    private fun newPart(key: PartKey): Part {
        // Changes that come while it reads are one more read, not one each.
        val changes = MutableSharedFlow<Unit>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)
        // A search looks through all of a profile's chats and runs, so one list per profile answers it.
        val box = if (key.filter == SessionListFilter.Chats) query else TextFieldState()
        val list = newList(ListPart(key.filter, launch, box, changes, turns))
        // In the list's own scope, so it ends with the list.
        list.viewModelScope.launch { list.listReads.collect { read -> if (read is ListRead.Done) settled.update { it + key } } }
        list.setVisible(visible.value && !connection.idle.value)
        // By name, also when that is the launch profile: the gateway may have been started as another one since.
        list.bind(key.gateway, key.profile.name)
        return Part(key, list, changes)
    }

    /**
     * Reads the profiles again as they change, for as long as someone is looking. Newer gateways say which profile
     * changed; for the others every profile is read, but not more than once in [ALL_EVERY_MS].
     */
    private suspend fun keepRead(): Unit = coroutineScope {
        settled.value = emptySet()
        changedProfiles.value = emptySet()
        changedSomewhere.tryReceive()
        // From the top: an older page may have lost a chat since, which no change says.
        parts.value.values.filterNot { it.list.reading }.forEach { it.list.refreshQuietly() }
        launch {
            while (true) {
                delay(ALL_EVERY_MS)
                changedSomewhere.receive()
                parts.value.values.forEach { it.changed() }
            }
        }
        while (true) {
            changedProfiles.first { it.isNotEmpty() }
            // A turn changes its chat a few times in a row.
            delay(SETTLE_MS)
            val names = changedProfiles.getAndUpdate { emptySet() }
            parts.value.values.filter { it.key.profile.name in names }.forEach { it.changed() }
        }
    }

    /** There are more chats to read, of those the grouping goes back to. */
    private fun PartState.goesOn(by: ChatGrouping): Boolean =
        backTo?.let { by == ChatGrouping.Date || it > clock.now().toEpochMilliseconds() / 1000.0 - CURRENT_SECONDS } ?: false

    /** The part to read on in, of those the list is narrowed to; null when none has more to show. */
    private fun List<PartState>.behind(choices: Choices): PartState? =
        filter { it.goesOn(choices.groupBy) && (choices.picked.isEmpty() || it.profile.name in choices.picked) }.maxByOrNull { it.backTo!! }

    private fun put(kept: List<PartState>, choices: Choices, settled: Set<PartKey>, order: SteadyOrder): AllChatsUiState {
        val wanted = wanted(choices).toSet()
        val parts = kept.filter { it.part.key in wanted }
        val byDate = choices.groupBy == ChatGrouping.Date
        val projects = parts.filter { it.part.key.filter == SessionListFilter.Chats }.associate { it.profile.name to it.list.projects }
        val held = parts.map { it.part }.filter { it.key in settled }.mapTo(HashSet()) { it.owner.key to it.key.filter }
        // What is saved of each profile is found a moment apart. It shows all at once: one profile's chats would push in
        // between the others'.
        val restored = parts.filter { it.list.restored }.mapTo(HashSet()) { it.part.key }
        val restoring = order.isEmpty && !restored.containsAll(wanted)
        val rows = if (restoring) emptyList() else parts.flatMap { it.owned(it.list.sessions, projects) }
        // By key once more: two rows with one key would crash the list.
        val all = order.place(rows.distinctBy { it.key }, choices.sort) { chat ->
            chat.owner.key to chat.filter in held
        }
        val behind = parts.behind(choices)
        val chats = if (byDate) downTo(behind?.backTo, all) else currentChats(all, clock.now().toEpochMilliseconds())
        order.keep(chats)
        val searched = parts.filter { it.part.key.filter == SessionListFilter.Chats }
        val failed = parts.filter { it.list.error != null || it.list.savedCopyAt != null }
        val noneRead = parts.isNotEmpty() && failed.size == parts.size
        val savedAt = failed.mapNotNull { it.list.savedCopyAt }.minOrNull().takeIf { noneRead }
        return AllChatsUiState(
            gateway = choices.gateway?.gatewayUrl,
            chosen = choices.on,
            on = choices.showing,
            profiles = choices.profiles,
            launch = choices.launch,
            picked = choices.picked,
            groupBy = choices.groupBy,
            sort = choices.sort,
            runs = choices.runs,
            chats = chats,
            olderByDate = !byDate && (chats.size < all.size || parts.any { it.list.canLoadMore }),
            results = searched.mapNotNull { part -> part.list.searchResults?.let { part.owned(it, projects) } }
                .takeIf { it.isNotEmpty() }?.let { interleaved(it).distinctBy { chat -> chat.key } },
            searching = searched.any { it.list.searching },
            searchedFor = searched.map { it.list.searchedFor }.distinct().singleOrNull(),
            loading = chats.isEmpty() && (choices.profiles.isEmpty() || restoring || parts.any { it.list.loading }),
            refreshing = parts.any { it.list.refreshing },
            unreadable = if (noneRead) emptyList() else failed.map { it.profile }.distinct(),
            savedCopyAt = savedAt,
            error = if (noneRead && savedAt == null) failed.firstNotNullOfOrNull { it.list.error } else null,
            canLoadMore = behind != null,
            partlyRead = parts.filter { !it.list.answered || it.goesOn(choices.groupBy) }.mapTo(HashSet()) { it.profile.name },
            loadingMore = parts.any { it.list.loadingMore },
            rowsRead = parts.sumOf { it.list.nextOffset },
            message = kept.firstNotNullOfOrNull { it.list.message },
            sessionExpired = kept.any { it.list.sessionExpired },
        )
    }

    override fun onCleared() {
        active.nameOwners(this, emptySet())
        parts.value.values.forEach { it.close() }
    }

    private companion object {
        /** Reads out at once: one fewer than the HTTP client opens to a host, so opening a chat doesn't wait. */
        const val READS_AT_ONCE = 4

        const val SETTLE_MS = 400L
        const val ALL_EVERY_MS = 10_000L
    }
}
