package dev.hermeskotlin.ui.bots

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.hermeskotlin.ui.inbox.Words
import dev.hermeskotlin.ui.inbox.words
import dev.hermeskotlin.ui.inbox.wordsThen
import dev.hermeskotlin.ui.resources.*
import org.jetbrains.compose.resources.getString
import dev.hermeskotlin.core.bots.Bot
import dev.hermeskotlin.core.cache.OfflineCache
import dev.hermeskotlin.core.bots.BotDetails
import dev.hermeskotlin.core.bots.BotDraft
import dev.hermeskotlin.core.bots.BotSession
import dev.hermeskotlin.core.bots.BotHealth
import dev.hermeskotlin.core.bots.BotTrouble
import dev.hermeskotlin.core.bots.displayNameFor
import dev.hermeskotlin.core.profiles.ProfilesApi
import dev.hermeskotlin.core.bots.BotChatTakenException
import dev.hermeskotlin.core.bots.BotChatUnavailableException
import dev.hermeskotlin.core.bots.BotChats
import dev.hermeskotlin.core.bots.BotsApi
import dev.hermeskotlin.core.bots.SidebarMode
import dev.hermeskotlin.core.bots.SidebarModeStore
import dev.hermeskotlin.core.bots.forRoster
import dev.hermeskotlin.core.rooms.DesktopRoom
import dev.hermeskotlin.core.rooms.parseDesktopRooms
import dev.hermeskotlin.core.chat.AttentionTracker
import dev.hermeskotlin.core.chat.ChatHost
import dev.hermeskotlin.core.chat.hasUnreadBotMessage
import dev.hermeskotlin.core.connection.ConnectionState
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.stateIn
import dev.hermeskotlin.core.cron.CronApi
import dev.hermeskotlin.core.cron.CronJob
import dev.hermeskotlin.core.connection.GatewayConnection
import dev.hermeskotlin.core.gateway.GatewayUrl
import dev.hermeskotlin.core.models.ModelOption
import dev.hermeskotlin.core.models.ModelsApi
import dev.hermeskotlin.ui.chat.ModelPickerState
import dev.hermeskotlin.ui.chat.PendingSwitch
import dev.hermeskotlin.core.network.ApiResult
import dev.hermeskotlin.core.network.errorMessage
import dev.hermeskotlin.core.rpc.RpcException
import dev.hermeskotlin.core.sessions.ActiveSessions
import dev.hermeskotlin.core.sessions.SeenStore
import dev.hermeskotlin.core.sessions.SessionMessage
import dev.hermeskotlin.core.sessions.SessionSummary
import dev.hermeskotlin.core.sessions.SessionListFilter
import dev.hermeskotlin.core.sessions.SessionsApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlin.time.Clock

data class BotsUiState(
    /** The gateway they are of; null until bound. */
    val gateway: GatewayUrl? = null,
    /** The roster in Desktop's order, hidden bots left out. */
    val bots: List<Bot> = emptyList(),
    /** Bots the user hid: still working, kept apart at the bottom. */
    val hidden: List<Bot> = emptyList(),
    /** Nothing loaded yet. */
    val loading: Boolean = true,
    /** The roster itself failed to load: the gateway's words for why, empty when it gave none. */
    val error: String? = null,
    /** The gateway doesn't serve Bot Mode's roster call (`profiles.list`). */
    val unsupported: Boolean = false,
    /** Bots whose chat has something the user hasn't seen. */
    val unread: Set<String> = emptySet(),
    /** Desktop's own group chats, from the default row's `hermes-bots-groups` mirror; read-only here. */
    val desktopRooms: List<DesktopRoom> = emptyList(),
    /** The bot whose chat is being found or started. */
    val opening: String? = null,
    /** What the last action said: why a chat didn't open, that a change didn't save. */
    val notice: Words? = null,
) {
    /** Every bot, hidden ones too, e.g. to draw whoever a message names. */
    val all: List<Bot> get() = bots + hidden
}

/**
 * The Bots side of the sidebar: the gateway's profiles as bots (`profiles.list`), opening a bot's one
 * permanent chat through [BotChats], and the roster's own actions (pin, hide, start over). The roster
 * refreshes when the gateway says a chat changed, which covers previews and activity, with a slow poll
 * for what sends no event (a bot made, renamed or restyled elsewhere). Also remembers which side of the
 * sidebar was last showing.
 */
@OptIn(ExperimentalCoroutinesApi::class, FlowPreview::class)
class BotsViewModel(
    private val api: BotsApi,
    private val chats: BotChats,
    private val connection: GatewayConnection,
    private val seenStore: SeenStore,
    private val modes: SidebarModeStore,
    private val sessions: SessionsApi,
    private val profiles: ProfilesApi,
    private val health: BotHealth,
    private val cron: CronApi,
    private val models: ModelsApi,
    private val host: ChatHost,
    attention: AttentionTracker,
    /** The chats saved on this device, which go with their bot. */
    private val cache: OfflineCache? = null,
    private val active: ActiveSessions? = null,
) : ViewModel() {

    private val _state = MutableStateFlow(BotsUiState())
    val state: StateFlow<BotsUiState> = _state.asStateFlow()

    /** Bots that can't work until something is fixed, by profile: the roster's ⚠. */
    val troubles: StateFlow<Map<String, BotTrouble>> = health.troubles

    private val routineJobs = MutableStateFlow<List<CronJob>>(emptyList())

    /** Each bot's routine whose last run went wrong, by profile: a quiet routine isn't always a healthy one. */
    val failingRoutines: StateFlow<Map<String, CronJob>> = combine(_state, routineJobs) { state, jobs ->
        failingRoutines(state.all, jobs)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_AFTER_MS), emptyMap())

    /** When the routines were last read, in epoch ms; they're read less often than the roster. */
    private var routinesReadAt = 0L
    /** A `cron.changed` event arrived while idle, so routines must refresh on returning from idle. */
    private var routinesPending = false
    private var routineReads = 0L
    private var gatewayBinding = 0L

    /** Whether the sidebar is on screen ([setVisible]); it stays composed while closed. */
    private val visible = MutableStateFlow(false)

    /** A Desktop room's copy fills the content area ([setDesktopRoomOpen]); it is read from the roster. */
    private val desktopRoomOpen = MutableStateFlow(false)

    /**
     * The bots needing the user, most pressing first: the Needs-you section. Worked out only while the
     * sidebar shows, since that asks the gateway for live statuses; hidden, the last list stands.
     */
    val needsYou: StateFlow<List<NeedsYou>> = visible.flatMapLatest { shown ->
        if (!shown) return@flatMapLatest emptyFlow()
        combine(_state, attention.waiting, troubles, routineJobs) { state, waiting, troubles, jobs ->
            needsYou(state.all, waiting, troubles, failingRoutines(state.all, jobs))
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_AFTER_MS), emptyList())

    /** Bots whose chat has a turn running on the gateway right now, by profile name. */
    val runningBots: StateFlow<Set<String>> = visible.flatMapLatest { shown ->
        if (!shown) return@flatMapLatest emptyFlow()
        combine(_state, attention.running) { state, running ->
            runningBots(state.all, running)
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_AFTER_MS), emptySet())

    private val _mode = MutableStateFlow(SidebarMode.Chats)
    val mode: StateFlow<SidebarMode> = _mode.asStateFlow()

    /** The side last picked on this gateway, which [showRemembered] goes back to after one set without remembering it. */
    private var remembered = SidebarMode.Chats

    private val _avatars = MutableStateFlow<Map<String, ByteArray>>(emptyMap())

    /** Pictures of the bots that have one, by profile name. */
    val avatars: StateFlow<Map<String, ByteArray>> = _avatars.asStateFlow()
    private val avatarsAsked = mutableSetOf<String>()

    private val gateway = MutableStateFlow<GatewayUrl?>(null)

    /** The signed-in session the bots were read in ([GatewayConnection.session]). */
    private var session = connection.session.value

    /** The list of all profiles goes by the roster ([setProfilesWanted]). */
    private val profilesWanted = MutableStateFlow(false)
    private val unreadRefreshes = Channel<GatewayUrl>(Channel.CONFLATED)

    private data class CheckedHistory(val session: BotSession, val readUpTo: Double, val unread: Boolean)

    /** Bots whose chats the gateway was asked to watch on this connection. */
    private val watched = mutableSetOf<String>()

    /** Roster reads asked for, and the one whose answer shows. */
    private var rosterReads = 0L
    private var rosterShown = 0L


    init {
        // While the roster shows, or a Desktop room's copy read from it: read it now, then on every change
        // the gateway reports, and slowly besides.
        viewModelScope.launch {
            // The Bots badge is visible on other tabs too. Keep refreshing while it shows a routine alert. The list of
            // all profiles follows which ones are hidden, which may be changed in Desktop while it shows.
            val watchRoster = combine(_mode, failingRoutines, profilesWanted) { mode, routines, profiles ->
                mode == SidebarMode.Bots || routines.isNotEmpty() || profiles
            }.distinctUntilChanged()
            val linkActive = combine(connection.state, connection.idle) { conn, idle ->
                conn is ConnectionState.Connected && !idle
            }.distinctUntilChanged()
            combine(gateway, visible, watchRoster, desktopRoomOpen, linkActive) { url, shown, watch, desktop, ready ->
                url != null && (shown && watch || desktop) && ready
            }.distinctUntilChanged().collectLatest { live ->
                while (live) {
                    refreshNow()
                    delay(POLL_MS)
                }
            }
        }
        viewModelScope.launch {
            connection.events
                .filter { it.type == "sessions.changed" && !connection.idle.value && (visible.value && _mode.value == SidebarMode.Bots || desktopRoomOpen.value) }
                .debounce(EVENT_DEBOUNCE_MS)
                .collect { if (!connection.idle.value) refreshNow() }
        }
        // History can be slow. Keep a single worker per gateway and recheck the latest roster after it catches up.
        viewModelScope.launch {
            gateway.collectLatest { url ->
                if (url == null) return@collectLatest
                val checked = mutableMapOf<String, CheckedHistory>()
                unreadRefreshes.receiveAsFlow().collect { requested ->
                    if (requested != url) return@collect
                    val bots = _state.value.all
                    checked.keys.retainAll(bots.mapTo(mutableSetOf()) { it.name })
                    bots.forEach { bot -> refreshUnread(url, bot, checked) }
                }
            }
        }
        // A bot's chat read to its end on screen: its row's activity counts as seen and its badge goes at once.
        viewModelScope.launch {
            combine(gateway, seenStore.caughtUp, _state.map { it.all }.distinctUntilChanged()) { url, caught, bots ->
                if (url == null || caught == null || caught.gateway != url) return@combine null
                val bot = bots.firstOrNull { it.name == caught.profile && it.canonicalSession?.isChat(caught.sessionId) == true }
                bot?.chatSummary()?.let { Triple(url, bot.name, it) }
            }.distinctUntilChanged().collect { found ->
                val (url, name, chat) = found ?: return@collect
                seenStore.markSeen(url, chat, name)
                _state.update { it.copy(unread = it.unread - name) }
            }
        }
        // A job changed (the launch store's jobs only; others are read on the minute): no waiting a minute.
        viewModelScope.launch {
            connection.events.filter { it.type == "cron.changed" }.debounce(EVENT_DEBOUNCE_MS).collect {
                if (connection.idle.value) {
                    routinesReadAt = 0L
                    routinesPending = true
                } else {
                    refreshRoutines()
                }
            }
        }
        // Chats name bots too (their messages to each other), so the roster is read once per connection
        // even while the Chats side shows. A new socket has to be asked to watch the bots again.
        viewModelScope.launch {
            connection.state.map { (it as? ConnectionState.Connected)?.client }
                .distinctUntilChanged()
                .collect { watched.clear() }
        }
        viewModelScope.launch {
            combine(gateway, connection.state, connection.idle) { url, conn, idle ->
                url != null && conn is ConnectionState.Connected && !idle
            }
                .distinctUntilChanged()
                .collect { ready ->
                    if (!ready) return@collect
                    if (_state.value.all.isEmpty()) refreshNow()
                    else if (routinesPending) refreshRoutines()
                }
        }
        viewModelScope.launch { connection.session.collect { startOver() } }
        // On session-authority gateways, each bot is its own profile authority: keep them in the live poll
        // so every bot on the roster shows its Running and Waiting marks even when not open.
        if (active != null) {
            viewModelScope.launch {
                _state.map { state -> state.all.mapTo(LinkedHashSet()) { it.name } }
                    .distinctUntilChanged()
                    .collect { names -> active.watchProfiles(this@BotsViewModel, names) }
            }
        }
    }

    override fun onCleared() {
        active?.unwatchProfiles(this)
        super.onCleared()
    }

    internal suspend fun sessionPage(url: GatewayUrl, bot: Bot, offset: Int) =
        sessions.list(url, offset = offset, filter = SessionListFilter.BotSessions, profile = bot.name)

    fun bind(url: GatewayUrl) {
        startOver()
        if (gateway.value == url) return
        forget()
        gateway.value = url
        _state.value = BotsUiState(gateway = url)
        viewModelScope.launch {
            remembered = modes.get(url)
            _mode.value = remembered
        }
    }

    /** Signed out, or signed in to somewhere else: whoever is next sees bots of their own, on the same gateway too. */
    private fun startOver() {
        if (session == connection.session.value) return
        session = connection.session.value
        forget()
    }

    private fun forget() {
        // Another gateway's bots are other bots, whatever their names.
        if (gateway.value != null) health.reset()
        gatewayBinding++
        gateway.value = null
        _state.value = BotsUiState()
        routineJobs.value = emptyList()
        routineReads++
        routinesReadAt = 0L
        routinesPending = false
        _avatars.value = emptyMap()
        avatarsAsked.clear()
        watched.clear()
        _modelPicker.value = ModelPickerState()
        modelsOf = null
    }

    fun setVisible(shown: Boolean) {
        visible.value = shown
    }

    /** The sidebar is on screen, left on the list of all profiles: which there are to list, and which are hidden, it has from here. */
    fun setProfilesWanted(wanted: Boolean) {
        profilesWanted.value = wanted
    }

    fun setDesktopRoomOpen(open: Boolean) {
        desktopRoomOpen.value = open
    }

    /** Shows [mode]'s side; [remember] keeps it as the gateway's pick, which a side the settings fix in place isn't. */
    fun setMode(mode: SidebarMode, remember: Boolean = true) {
        _mode.value = mode
        if (!remember) return
        remembered = mode
        val url = gateway.value ?: return
        viewModelScope.launch { modes.set(url, mode) }
    }

    /** Back to the side last picked on this gateway, e.g. when the sidebar's switch shows again. */
    fun showRemembered() {
        _mode.value = remembered
    }

    fun refresh() {
        viewModelScope.launch { refreshNow() }
    }

    fun dismissNotice() = _state.update { it.copy(notice = null) }

    fun dismissRoutineFailure(url: GatewayUrl, item: NeedsYou.Routine) {
        if (gateway.value != url || _state.value.all.none { it.name == item.bot.name }) return
        val occurrence = item.job.routineFailureOccurrence ?: return
        val jobKey = item.job.routineDismissalKey
        if (routineJobs.value.none { it.routineDismissalKey == jobKey && it.routineFailureOccurrence == occurrence }) return
        val binding = gatewayBinding
        viewModelScope.launch {
            if (gatewayBinding != binding) return@launch
            try {
                api.dismissRoutineFailure(url, item.bot.name, jobKey, occurrence)
                if (gatewayBinding != binding) return@launch
                dropRosterReadsInFlight()
                refreshNow()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (gatewayBinding == binding) {
                    _state.update { it.copy(notice = words(Res.string.bots_routine_dismiss_failed)) }
                }
            }
        }
    }

    /** Reads the routines again now, e.g. after the user fixed, paused or removed one. */
    fun refreshRoutines() {
        val url = gateway.value ?: return
        routinesReadAt = 0L
        viewModelScope.launch { readRoutines(url) }
    }

    /**
     * Finds [bot]'s chat (starting it when the bot has never had one) and hands its stored id to [onOpened],
     * with its local reading position as a fallback when the gateway has no shared watermark.
     * When that can't be done safely the row says so instead, and the user can tap again.
     */
    fun open(bot: Bot, onOpened: (storedSessionId: String, readUpTo: Double?) -> Unit) {
        if (_state.value.opening != null) return
        _state.update { it.copy(opening = bot.name, notice = null) }
        viewModelScope.launch {
            try {
                val canonical = bot.chatSummary()?.id
                val id = chats.open(bot)
                // The roster's activity times lag behind the chat, so the last look itself is passed, as for a
                // notification: the screen marks only what is newer, and nothing when nothing is. The look may
                // be kept on the stable id (the Bots list) or the live one after compression (the chat screen).
                val readUpTo = gateway.value?.let { url ->
                    listOfNotNull(canonical, id).distinct().maxOf { seenStore.lastLook(url, it, bot.name) }
                }
                onOpened(id, readUpTo)
                refreshNow()
            } catch (e: CancellationException) {
                throw e
            } catch (e: BotChatUnavailableException) {
                _state.update { it.copy(notice = e.message?.let(Words::Raw)) }
            } catch (e: Exception) {
                _state.update { it.copy(notice = wordsThen(Res.string.bots_open_failed, e.message, bot.label)) }
            } finally {
                _state.update { it.copy(opening = null) }
            }
        }
    }

    /** Asks the gateway again whether [bot] can work; a fix made elsewhere clears its ⚠. */
    fun checkAgain(bot: Bot) = health.recheck(bot.name)

    /** Keeps [bot] at the top of the roster, or lets it go back to its place. Desktop sees it too. */
    fun setPinned(bot: Bot, pinned: Boolean) = changeMeta(bot, "pinned", JsonPrimitive(pinned))

    /** Moves [bot] to the Hidden section, or back. It keeps working; Desktop hides it too. */
    fun setHidden(bot: Bot, hidden: Boolean) = changeMeta(bot, "hidden", JsonPrimitive(hidden))

    /**
     * Starts [bot]'s chat over: its Bot Chat is archived, which Hermes takes as retiring it (the history stays,
     * archived), and a new empty one is opened. The bot keeps its memory, skills and settings.
     */
    fun startFresh(bot: Bot, onOpened: (storedSessionId: String) -> Unit) {
        val url = gateway.value ?: return
        val binding = gatewayBinding
        val chat = bot.canonicalSession ?: return open(bot) { id, _ -> onOpened(id) }
        _state.update { it.copy(opening = bot.name, notice = null) }
        viewModelScope.launch {
            // The row holding the title, and the live end of its lineage when compression moved it on.
            val ids = listOfNotNull(chat.id, chat.resolvedId).distinct()
            val failed = ids.map { sessions.setArchived(url, it, archived = true, profile = bot.name) }.firstOrNull { it !is ApiResult.Success }
            if (failed == null) chats.forget(bot.name, url)
            if (gatewayBinding != binding) return@launch
            if (failed != null) {
                _state.update { it.copy(opening = null, notice = wordsThen(Res.string.bots_start_over_failed, failed.errorMessage, bot.label)) }
                return@launch
            }
            dropRosterReadsInFlight()
            _state.update { it.copy(opening = null) }
            if (api.gateway == url) open(bot.copy(canonicalSession = null)) { id, _ -> onOpened(id) }
        }
    }

    private val _busy = MutableStateFlow<Words?>(null)

    /** What the editor is waiting on ("Making Scribe…"), or null. */
    val busy: StateFlow<Words?> = _busy.asStateFlow()

    /**
     * Makes a bot from [draft] and opens its new chat, where it introduces itself. A bot whose machine has
     * no model it can use is made all the same, without the intro, and the roster says why. A Bot Chat another
     * client started in the meantime is opened instead, and isn't greeted a second time.
     */
    fun create(draft: BotDraft, onDone: () -> Unit, onOpened: (Bot, String) -> Unit) {
        if (_busy.value != null) return
        _busy.value = words(Res.string.bots_making, displayNameFor(draft.profile, draft.title))
        viewModelScope.launch {
            var done = false
            try {
                val made = api.createBot(draft)
                refreshNow()
                onDone()
                done = true
                val bot = _state.value.all.firstOrNull { it.name == made.profile } ?: Bot(name = made.profile)
                if (!made.readyToChat) {
                    _state.update { it.copy(notice = wordsThen(Res.string.bots_made_without_model, made.problem, bot.label)) }
                    return@launch
                }
                val url = api.gateway
                val stored = try {
                    api.startWithIntro(made.profile)
                } catch (_: BotChatTakenException) {
                    chats.open(bot)
                }
                chats.note(listOf(bot.copy(canonicalSession = dev.hermeskotlin.core.bots.BotSession(id = stored))), url)
                onOpened(bot, stored)
                refreshNow()
            } catch (e: CancellationException) {
                throw e
            } catch (e: BotChatUnavailableException) {
                // Made, and its chat is another client's: say it can't be opened, as a tap on the bot would.
                _state.update { it.copy(notice = e.message?.let(Words::Raw)) }
            } catch (e: Exception) {
                _state.update { it.copy(notice = wordsThen(Res.string.bots_make_failed, e.message)) }
                // The editor is closed once, even when the bot was made and only its chat failed.
                if (!done) onDone()
            } finally {
                _busy.value = null
            }
        }
    }

    private val _modelPicker = MutableStateFlow(ModelPickerState())

    /** The models a bot can be set to, for its editor's picker; a pick waiting to be confirmed is in it too. */
    val modelPicker: StateFlow<ModelPickerState> = _modelPicker.asStateFlow()

    /** Reads what [bot] can run, its profile's providers and its current model marked. */
    fun loadModels(bot: Bot) {
        // Another bot's catalog (and a pick of its waiting to be confirmed) mustn't show while this one's loads.
        if (modelsOf != bot.name) _modelPicker.value = ModelPickerState()
        modelsOf = bot.name
        val binding = gatewayBinding
        _modelPicker.update { it.copy(loading = true, error = null, saveError = null) }
        viewModelScope.launch {
            try {
                val catalog = models.options(profile = bot.name)
                if (gatewayBinding == binding && modelsOf == bot.name) _modelPicker.update { it.copy(catalog = catalog, loading = false) }
                // Prices the gateway left out follow a few seconds later; the list works without them.
                val prices = try {
                    models.missingPrices(catalog, profile = bot.name)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    null
                }
                if (prices != null && gatewayBinding == binding && modelsOf == bot.name) _modelPicker.update { it.copy(catalog = it.catalog?.withPrices(prices)) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (gatewayBinding == binding && modelsOf == bot.name) _modelPicker.update { it.copy(loading = false, error = e.message ?: getString(Res.string.bots_models_load_failed)) }
            }
        }
    }

    /** The bot [modelPicker] is for. */
    private var modelsOf: String? = null

    /**
     * Sets the model [bot] runs, for all its chats that follow its configuration. A pick the gateway wants
     * confirmed waits in [modelPicker] until [setModel] comes again with [confirmed].
     */
    fun setModel(bot: Bot, model: ModelOption, confirmed: Boolean = false, onSaved: () -> Unit = {}) {
        // One save at a time: a second pick while one is out would race it.
        if (_modelPicker.value.saving) return
        val binding = gatewayBinding
        // Said in the sheet, which covers the editor and the roster's notices alike.
        _modelPicker.update { it.copy(confirm = null, saving = true, saveError = null) }
        viewModelScope.launch {
            try {
                val warning = api.setModel(bot.name, model.id, model.provider, confirmed)
                if (gatewayBinding != binding) return@launch
                if (warning != null) {
                    _modelPicker.update { it.copy(confirm = PendingSwitch(model, warning), saving = false) }
                    return@launch
                }
                _modelPicker.update {
                    it.copy(catalog = it.catalog?.copy(currentModel = model.id, currentProvider = model.provider), saving = false)
                }
                // Its Bot Chat, if open, runs it from its next turn; until then it would still show the old one.
                host.session.value?.takeIf { bot.canonicalSession?.isChat(it.state.value.storedSessionId) == true }
                    ?.showModel(model.id, model.provider)
                // A model it can't use was the likeliest thing wrong with it.
                health.recheck(bot.name)
                refreshNow()
                if (gatewayBinding == binding) onSaved()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (gatewayBinding != binding) return@launch
                // The sheet is the chat's, which takes text: said here, in the app's language.
                val said = getString(Res.string.bots_model_change_failed, bot.label)
                val why = e.message?.trim()?.takeIf { it.isNotEmpty() }
                val text = if (why == null) said else getString(Res.string.inbox_then_detail, said, why)
                _modelPicker.update { it.copy(saving = false, saveError = text) }
            }
        }
    }

    fun dismissModelConfirm() = _modelPicker.update { it.copy(confirm = null) }

    /** The bot's SOUL and description, for its editor; null when they couldn't be read. */
    suspend fun details(bot: Bot): BotDetails? = runCatching { api.describe(bot.name) }.getOrNull()

    /**
     * Saves an edit; only what changed is sent, so an edit made on Desktop meanwhile isn't undone. A changed
     * [photo] and the look go in the order [BotsApi.editBotWithAvatar] keeps, so no client draws a picture that
     * isn't there; one the gateway doesn't keep is said, with why, and the rest is saved all the same.
     */
    fun save(bot: Bot, description: String?, soul: String?, look: Map<String, JsonElement?>, photo: PhotoEdit = PhotoEdit.Unchanged, onError: (Words) -> Unit, onDone: () -> Unit) {
        if (_busy.value != null) return
        _busy.value = words(Res.string.bots_saving)
        viewModelScope.launch {
            try {
                if (photo == PhotoEdit.Unchanged) {
                    api.editBot(bot.name, description, soul, look)
                } else {
                    val png = (photo as? PhotoEdit.Picked)?.png
                    val problem = api.editBotWithAvatar(bot.name, description, soul, look, png)
                    if (problem == null) {
                        showAvatar(bot, png)
                    } else {
                        _state.update { it.copy(notice = wordsThen(Res.string.bots_photo_save_failed, problem.message, bot.label)) }
                    }
                }
                health.recheck(bot.name)
                onDone()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                onError(wordsThen(Res.string.bots_save_failed, e.message, bot.label))
            } finally {
                _busy.value = null
                // Whatever part of a picture change went through, the next roster read shows what the gateway kept.
                if (photo != PhotoEdit.Unchanged) avatarsAsked.remove(bot.name)
                refreshNow()
            }
        }
    }

    /** Copies [bot] (configuration, skills, SOUL and memory) as a new bot with the same look. */
    fun duplicate(bot: Bot) {
        if (_busy.value != null) return
        _busy.value = words(Res.string.bots_copying, bot.label)
        _state.update { it.copy(notice = _busy.value) }
        viewModelScope.launch {
            try {
                val name = api.duplicate(bot, _state.value.all.map { it.name }.toSet())
                refreshNow()
                _state.update { it.copy(notice = words(Res.string.bots_copied, name, bot.label)) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.update { it.copy(notice = wordsThen(Res.string.bots_copy_failed, e.message, bot.label)) }
            } finally {
                _busy.value = null
            }
        }
    }

    /** Deletes [bot]'s profile for good, chats and memory included. [onDeleted] runs once it's gone. */
    fun delete(bot: Bot, onDeleted: () -> Unit) {
        val url = gateway.value ?: return
        if (_busy.value != null) return
        val binding = gatewayBinding
        _busy.value = words(Res.string.bots_deleting, bot.label)
        _state.update { it.copy(notice = _busy.value) }
        viewModelScope.launch {
            val result = profiles.delete(url, bot.name)
            if (result is ApiResult.Success) {
                chats.forget(bot.name, url)
                cache?.forgetProfile(url, bot.name)
            }
            _busy.value = null
            if (gatewayBinding != binding) return@launch
            when (result) {
                is ApiResult.Success -> {
                    dropRosterReadsInFlight()
                    _state.update { it.regroup(it.all.filterNot { b -> b.name == bot.name }).copy(notice = words(Res.string.bots_deleted, bot.label)) }
                    onDeleted()
                }
                else -> _state.update { it.copy(notice = wordsThen(Res.string.bots_delete_failed, result.errorMessage, bot.label)) }
            }
            refreshNow()
        }
    }

    private fun changeMeta(bot: Bot, key: String, value: JsonElement) {
        val binding = gatewayBinding
        fun show(value: JsonElement?, unless: (Bot) -> Boolean = { false }) = _state.update { state ->
            state.regroup(state.all.map { if (it.name == bot.name && !unless(it)) it.withMeta(key, value) else it })
        }
        // Shown at once; the next roster read brings the gateway's version.
        dropRosterReadsInFlight()
        show(value)
        viewModelScope.launch {
            try {
                api.updateMeta(bot.name, mapOf(key to value))
                // A read asked while the write was on its way has the roster from before it.
                dropRosterReadsInFlight()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (gatewayBinding != binding) return@launch
                // Back as it was: with the gateway out of reach no read would bring that.
                show(bot.metaBlock[key], unless = { it.metaBlock[key] != value })
                _state.update { it.copy(notice = wordsThen(Res.string.bots_change_failed, e.message, bot.label)) }
            }
            refreshNow()
        }
    }

    private suspend fun refreshNow() {
        val url = gateway.value ?: return
        val read = ++rosterReads
        try {
            if (api.gateway != url) return
            val roster = api.roster()
            if (gateway.value != url || api.gateway != url) return
            // Reads overlap (the poll, an event, an action's own read) and can finish out of order: one asked
            // before the roster now shown is older than it, e.g. from before a bot was removed. It's dropped
            // whole, so it can't mark a forgotten chat as known again either.
            if (read < rosterShown) return
            rosterShown = read
            chats.note(roster.bots, url)
            if (gateway.value != url) return
            if (read < rosterShown) return
            val ordered = roster.bots.forRoster()
            val chatIds = ordered.associate { it.name to it.canonicalSession?.id }
            // Desktop's rooms ride the roster's default row, so they refresh without a call of their own.
            val desktopRooms = parseDesktopRooms(roster.bots.firstOrNull { it.isDefault || it.name == Bot.DEFAULT }?.uiMeta)
            _state.update { state ->
                val unread = state.all.filter { bot ->
                    bot.name in state.unread && bot.canonicalSession?.id?.let { it == chatIds[bot.name] } == true
                }.mapTo(mutableSetOf()) { it.name }
                state.regroup(ordered).copy(loading = false, error = null, unsupported = false, unread = unread, desktopRooms = desktopRooms)
            }
            loadAvatars(ordered)
            watch(ordered)
            unreadRefreshes.trySend(url)
            health.checkOnce(ordered.map { it.name })
            readRoutines(url)
        } catch (e: CancellationException) {
            throw e
        } catch (e: RpcException) {
            // An older read that fails, or one from the gateway before a switch, says nothing about the roster on screen.
            if (read < rosterShown || gateway.value != url) return
            val unsupported = UNKNOWN_METHOD.containsMatchIn(e.message)
            _state.update { it.copy(loading = false, unsupported = unsupported, error = e.message.takeUnless { unsupported }) }
        } catch (e: Exception) {
            if (read < rosterShown || gateway.value != url) return
            _state.update { it.copy(loading = false, error = e.message.orEmpty()) }
        }
    }

    /** The roster just changed here (a delete, an edit): a read asked before it would undo it on screen. */
    private fun dropRosterReadsInFlight() {
        rosterShown = rosterReads + 1
    }

    /** Finds each bot's failing routine, at most once a minute; a failed read keeps what was known. */
    private suspend fun readRoutines(url: GatewayUrl) {
        val now = Clock.System.now().toEpochMilliseconds()
        if (now - routinesReadAt < ROUTINES_EVERY_MS) return
        routinesReadAt = now
        routinesPending = false
        val read = ++routineReads
        val jobs = (cron.jobs(url) as? ApiResult.Success)?.value ?: return
        if (gateway.value == url && read == routineReads) routineJobs.value = jobs
    }

    private fun BotsUiState.regroup(ordered: List<Bot>): BotsUiState {
        val (hidden, shown) = ordered.partition { it.meta.hidden }
        return copy(bots = shown, hidden = hidden)
    }

    private fun watch(bots: List<Bot>) {
        bots.filter { watched.add(it.name) }.forEach { bot ->
            viewModelScope.launch { runCatching { api.watch(bot.name) }.onFailure { watched.remove(bot.name) } }
        }
    }

    /** Local fallback read state follows both the stable id and the resolved transcript after compression. */
    private suspend fun refreshUnread(url: GatewayUrl, bot: Bot, checked: MutableMap<String, CheckedHistory>) {
        val session = bot.canonicalSession ?: return
        val chat = bot.chatSummary() ?: return
        val tip = session.openId ?: return
        try {
            val seen = seenStore.seen(url, bot.name).first()
            val looked = maxOf(seen.lastLook(chat.id), seen.lastLook(tip))
            val mayBeUnread = session.messageCount != 0 && seen.isUnread(chat, resolvedId = tip)
            // A history that can't be read keeps the badge; before one was read here, the activity answers. That
            // guess isn't kept as read, so the next refresh asks the history again.
            var guessed = false
            val unread = if (mayBeUnread) {
                checked[bot.name]?.takeIf { it.session == session && it.readUpTo == looked }?.unread
                    ?: hasUnreadBotHistory(url, bot.name, tip, looked) {
                        true.takeUnless { checked[bot.name]?.session?.id == session.id }?.also { guessed = true }
                    }
                    ?: return
            } else false

            val latest = seenStore.seen(url, bot.name).first()
            if (maxOf(latest.lastLook(chat.id), latest.lastLook(tip)) != looked || gateway.value != url) return
            _state.update { state ->
                if (state.all.none { it.name == bot.name && it.canonicalSession == session }) return@update state
                state.copy(unread = if (unread) state.unread + bot.name else state.unread - bot.name)
            }
            if (mayBeUnread && !guessed) checked[bot.name] = CheckedHistory(session, looked, unread)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // A failed history or local read leaves this badge as it was. The next refresh can retry it.
        }
    }

    // Roster activity also advances on tool calls. Check the underlying history, including when
    // many silent steps came in after the last readable message.
    private suspend fun hasUnreadBotHistory(
        url: GatewayUrl,
        profile: String,
        tip: String,
        looked: Double,
        /** The answer when a page can't be read. */
        whenUnreadable: () -> Boolean?,
    ): Boolean? {
        val pageSize = 100
        var offset = 0
        var previous: List<SessionMessage>? = null
        repeat(UNREAD_HISTORY_PAGE_LIMIT) {
            if (gateway.value != url) return null
            val result = sessions.messages(url, tip, limit = pageSize, profile = profile, offset = offset, inlineImages = false)
            val rows = (result as? ApiResult.Success)?.value?.messages ?: return whenUnreadable()
            val firstId = rows.firstOrNull()?.id
            if ((firstId != null && firstId == previous?.firstOrNull()?.id) || rows == previous) return null
            if (rows.hasUnreadBotMessage(looked)) return true
            // Pages go back in time: one that reaches the last look has nothing newer behind it.
            if (rows.size < pageSize || rows.any { it.timestamp?.let { at -> at <= looked } == true }) return false
            previous = rows
            offset += rows.size
        }
        // A very long run of steps since the last look: older pages may still hold a reply, so it isn't known.
        return null
    }

    /** Shows [bot]'s new picture (null: its shape) at once, without waiting for the roster. */
    private fun showAvatar(bot: Bot, png: ByteArray?) {
        _avatars.update { if (png == null) it - bot.name else it + (bot.name to png) }
    }

    private fun loadAvatars(bots: List<Bot>) {
        val wanted = bots.filter { it.hasAvatar && avatarsAsked.add(it.name) }
        // A picture taken away on another client: draw the shape again.
        _avatars.update { current -> current.filterKeys { name -> bots.any { it.name == name && it.hasAvatar } } }
        wanted.forEach { bot ->
            viewModelScope.launch {
                val bytes = runCatching { api.avatar(bot.name) }.getOrNull()
                if (bytes == null) avatarsAsked.remove(bot.name) else _avatars.update { it + (bot.name to bytes) }
            }
        }
    }

    private fun Bot.chatSummary(): SessionSummary? {
        val chat = canonicalSession ?: return null
        val id = chat.id ?: return null
        return SessionSummary(id = id, lastActive = chat.lastActive, startedAt = chat.startedAt)
    }

    private fun Bot.withMeta(key: String, value: JsonElement?): Bot {
        val block = kotlinx.serialization.json.JsonObject(if (value == null) metaBlock - key else metaBlock + (key to value))
        return copy(uiMeta = kotlinx.serialization.json.JsonObject((uiMeta ?: emptyMap<String, JsonElement>()) + (dev.hermeskotlin.core.bots.BotMeta.KEY to block)))
    }

    /** Seconds on the gateway's clock, near enough for "working in the last two minutes". */
    fun nowSeconds(): Double = Clock.System.now().toEpochMilliseconds() / 1000.0

    private companion object {
        /** The roster's fallback read, for changes that send no event; chat activity arrives as events. */
        const val POLL_MS = 30_000L
        const val EVENT_DEBOUNCE_MS = 400L
        const val UNREAD_HISTORY_PAGE_LIMIT = 5
        const val ROUTINES_EVERY_MS = 60_000L

        /** Brief gaps (a screen rotating) keep the inbox collected; collecting it asks the gateway for live statuses. */
        const val STOP_AFTER_MS = 5_000L
        val UNKNOWN_METHOD = Regex("method not found|unknown method|no handler", RegexOption.IGNORE_CASE)
    }
}
