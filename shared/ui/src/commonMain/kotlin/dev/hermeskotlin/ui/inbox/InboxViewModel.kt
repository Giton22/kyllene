package dev.hermeskotlin.ui.inbox

import androidx.lifecycle.ViewModel
import dev.hermeskotlin.ui.Rereads
import dev.hermeskotlin.ui.isDesktop
import dev.hermeskotlin.ui.resources.*
import org.jetbrains.compose.resources.StringResource
import androidx.lifecycle.viewModelScope
import dev.hermeskotlin.core.connection.ConnectionState
import dev.hermeskotlin.core.connection.GatewayConnection
import dev.hermeskotlin.core.cron.CronApi
import dev.hermeskotlin.core.cron.CronJob
import dev.hermeskotlin.core.gateway.SavedGateway
import dev.hermeskotlin.core.inbox.ChipMode
import dev.hermeskotlin.core.inbox.Follow
import dev.hermeskotlin.core.inbox.Following
import dev.hermeskotlin.core.inbox.InboxApi
import dev.hermeskotlin.core.inbox.InboxGroups
import dev.hermeskotlin.core.inbox.InboxLayout
import dev.hermeskotlin.core.inbox.InboxNotices
import dev.hermeskotlin.core.inbox.InboxPluginTooOld
import dev.hermeskotlin.core.inbox.InboxRun
import dev.hermeskotlin.core.inbox.InboxStore
import dev.hermeskotlin.core.inbox.NoInboxNotices
import dev.hermeskotlin.core.chat.ComposeDraft
import dev.hermeskotlin.core.chat.DraftStart
import dev.hermeskotlin.core.chat.OutgoingAttachment
import dev.hermeskotlin.core.network.ApiResult
import dev.hermeskotlin.core.push.PushApi
import dev.hermeskotlin.core.push.PushSetup
import dev.hermeskotlin.core.push.PushStatus
import dev.hermeskotlin.core.settings.SettingsStore
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Clock
import kotlin.time.ExperimentalTime

/** What the Inbox list shows: every run, only the failed ones, one job's, or one of the user's groups. */
sealed interface InboxFilter {
    data object All : InboxFilter
    data object Failed : InboxFilter
    data class Job(val bot: String, val job: String) : InboxFilter

    /** A group the user made; [name] null is "Other", the jobs in no group. */
    data class Group(val name: String?) : InboxFilter

    /** What names this filter in a list (a folder's or a chip's key): one per filter, whatever a group is called. */
    val key: String get() = when (this) {
        All -> "all"
        Failed -> "failed"
        is Job -> "job:$bot/$job"
        is Group -> if (name == null) "other" else "group:$name"
    }

    /** This filter once the group [from] is called [to]: the group's own filter follows it. */
    fun afterRename(from: String, to: String): InboxFilter = if (this is Group && name == from) Group(to) else this
}

/**
 * Whether the chip row shows: when there is more than one chip, or a failure, to tell apart, and always while a
 * filter other than All is picked, so there is a way back from it.
 */
fun showsChips(chips: Int, failed: Int, selected: InboxFilter): Boolean = chips >= 2 || failed > 0 || selected != InboxFilter.All

/** What a save of the follow page that didn't go through says. */
fun saveErrorText(error: Throwable): Words = when {
    error is InboxPluginTooOld && error.needs == InboxApi.ALL_JOBS_PLUGIN_VERSION ->
        words(Res.string.inbox_save_needs_all_jobs_plugin, InboxApi.ALL_JOBS_PLUGIN_VERSION)
    error is InboxPluginTooOld -> words(Res.string.inbox_save_plugin_too_old)
    else -> error.message?.takeIf { it.isNotBlank() }?.let { words(Res.string.inbox_save_failed_because, it) } ?: words(Res.string.inbox_save_failed)
}

/**
 * The runs a page further back adds to [have]: those not there already (a page can repeat the last second of
 * the one before), and whether the gateway may have more still (the page was full and brought something new).
 */
data class Page(val added: List<InboxRun>, val more: Boolean)

fun pageIn(have: List<InboxRun>, page: List<InboxRun>, limit: Int): Page {
    val known = have.map { it.key }.toSet()
    val added = page.distinctBy { it.key }.filter { it.key !in known }
    return Page(added, more = page.size >= limit && added.isNotEmpty())
}

/** Where the next page back starts: before the oldest run there is (plugin 0.4.2 pages strictly before it). */
fun pageCursor(runs: List<InboxRun>): Long? = runs.minOfOrNull { it.at }?.takeIf { it > 0 }

/**
 * A job's chip: what it filters to, the name it shows ([label]: the user's, else the job's own), the job's own
 * name ([own]), and how many of its runs are unread.
 */
data class JobChip(val filter: InboxFilter.Job, val label: String, val runs: Int, val unread: Int, val own: String = label) {
    val renamed: Boolean get() = label != own
}

/** A group's chip: what it filters to, its name, and how many of its runs are unread. */
data class GroupChip(val filter: InboxFilter.Group, val label: String, val runs: Int, val unread: Int)

/**
 * A chip per group the user made, in their order, then "Other" for the runs of jobs in no group. Groups with no
 * runs in the Inbox are left out, and "Other" only shows when there is a group to tell it from.
 */
fun groupChips(runs: List<InboxRun>, groups: InboxGroups, isUnread: (InboxRun) -> Boolean): List<GroupChip> {
    val byGroup = runs.groupBy { groups.of(it.bot, it.job) }
    val made = groups.names.mapNotNull { name ->
        byGroup[name]?.let { GroupChip(InboxFilter.Group(name), name, it.size, it.count(isUnread)) }
    }
    val other = byGroup[null]?.takeIf { made.isNotEmpty() }?.let { GroupChip(InboxFilter.Group(null), "Other", it.size, it.count(isUnread)) }
    return made + listOfNotNull(other)
}

/**
 * One chip per job with runs in the Inbox, the job with the newest run first, so the job that just reported is
 * at hand. Each job is named by its newest run's label, the name it goes by now.
 */
fun jobChips(runs: List<InboxRun>, groups: InboxGroups = InboxGroups(), isUnread: (InboxRun) -> Boolean): List<JobChip> =
    runs.groupBy { it.bot to it.job }
        .map { (id, ofJob) ->
            val newest = ofJob.maxBy { it.at }
            JobChip(InboxFilter.Job(id.first, id.second), groups.nameOf(newest), ofJob.size, ofJob.count(isUnread), own = newest.title)
        }
        .sortedByDescending { chip -> runs.first { it.bot == chip.filter.bot && it.job == chip.filter.job }.at }

/**
 * A folder on the Inbox's front page: a job's reports (or, split by group, a group's), its name, how many and how
 * many unread, and the newest one, whose time and opening words the folder shows.
 */
data class InboxFolder(val filter: InboxFilter, val label: String, val runs: Int, val unread: Int, val newest: InboxRun, val failed: Int)

/**
 * The Inbox's folders: per group when the chips split by group and there are groups (in the user's order, then
 * Other), else per job; either way the folder that reported last comes first, so what's new is on top.
 */
fun inboxFolders(runs: List<InboxRun>, groups: InboxGroups, isUnread: (InboxRun) -> Boolean): List<InboxFolder> {
    val byGroup = groups.mode == ChipMode.Groups && groupChips(runs, groups, isUnread).isNotEmpty()
    val folders = if (byGroup) {
        groupChips(runs, groups, isUnread).map { chip ->
            val ofGroup = runs.filtered(chip.filter, groups)
            InboxFolder(chip.filter, chip.label, chip.runs, chip.unread, ofGroup.maxBy { it.at }, ofGroup.count { it.failed })
        }
    } else {
        jobChips(runs, groups, isUnread).map { chip ->
            val ofJob = runs.filtered(chip.filter)
            InboxFolder(chip.filter, chip.label, chip.runs, chip.unread, ofJob.maxBy { it.at }, ofJob.count { it.failed })
        }
    }
    return folders.sortedByDescending { it.newest.at }
}

/** The runs [filter] keeps, in their order. */
fun List<InboxRun>.filtered(filter: InboxFilter, groups: InboxGroups = InboxGroups()): List<InboxRun> = when (filter) {
    InboxFilter.All -> this
    InboxFilter.Failed -> filter { it.failed }
    is InboxFilter.Job -> filter { it.bot == filter.bot && it.job == filter.job }
    is InboxFilter.Group -> filter { groups.of(it.bot, it.job) == filter.name }
}

/**
 * A chat to open about an Inbox report of [gatewayUrl], in the report's [profile]: [storedSessionId], the run's own
 * chat, to continue it; or, when null, a new chat that starts with [draft] (the report attached).
 */
data class ReportChat(
    val gatewayUrl: String,
    val profile: String,
    val title: String,
    val storedSessionId: String? = null,
    val draft: ComposeDraft? = null,
)

/** [key]'s whole report on its way from the gateway: to ask about it ([ask]), or to copy it. */
data class ReportFetch(val key: String, val ask: Boolean)

/** What the Inbox hands the app to do, once. */
sealed interface InboxEvent {
    data class OpenChat(val chat: ReportChat) : InboxEvent

    /** [text] onto the clipboard. */
    data class Copy(val text: String) : InboxEvent
}

/**
 * The report [run] as a Markdown file for a new chat to ask about: named for the job ([name], what the Inbox calls
 * it) and the run's time, a failed run said so in its name, holding the run's whole text. A report the gateway cut
 * short for the read ([InboxRun.truncated]) says so on its first line, so the agent doesn't take it for the whole.
 */
fun reportAttachment(run: InboxRun, name: String): OutgoingAttachment {
    val title = name.map { if (it.isISOControl() || it in FILE_NAME_UNSAFE) ' ' else it }.joinToString("")
        .replace(Regex("\\s+"), " ").trim().take(MAX_FILE_TITLE).trim().ifBlank { run.job }
    val time = run.run.replaceFirst('_', ' ')
    val file = "$title $time" + (if (run.failed) " (failed)" else "") + ".md"
    val whole = run.text.ifBlank { if (run.failed) "The run failed and left no output." else "The run left no output." }
    val text = if (run.truncated) "$TRUNCATED_NOTE\n\n$whole" else whole
    return OutgoingAttachment("report-${run.key.hashCode().toUInt().toString(16)}", file, "text/markdown", text.encodeToByteArray())
}

/** The new chat that asks about [run] ([name], what the Inbox calls its job): the report attached, the composer empty for the question. */
fun reportDraft(run: InboxRun, name: String) = ComposeDraft(attachments = listOf(reportAttachment(run, name)), start = DraftStart.Typing)

/**
 * What opening [run]'s own chat is called: it goes on where the gateway lets it, and is only there to read where
 * the run's session runs nothing but its job ([InboxRun.sessionReadOnly]); Ask about this takes the question then.
 */
internal fun runChatLabel(run: InboxRun): StringResource =
    if (run.sessionReadOnly) Res.string.inbox_open_its_chat else Res.string.inbox_continue_its_chat

/** The first line of a report the gateway cut short ([InboxRun.truncated]). */
internal const val TRUNCATED_NOTE = "> The gateway cut this report at 48 KB; the rest isn't included."

/** Characters a file name can't hold on one system or another. */
private const val FILE_NAME_UNSAFE = "/\\:*?\"<>|"
private const val MAX_FILE_TITLE = 60

/** What the Inbox's pages can ask for; [InboxViewModel] does it all, previews nothing. */
interface InboxActions {
    fun open(run: InboxRun)
    fun closeRun()
    fun markAllRead()

    /** [run] counts as read; or unread again, when it [InboxUiState.canMarkUnread]. */
    fun setRead(run: InboxRun, read: Boolean)

    /** Every run of [filter]'s folder counts as read, those paged in from further back too. */
    fun markFolderRead(filter: InboxFilter)

    /** A new chat in [run]'s profile with the whole report attached, to ask about it. */
    fun ask(run: InboxRun)

    /** Opens the chat [run] was written in ([InboxRun.session]), in its profile. */
    fun continueChat(run: InboxRun)

    /** The whole of [run]'s report onto the clipboard. */
    fun copy(run: InboxRun)

    fun setFilter(filter: InboxFilter)
    fun chooseJobs()
    fun closeJobs()
    fun setFollow(job: CronJob, follow: Follow)
    fun setFailures(on: Boolean)
    fun setAll(follow: Follow)
    fun openGroups()
    fun closeGroups()
    fun setLayout(layout: InboxLayout)
    fun setChipMode(mode: ChipMode)
    fun addGroup(name: String)
    fun renameGroup(from: String, to: String)
    fun removeGroup(name: String)
    fun assignGroup(job: InboxFilter.Job, group: String?)
    fun renameJob(chip: JobChip, name: String)

    /** The runs before the oldest one shown, from the gateway. */
    fun loadMore()
}

/** Why a run opened shows only the start of its text. */
enum class RunNote {
    /** Not connected: the rest is on the gateway. */
    Offline,

    /** The gateway no longer has the run. */
    Gone,

    /** The gateway was asked, and the read failed. */
    Failed,
}

/** Why the Inbox can't fetch from the gateway: it then shows what it kept, with this said once. */
enum class InboxBlock {
    /** Notifications anywhere is off: the Inbox goes by this phone's push registration. */
    PushOff,

    /** The gateway's herald-push plugin is older than the Inbox needs. */
    PluginOld,
}

data class InboxUiState(
    val runs: List<InboxRun> = emptyList(),
    val read: Set<String> = emptySet(),
    val since: Long = 0,
    val groups: InboxGroups = InboxGroups(),
    /** The groups page: make, rename and remove groups, and put jobs in them. */
    val grouping: Boolean = false,
    val loading: Boolean = true,
    val error: Words? = null,
    val block: InboxBlock? = null,
    val filter: InboxFilter = InboxFilter.All,
    /** The run open in full; null shows the list. */
    val open: InboxRun? = null,
    val openLoading: Boolean = false,
    /** Why the open run's text is only its start, or null when it is whole (or still coming). */
    val openNote: RunNote? = null,
    /** The follow page: every job with how it reaches the Inbox. */
    val choosing: Boolean = false,
    val jobs: List<CronJob> = emptyList(),
    val jobsLoading: Boolean = false,
    val following: Following = Following(),
    /**
     * [following] is what the gateway has: read from it, or saved to it. Until then (and after a save whose
     * outcome is unknown) the follow page can't change anything, since a save replaces the whole list.
     */
    val followingLoaded: Boolean = false,
    /** Why what this phone follows couldn't be read, while it can't. */
    val followingError: Words? = null,
    val saving: Boolean = false,
    val message: Words? = null,
    /** The gateway may have runs before the oldest one shown. */
    val more: Boolean = false,
    val loadingMore: Boolean = false,
    val moreError: Words? = null,
    /** The run whose whole report is being fetched, to ask about or copy. */
    val fetching: ReportFetch? = null,
) {
    /** Whether the follow page's controls take a change now. */
    val canEditFollowing: Boolean get() = followingLoaded && !saving

    fun isUnread(run: InboxRun): Boolean = run.key !in read && run.at > since

    /** Whether [run] can show as unread again: one from before the Inbox started counts as read whatever is done. */
    fun canMarkUnread(run: InboxRun): Boolean = run.at > since
    val unread: Int get() = runs.count(::isUnread)
    val chips: List<JobChip> get() = jobChips(runs, groups, ::isUnread)
    val folders: List<InboxFolder> get() = inboxFolders(runs, groups, ::isUnread)

    /** The front page shows folders, rather than a folder or a filter opened from it. */
    val atFolders: Boolean get() = groups.layout == InboxLayout.Folders && shownFilter == InboxFilter.All

    /** The name [run]'s job shows by: the user's, else its own. */
    fun nameOf(run: InboxRun): String = groups.nameOf(run)
    val groupChips: List<GroupChip> get() = groupChips(runs, groups, ::isUnread)
    val failed: Int get() = runs.count { it.failed }

    /**
     * The filter in force: one that no longer fits (its job left the Inbox, its group was removed, or the chips
     * now split the other way) shows everything again.
     */
    val shownFilter: InboxFilter get() = filter.takeIf { f ->
        when (f) {
            InboxFilter.All -> true
            // Once the failed runs are gone (read, or dropped), the filter would show nothing to leave from.
            InboxFilter.Failed -> runs.any { it.failed }
            is InboxFilter.Job -> (groups.mode == ChipMode.Jobs || groupChips.isEmpty()) &&
                runs.any { it.bot == f.bot && it.job == f.job }
            is InboxFilter.Group -> groups.mode == ChipMode.Groups && groupChips.any { it.filter == f }
        }
    } ?: InboxFilter.All
    val shown: List<InboxRun> get() = runs.filtered(shownFilter, groups)

    /** Every job with runs in the Inbox, for the groups page: its chip and the group it's in. */
    val groupableJobs: List<Pair<JobChip, String?>> get() = chips.map { it to groups.of(it.filter.bot, it.filter.job) }
}

/**
 * The Inbox: finished runs of the cron jobs this phone follows, newest first. The list is the gateway's
 * (`/herald-push cron inbox`), kept on the phone with the runs that came by push, so it reads offline too.
 * Following a job, and whether it notifies, is set per job on the gateway for this phone.
 *
 * The view model outlives a gateway switch: [bind] to another gateway starts clean, and whatever was still under
 * way for the last one (a list read, a run opened, a save) is cancelled, its answer dropped if it comes anyway.
 */
@OptIn(ExperimentalTime::class, FlowPreview::class)
class InboxViewModel(
    private val api: InboxApi,
    private val store: InboxStore,
    private val cron: CronApi,
    private val push: PushSetup,
    private val connection: GatewayConnection,
    private val settings: SettingsStore,
    /** Takes down the notifications of the runs read here. */
    private val notices: InboxNotices = NoInboxNotices,
) : ViewModel(), InboxActions {

    private val _state = MutableStateFlow(InboxUiState())
    val state: StateFlow<InboxUiState> = _state.asStateFlow()

    private val _events = Channel<InboxEvent>(Channel.BUFFERED)

    /** Chats to open and text to copy, each handed over once. */
    val events: Flow<InboxEvent> = _events.receiveAsFlow()

    private var gateway: SavedGateway? = null

    /** Counts the gateways bound, so work started for one can tell it is no longer wanted. */
    private var generation = 0

    /** Counts the saves of the follow page, so a read that started before one doesn't undo it. */
    private var saves = 0

    /** The page shows, in an open sidebar: only then does it ask the gateway again by itself. */
    private val visible = MutableStateFlow(false)

    /** When the follow page's jobs are read, once it's opened ([chooseJobs]). */
    private val jobReads = Rereads(connection, visible, JOBS_EVERY_MS)

    /** Runs paged in from before the kept ones; only on the screen, never kept. */
    private var older: List<InboxRun> = emptyList()

    /** Moves the store to the bound gateway; every look at the gateway waits for it. */
    private var bindJob: Job? = null
    private var loadJob: Job? = null
    private var openJob: Job? = null
    private var followJob: Job? = null
    private var saveJob: Job? = null
    private var moreJob: Job? = null
    private var fetchJob: Job? = null

    /** Where the Inbox's lists were left (the folders, and the run list per folder), for the page to put back. */
    val places = mutableMapOf<String, ListPlace>()

    init {
        viewModelScope.launch {
            store.state.collect { kept ->
                // Another gateway's Inbox (the store is shared, and moves first) is not this one's.
                if (store.bound != gateway?.gatewayUrl?.value) return@collect
                _state.update { it.copy(runs = withOlder(kept.runs), read = kept.read, since = kept.since, groups = kept.groups) }
            }
        }
        // A run finished on the gateway: cron output arrives without an event of its own, so a sessions change
        // (an agent run is a session) is the nudge to look again. Each look reads the gateway's output files, so
        // only while the Inbox shows, and once for a burst.
        viewModelScope.launch {
            connection.events.filter { it.type == "sessions.changed" || it.type == "cron.changed" }
                .debounce(1_000)
                .collect { if (idle()) load(quiet = true) }
        }
        viewModelScope.launch {
            _state.map { it.choosing }.distinctUntilChanged().collectLatest { if (it) jobReads.follow(::readJobs) }
        }
        viewModelScope.launch { connection.events.filter { it.type == "cron.changed" }.collect { jobReads.changed() } }
        // Opened while the socket was still coming up: look once it is there. The follow page too, which waits
        // with its controls off until what this phone follows has been read.
        viewModelScope.launch {
            connection.state.map { it is ConnectionState.Connected }.distinctUntilChanged().collect { connected ->
                if (connected && visible.value && gateway != null) lookAgain()
            }
        }
        viewModelScope.launch {
            combine(push.status, settings.settings) { status, prefs -> status.state to (prefs?.pushAnywhere == true) }
                .collect { (status, on) ->
                    val block = when {
                        !on || status == PushStatus.State.Off -> InboxBlock.PushOff
                        status == PushStatus.State.NotInstalled -> InboxBlock.PushOff
                        else -> null
                    }
                    val was = _state.value.block
                    _state.update { it.copy(block = block ?: it.block.takeIf { b -> b == InboxBlock.PluginOld }) }
                    if (was == InboxBlock.PushOff && block == null) load()
                }
        }
    }

    fun bind(gateway: SavedGateway) {
        if (this.gateway == gateway) return
        val first = this.gateway == null
        this.gateway = gateway
        generation++
        listOf(bindJob, loadJob, openJob, followJob, saveJob, moreJob, fetchJob).forEach { it?.cancel() }
        older = emptyList()
        places.clear()
        if (!first) {
            // Nothing of the last gateway's carries over: its jobs, what it follows, the run open, the filter.
            val block = _state.value.block?.takeIf { it == InboxBlock.PushOff }
            _state.value = InboxUiState(block = block)
        }
        val url = gateway.gatewayUrl.value
        val gen = generation
        bindJob = viewModelScope.launch {
            store.bind(url, Clock.System.now().epochSeconds)
            if (gen != generation) return@launch
            val kept = store.state.value
            _state.update { it.copy(runs = withOlder(kept.runs), read = kept.read, since = kept.since, groups = kept.groups) }
        }
        load()
    }

    /** Whether the page shows; it reads the gateway again when it comes into sight. */
    fun setVisible(visible: Boolean) {
        val was = this.visible.value
        if (visible && !was) jobReads.now()
        this.visible.value = visible
        if (!visible) {
            // A chat asked for out of sight would open by itself later, the next time the Inbox shows.
            fetchJob?.cancel()
            while (_events.tryReceive().isSuccess) Unit
        }
        if (visible && !was && gateway != null) lookAgain()
    }

    /**
     * Reads the list again, and what this phone follows when the follow page waits for it (it was opened offline, or
     * out of sight when the socket came back).
     */
    private fun lookAgain() {
        load(quiet = _state.value.runs.isNotEmpty())
        val s = _state.value
        if (s.choosing && !s.followingLoaded && !s.saving && followJob?.isActive != true) readFollowing()
    }

    fun refresh() = load()

    override fun setFilter(filter: InboxFilter) = _state.update { it.copy(filter = filter) }

    /** Opens the Inbox on folders, or on every report in one list. */
    override fun setLayout(layout: InboxLayout) {
        _state.update { it.copy(filter = InboxFilter.All) }
        editGroups { it.copy(layout = layout) }
    }

    /** Splits the chips by job or by the user's groups. */
    override fun setChipMode(mode: ChipMode) {
        _state.update { it.copy(filter = InboxFilter.All) }
        editGroups { it.copy(mode = mode) }
    }

    override fun openGroups() = _state.update { it.copy(grouping = true) }

    override fun closeGroups() = _state.update { it.copy(grouping = false) }

    override fun addGroup(name: String) = editGroups { it.add(name) }

    override fun renameGroup(from: String, to: String) {
        val groups = _state.value.groups
        if (from !in groups.names || groups.refusal(to, renaming = from) != null) return
        // The folder or chip open on that group stays open under its new name.
        _state.update { it.copy(filter = it.filter.afterRename(from, InboxGroups.cleanName(to))) }
        editGroups { it.rename(from, to) }
    }

    override fun removeGroup(name: String) = editGroups { it.remove(name) }

    override fun assignGroup(job: InboxFilter.Job, group: String?) = editGroups { it.assign(job.bot, job.job, group) }

    /** Calls [chip]'s job [name] on this phone; blank puts its own name back. */
    override fun renameJob(chip: JobChip, name: String) = editGroups { it.renameJob(chip.filter.bot, chip.filter.job, name, chip.own) }

    private fun editGroups(change: (InboxGroups) -> InboxGroups) {
        val url = gateway?.gatewayUrl?.value ?: return
        viewModelScope.launch {
            bindJob?.join()
            store.editGroups(url, change)
        }
    }

    fun dismissMessage() = _state.update { it.copy(message = null) }

    /** Nothing open over the list, and the list in sight: a background look won't get in the way. */
    private fun idle(): Boolean = visible.value && gateway != null && _state.value.open == null && !_state.value.choosing

    private fun load(quiet: Boolean = false) {
        if (gateway == null) return
        loadJob?.cancel()
        val gen = generation
        loadJob = viewModelScope.launch { loadNow(quiet, gen) }
    }

    private suspend fun loadNow(quiet: Boolean, gen: Int) {
        bindJob?.join()
        val url = gateway?.gatewayUrl?.value ?: return
        if (gen != generation) return
        if (!quiet) _state.update { it.copy(loading = it.runs.isEmpty(), error = null) }
        if (!ready()) {
            _state.update { it.copy(loading = false) }
            return
        }
        val result = runCatching { api.runs(InboxApi.PAGE) }
        if (gen != generation) return
        result.onSuccess { runs ->
            // A full look back starts the paging over; a quiet one keeps what was paged in.
            if (!quiet) older = emptyList()
            store.replace(url, runs, complete = runs.size < InboxApi.PAGE)
            if (gen != generation) return
            _state.update {
                it.copy(
                    // The store holds another gateway's Inbox when it moved meanwhile: this one's runs stay.
                    runs = if (store.bound == url) withOlder(store.state.value.runs) else it.runs,
                    loading = false,
                    error = null,
                    block = it.block.takeIf { b -> b == InboxBlock.PushOff },
                    more = if (quiet && older.isNotEmpty()) it.more else runs.size >= InboxApi.PAGE,
                    moreError = null,
                )
            }
        }.onFailure { e ->
            val old = e is InboxPluginTooOld
            _state.update {
                it.copy(
                    loading = false,
                    block = if (old) InboxBlock.PluginOld else it.block,
                    error = if (old || it.runs.isNotEmpty() || quiet) null else e.said(Res.string.inbox_load_failed),
                )
            }
        }
    }

    override fun loadMore() {
        val s = _state.value
        if (gateway == null || !s.more || s.loadingMore || moreJob?.isActive == true) return
        val before = pageCursor(s.runs) ?: return
        val gen = generation
        _state.update { it.copy(loadingMore = true, moreError = null) }
        moreJob = viewModelScope.launch {
            val result = if (ready()) runCatching { api.runs(InboxApi.PAGE, before) } else null
            if (gen != generation) return@launch
            if (result == null) {
                _state.update { it.copy(loadingMore = false, moreError = words(Res.string.inbox_not_connected)) }
                return@launch
            }
            result.onSuccess { page ->
                val (added, more) = pageIn(_state.value.runs, page, InboxApi.PAGE)
                older = (older + added).distinctBy { it.key }
                // Onto the runs shown, which are this gateway's: the shared store may hold another's.
                _state.update { it.copy(runs = withOlder(it.runs), loadingMore = false, more = more) }
            }.onFailure { e ->
                _state.update { it.copy(loadingMore = false, moreError = e.said(Res.string.inbox_load_more_failed)) }
            }
        }
    }

    /** The kept runs and the ones paged in from before them, newest first, each once. */
    private fun withOlder(kept: List<InboxRun>): List<InboxRun> =
        if (older.isEmpty()) kept else (kept + older).distinctBy { it.key }.sortedByDescending { it.at }

    /** Whether the gateway can be asked now: connected, with Notifications anywhere on. */
    private suspend fun ready(): Boolean {
        if (connection.state.value !is ConnectionState.Connected) return false
        val prefs = settings.settings.first { it != null }
        if (prefs?.pushAnywhere != true) {
            _state.update { it.copy(block = InboxBlock.PushOff) }
            return false
        }
        return true
    }

    override fun open(run: InboxRun) {
        val url = gateway?.gatewayUrl?.value ?: return
        val gen = generation
        _state.update { it.copy(open = run, openLoading = true, openNote = null) }
        openJob?.cancel()
        openJob = viewModelScope.launch {
            bindJob?.join()
            if (gen != generation) return@launch
            markRead(url, listOf(run))
            val (full, note) = when {
                !ready() -> null to RunNote.Offline
                else -> runCatching { api.read(run)?.keeping(run) }.fold(
                    onSuccess = { it to (if (it == null) RunNote.Gone else null) },
                    onFailure = { null to RunNote.Failed },
                )
            }
            if (gen != generation) return@launch
            if (full != null) {
                store.add(url, full)
                if (older.any { it.key == full.key }) older = older.map { if (it.key == full.key) full.asKept() else it }
            }
            _state.update { state ->
                if (state.open?.key != run.key) return@update state
                state.copy(open = full ?: run, openLoading = false, openNote = note)
            }
        }
    }

    /** Opens the run [key] names ([InboxRun.key]), from a notification; it came by push, so it's kept. */
    fun openKey(key: String) {
        val gen = generation
        openJob?.cancel()
        openJob = viewModelScope.launch {
            // The push that brought it may still be on its way into the store.
            val run = withTimeoutOrNull(OPEN_KEY_WAIT_MS) {
                store.state.first { kept -> store.bound == gateway?.gatewayUrl?.value && kept.runs.any { it.key == key } }
            }?.runs?.firstOrNull { it.key == key }
            if (gen != generation) return@launch
            if (run == null) {
                val gone = if (isDesktop) Res.string.inbox_report_not_here_computer else Res.string.inbox_report_not_here_phone
                _state.update { it.copy(message = words(gone)) }
                return@launch
            }
            _state.update { it.copy(choosing = false, grouping = false) }
            open(run)
        }
    }

    override fun closeRun() {
        openJob?.cancel()
        _state.update { it.copy(open = null, openLoading = false, openNote = null) }
    }

    override fun markAllRead() {
        val url = gateway?.gatewayUrl?.value ?: return
        val also = older
        val gen = generation
        viewModelScope.launch {
            bindJob?.join()
            if (gen != generation) return@launch
            val all = store.state.value.runs.takeIf { store.bound == url }.orEmpty() + also
            store.markAllRead(url, also)
            notices.runsRead(url, all.map { it.key })
        }
    }

    override fun setRead(run: InboxRun, read: Boolean) {
        val url = gateway?.gatewayUrl?.value ?: return
        if (!read && !_state.value.canMarkUnread(run)) return
        val gen = generation
        viewModelScope.launch {
            bindJob?.join()
            if (gen != generation) return@launch
            if (read) markRead(url, listOf(run)) else store.markUnread(url, run)
        }
    }

    override fun markFolderRead(filter: InboxFilter) {
        val url = gateway?.gatewayUrl?.value ?: return
        val s = _state.value
        // What the folder shows: the kept runs and those paged in from further back alike.
        val runs = s.runs.filtered(filter, s.groups)
        if (runs.isEmpty()) return
        val gen = generation
        viewModelScope.launch {
            bindJob?.join()
            if (gen != generation) return@launch
            markRead(url, runs)
        }
    }

    /** [runs] count as read, and their notifications go. */
    private suspend fun markRead(url: String, runs: List<InboxRun>) {
        store.markRead(url, runs)
        notices.runsRead(url, runs.map { it.key })
    }

    override fun ask(run: InboxRun) = fetchWhole(run, ask = true) { url, whole, note ->
        if (whole == null) {
            _state.update { it.copy(message = note.askText()) }
            return@fetchWhole
        }
        markRead(url, listOf(run))
        val name = _state.value.nameOf(run)
        _events.send(InboxEvent.OpenChat(ReportChat(url, run.bot, name, draft = reportDraft(whole, name))))
    }

    override fun continueChat(run: InboxRun) {
        val url = gateway?.gatewayUrl?.value ?: return
        val session = run.session ?: return
        val gen = generation
        viewModelScope.launch {
            bindJob?.join()
            if (gen != generation) return@launch
            markRead(url, listOf(run))
            _events.send(InboxEvent.OpenChat(ReportChat(url, run.bot, _state.value.nameOf(run), storedSessionId = session)))
        }
    }

    override fun copy(run: InboxRun) = fetchWhole(run, ask = false) { _, whole, note ->
        _events.send(InboxEvent.Copy(whole?.text ?: run.text))
        val message = when {
            whole == null -> note.copyText()
            // The ask's file says so on its first line; the clipboard keeps the report's own text, so this says it.
            whole.truncated -> Res.string.inbox_copied_truncated
            else -> Res.string.inbox_copied
        }
        _state.update { it.copy(message = words(message)) }
    }

    /**
     * Gets [run]'s whole report: the one open, when it came whole, else a read from the gateway; then [then] with it,
     * or with null and why there's only the start. One at a time: a second tap waits for nothing. Dropped once the
     * Inbox moves to another gateway.
     */
    private fun fetchWhole(run: InboxRun, ask: Boolean, then: suspend (url: String, whole: InboxRun?, note: RunNote) -> Unit) {
        val url = gateway?.gatewayUrl?.value ?: return
        if (fetchJob?.isActive == true) return
        val gen = generation
        _state.update { it.copy(fetching = ReportFetch(run.key, ask)) }
        fetchJob = viewModelScope.launch {
            try {
                bindJob?.join()
                // The run still opening is being read already: that read is the one to wait for, not a second.
                if (_state.value.let { it.open?.key == run.key && it.openLoading }) openJob?.join()
                val s = _state.value
                val shown = s.open?.takeIf { it.key == run.key && !s.openLoading && s.openNote == null }
                val (whole, note) = when {
                    shown != null -> shown to RunNote.Failed
                    !ready() -> null to RunNote.Offline
                    else -> runCatching { api.read(run) }.fold(
                        onSuccess = { it to RunNote.Gone },
                        onFailure = { null to RunNote.Failed },
                    )
                }
                if (gen != generation) return@launch
                // The plugin's read carries the run's chat too, or says it has none now; a list from an older one may not have.
                val kept = whole?.keeping(run)
                if (kept != null && shown == null) {
                    store.add(url, kept)
                    if (older.any { it.key == kept.key }) older = older.map { if (it.key == kept.key) kept.asKept() else it }
                }
                then(url, kept, note)
            } finally {
                if (gen == generation) _state.update { it.copy(fetching = null) }
            }
        }
    }

    private fun RunNote.askText(): Words = words(
        when (this) {
            RunNote.Offline -> Res.string.inbox_ask_offline
            RunNote.Gone -> Res.string.inbox_ask_gone
            RunNote.Failed -> Res.string.inbox_ask_failed
        },
    )

    /** What a copy of only the report's start says, by why there's only its start. */
    private fun RunNote.copyText(): StringResource = when (this) {
        RunNote.Offline -> Res.string.inbox_copied_start_offline
        RunNote.Gone -> Res.string.inbox_copied_start_gone
        RunNote.Failed -> Res.string.inbox_copied_start_failed
    }

    /** Opens the follow page: every job, and how each reaches the Inbox now. */
    override fun chooseJobs() {
        if (gateway == null) return
        _state.update { it.copy(choosing = true, jobsLoading = it.jobs.isEmpty(), followingError = null) }
        jobReads.now()
        readFollowing()
    }

    /** Reads the follow page's jobs; false when there was no answer, so it's asked again. */
    private suspend fun readJobs(): Boolean {
        val url = gateway?.gatewayUrl ?: return true
        val gen = generation
        val jobs = cron.jobs(url)
        if (gen != generation) return true
        _state.update {
            it.copy(
                jobs = (jobs as? ApiResult.Success)?.value?.sortedBy { job -> job.displayName.lowercase() } ?: it.jobs,
                jobsLoading = false,
                // Said once, not each time it's tried again.
                message = if (jobs !is ApiResult.Success && it.jobsLoading) words(Res.string.inbox_jobs_load_failed) else it.message,
            )
        }
        return jobs is ApiResult.Success || jobs == ApiResult.SessionExpired
    }

    private fun readFollowing() {
        val gen = generation
        followJob?.cancel()
        followJob = viewModelScope.launch { readFollowing(gen) }
    }

    /**
     * Reads what this phone follows from the gateway. An answer is dropped when a save started after it was
     * asked: the save's own answer is newer.
     */
    private suspend fun readFollowing(gen: Int) {
        val savesBefore = saves
        val result = if (ready()) runCatching { api.following() } else null
        if (gen != generation || saves != savesBefore) return
        if (result == null) {
            _state.update { it.copy(followingLoaded = false, followingError = words(Res.string.inbox_following_offline)) }
            return
        }
        result.onSuccess { following ->
            _state.update { it.copy(following = following, followingLoaded = true, followingError = null) }
        }.onFailure { e ->
            _state.update { it.copy(followingLoaded = false, followingError = followingErrorText(e)) }
        }
    }

    override fun closeJobs() = _state.update { it.copy(choosing = false) }

    override fun setFollow(job: CronJob, follow: Follow) = save { it.with(job.id, follow) }

    override fun setFailures(on: Boolean) = save { it.copy(failures = on) }

    /** Every job, new ones too, to [follow]: All on (into the Inbox) or All off. */
    override fun setAll(follow: Follow) = save { it.all(follow) }

    /** Saves [change] of what the gateway has; nothing until that has been read, as a save replaces all of it. */
    private fun save(change: (Following) -> Following) {
        val s = _state.value
        val url = gateway?.gatewayUrl?.value ?: return
        if (!s.canEditFollowing) return
        val before = s.following
        val next = change(before)
        val gen = generation
        saves++
        _state.update { it.copy(following = next, saving = true) }
        saveJob = viewModelScope.launch {
            if (!ready()) {
                // Nothing was sent, so nothing changed on the gateway.
                if (gen == generation) _state.update { it.copy(following = before, saving = false, message = words(Res.string.inbox_change_offline)) }
                return@launch
            }
            val saved = runCatching { api.setFollowing(next) }
            if (gen != generation) return@launch
            saved.onSuccess { following ->
                _state.update { it.copy(following = following, followingLoaded = true, saving = false) }
                // The gateway only lists what is followed now; the runs kept from before would stay on show.
                store.prune(url, following::covers)
                older = older.filter(following::covers)
                load(quiet = true)
            }.onFailure { e ->
                // The save may have reached the gateway though its answer didn't (or was only partly applied,
                // by an old plugin): what it has now is asked again rather than guessed.
                _state.update { it.copy(message = saveErrorText(e)) }
                val reread = runCatching { api.following() }
                if (gen != generation) return@launch
                reread.onSuccess { following ->
                    _state.update { it.copy(following = following, followingLoaded = true, saving = false, followingError = null) }
                }.onFailure { again ->
                    _state.update {
                        it.copy(
                            followingLoaded = false,
                            saving = false,
                            followingError = words(Res.string.inbox_save_unknown, followingErrorText(again)),
                        )
                    }
                }
            }
        }
    }

    private fun followingErrorText(e: Throwable): Words =
        if (e is InboxPluginTooOld) words(Res.string.inbox_plugin_too_old) else e.said(Res.string.inbox_following_failed)

    /** The gateway's own words for what went wrong, else [fallback]. */
    private fun Throwable.said(fallback: StringResource): Words = message?.let(Words::Raw) ?: words(fallback)

    companion object {
        /** The plugin the Inbox needs, for the message that asks to update it. */
        const val NEEDS_PLUGIN = InboxApi.MIN_PLUGIN_VERSION
        const val PLUGIN_NOW = PushApi.PLUGIN_VERSION

        /** How long a run opened from a notification is waited for, while its push is stored. */
        const val OPEN_KEY_WAIT_MS = 10_000L

        /** How often a run of changed jobs is read for the follow page. */
        private const val JOBS_EVERY_MS = 5_000L
    }
}
