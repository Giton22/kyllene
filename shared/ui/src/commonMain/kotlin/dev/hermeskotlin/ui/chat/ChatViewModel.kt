package dev.hermeskotlin.ui.chat

import dev.hermeskotlin.core.chat.ChatFilesHistory
import dev.hermeskotlin.core.chat.ReplyReaction
import dev.hermeskotlin.core.voice.ReadAloudVoices
import dev.hermeskotlin.core.voice.InMemoryReadAloudVoices
import androidx.compose.foundation.text.input.TextFieldState
import dev.hermeskotlin.designsystem.components.stripBidiIsolates
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.hermeskotlin.core.chat.BackgroundProcess
import dev.hermeskotlin.core.chat.Checkpoint
import dev.hermeskotlin.core.chat.ChatHost
import dev.hermeskotlin.core.chat.ChatMessage
import dev.hermeskotlin.core.chat.SubagentTranscriptRead
import dev.hermeskotlin.core.chat.ChatSession
import dev.hermeskotlin.core.chat.runningReplyThread
import dev.hermeskotlin.core.threads.ChatThread
import dev.hermeskotlin.core.threads.ThreadsRepository
import dev.hermeskotlin.core.bots.BotsApi
import dev.hermeskotlin.core.chat.ChatState
import dev.hermeskotlin.core.chat.ComposeDraft
import dev.hermeskotlin.core.chat.ControlAction
import dev.hermeskotlin.core.chat.DraftStart
import dev.hermeskotlin.core.chat.DraftStore
import dev.hermeskotlin.core.chat.ConnectionRequest
import dev.hermeskotlin.core.chat.InputRequest
import dev.hermeskotlin.core.chat.SessionControl
import dev.hermeskotlin.core.chat.TodoList
import dev.hermeskotlin.core.chat.LastChat
import dev.hermeskotlin.core.chat.LastChatStore
import dev.hermeskotlin.core.connection.ConnectionState
import dev.hermeskotlin.core.connection.GatewayConnection
import dev.hermeskotlin.core.gateway.GatewayUrl
import dev.hermeskotlin.core.gateway.SavedGateway
import dev.hermeskotlin.core.media.GatewayFile
import dev.hermeskotlin.core.media.LinkPreview
import dev.hermeskotlin.core.media.LinkPreviews
import dev.hermeskotlin.core.media.MediaApi
import dev.hermeskotlin.core.network.ApiResult
import dev.hermeskotlin.core.models.ModelCatalog
import dev.hermeskotlin.core.models.ModelOption
import dev.hermeskotlin.core.models.ModelsApi
import dev.hermeskotlin.core.chat.ModelSwitch
import dev.hermeskotlin.core.chat.OutgoingAttachment
import dev.hermeskotlin.core.chat.SendOutcome
import dev.hermeskotlin.core.chat.QueuedEditOutcome
import dev.hermeskotlin.core.chat.canEdit
import dev.hermeskotlin.core.chat.canEditQueued
import dev.hermeskotlin.core.chat.promptNow
import dev.hermeskotlin.core.chat.regenerateTarget
import dev.hermeskotlin.core.network.errorMessage
import dev.hermeskotlin.core.plugins.NextPromptApi
import dev.hermeskotlin.core.profiles.ProfilesApi
import dev.hermeskotlin.core.sessions.CaughtUp
import dev.hermeskotlin.core.sessions.SeenStore
import dev.hermeskotlin.core.sessions.SessionsApi
import dev.hermeskotlin.core.settings.SettingsStore
import dev.hermeskotlin.core.settings.AppSettings
import dev.hermeskotlin.core.settings.RunningSend
import dev.hermeskotlin.core.settings.ThemeMode
import dev.hermeskotlin.core.pet.PetApi
import dev.hermeskotlin.core.rpc.JsonRpcClient
import dev.hermeskotlin.core.journey.JourneyApi
import dev.hermeskotlin.ui.pet.PetController
import dev.hermeskotlin.ui.journey.JourneyController
import dev.hermeskotlin.core.voice.AudioApi
import dev.hermeskotlin.core.voice.LiveCalls
import dev.hermeskotlin.core.voice.ReadAloudKeepAlive
import dev.hermeskotlin.core.voice.VoiceKeepAlive
import dev.hermeskotlin.core.voice.SpeechPlayer
import dev.hermeskotlin.core.voice.SpeechStreams
import dev.hermeskotlin.core.voice.VoiceRecorder
import dev.hermeskotlin.core.voice.DeviceDictation
import dev.hermeskotlin.core.voice.DeviceLock
import dev.hermeskotlin.ui.voice.VoiceController
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import dev.hermeskotlin.core.slash.SlashApi
import dev.hermeskotlin.core.slash.SlashCatalog
import dev.hermeskotlin.core.slash.SlashCommand
import dev.hermeskotlin.core.slash.SlashKind
import dev.hermeskotlin.core.slash.SlashRoute
import dev.hermeskotlin.core.slash.SlashSuggestion
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.receiveAsFlow
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.runningReduce
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.transformLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import dev.hermeskotlin.ui.resources.*
import org.jetbrains.compose.resources.getString

/** The model sheet: the catalog once loaded, and a pricey pick waiting for a yes. */
data class ModelPickerState(
    val catalog: ModelCatalog? = null,
    val loading: Boolean = false,
    val error: String? = null,
    val confirm: PendingSwitch? = null,
    /** A pick being saved where it takes a while (a bot's own model), and why the last one wasn't. */
    val saving: Boolean = false,
    val saveError: String? = null,
)

data class PendingSwitch(val model: ModelOption, val message: String)

/** Something a slash command asks of the screen around the chat. */
sealed interface ChatRequest {
    data object NewChat : ChatRequest
    data object PickModel : ChatRequest
    data object BrowseSessions : ChatRequest
    data class OpenChat(val storedSessionId: String, val title: String?) : ChatRequest
    data object OpenPets : ChatRequest
    data object OpenJourney : ChatRequest
    data object OpenUsage : ChatRequest
    data object OpenProcesses : ChatRequest
    data object OpenCheckpoints : ChatRequest
    data object OpenControl : ChatRequest

    /** `/voice`: the screen asks for the microphone, then starts a voice chat. */
    data object StartVoice : ChatRequest

    /** The default-call shortcut uses a connection cue while GPT-Live answers. */
    data object StartCall : ChatRequest

    /** The voice shortcut: the screen asks for the microphone, then dictates into the composer. */
    data object StartDictation : ChatRequest

    /** A chat opened to type in: the composer takes the keyboard. */
    data object FocusComposer : ChatRequest

    /** [profile] null is the gateway's launch profile. */
    data class SwitchProfile(val profile: String?) : ChatRequest
}

/**
 * Identifies what the chat screen shows: a stored session, or a new chat (`storedSessionId == null`),
 * in [profile] (null: the gateway's launch profile). With [bot] it is that bot's permanent chat. A new
 * chat opened from outside (share sheet, shortcut) brings its [draft]. A new chat started in a project
 * runs in that project's folder, [cwd]. [readUpTo] is how far the user had read the chat when they opened
 * it (epoch seconds), so the messages since can be marked as new; null when there was nothing new.
 * [preferLocalRead] lets ordinary desktop bot openings use an unconfirmed local gateway-clock read when
 * the shared positive watermark lags behind it, without changing chat identity.
 */
data class ChatTarget(
    val gateway: SavedGateway,
    val storedSessionId: String?,
    val title: String?,
    val nonce: Long = 0,
    val profile: String? = null,
    val bot: BotIdentity? = null,
    val draft: ComposeDraft? = null,
    val cwd: String? = null,
    val readUpTo: Double? = null,
    val preferLocalRead: Boolean = false,
) {
    /** The chat itself, ignoring how this opening wants to place the "New messages" line. */
    internal fun sameChatIdentity(): ChatTarget = copy(readUpTo = null, preferLocalRead = false)

    /**
     * The profile whose last chat this is, which the next launch reads: a bot's chat counts where the Chats
     * list was, the launch profile (null) included, not under the bot's own profile.
     */
    val rememberedIn: String? get() = if (bot != null) bot.chatsProfile else profile
}

/**
 * The bot whose permanent chat is open: its profile and the name it goes by. [chatsProfile] is the profile
 * the Chats list was on when it opened, where the app remembers to come back to this chat.
 */
data class BotIdentity(val name: String, val label: String, val chatsProfile: String? = null)

/** A transcript and its file callbacks travel together while the selected route changes. */
internal data class ChatTranscript(
    val state: ChatState = ChatState(),
    val widgetFiles: WidgetFiles? = null,
    val owner: ChatTarget? = null,
    val session: ChatSession? = null,
)

/** [visit] goes up when the open chat is opened again at another position; the first answer for a chat is visit 0. */
internal data class ChatReadPosition(val target: ChatTarget, val readUpTo: Double?, val visit: Int = 0)

/**
 * Where the reader was in the open chat's list when it last left the screen: the screen rebuilt (on waking the phone
 * or turning it), or the list was swapped for a spinner for a moment. The list comes back there, not to its end or
 * the "New messages" line as on opening the chat.
 */
internal data class TranscriptViewport(
    val conversationKey: Any?,
    /** The message at the top of the list, by key, and how far it's scrolled past. */
    val firstKey: String?,
    val firstOffset: Int,
    val pinned: Boolean,
    /** The read position and saved copy the opening below was worked out for; it holds for those only. */
    val readUpTo: Double?,
    val savedCopy: Boolean,
    val readerNavigated: Boolean,
    val unreadSettled: Boolean,
    val positioned: Boolean,
    val unreadFrom: String?,
    val unreadPagesLoaded: Int,
    val previews: MutableMap<String, ReplyPreviews> = mutableMapOf(),
    val visit: Any? = readUpTo,
)

/**
 * Shows the [ChatSession] the app-wide [ChatHost] has open; opening another target replaces it.
 * Remembers the open chat in [LastChatStore] so the next launch returns to it: a stored session once
 * it has messages, or nothing while a new chat is still empty. Each chat keeps its own unsent text in
 * [DraftStore] and its picked files in memory, so switching chats loses neither.
 */
@OptIn(ExperimentalCoroutinesApi::class, FlowPreview::class)
class ChatViewModel(
    private val connection: GatewayConnection,
    private val host: ChatHost,
    private val lastChats: LastChatStore,
    private val drafts: DraftStore,
    private val models: ModelsApi,
    private val media: MediaApi,
    private val slashApi: SlashApi,
    private val sessions: SessionsApi,
    private val profiles: ProfilesApi,
    private val settings: SettingsStore,
    petApi: PetApi,
    journeyApi: JourneyApi,
    audioApi: AudioApi,
    recorder: VoiceRecorder,
    player: SpeechPlayer,
    private val appScope: CoroutineScope,
    private val bots: BotsApi,
    liveCalls: LiveCalls,
    voiceKeepAlive: VoiceKeepAlive,
    deviceDictation: DeviceDictation,
    speechStreams: SpeechStreams,
    /** Where the user last looked in each chat, so a chat reopened from a notification starts at its new messages. */
    private val seen: SeenStore? = null,
    /** The threads, so `/new` in a thread's chat starts the thread fresh instead of leaving it. */
    private val threads: ThreadsRepository? = null,
    private val linkPreviews: LinkPreviews? = null,
    /** Where the voice of replies read aloud is kept; in memory without one. */
    readAloudVoices: ReadAloudVoices? = null,
    /** An approval is only taken by voice while the phone is unlocked. */
    deviceLock: DeviceLock = DeviceLock.None,
    /** The Next Prompt plugin's suggestions; none without it. */
    nextPromptApi: NextPromptApi? = null,
    /** Keeps Read aloud going with the screen off; without it, leaving the app stops the reading. */
    readAloudKeepAlive: ReadAloudKeepAlive? = null,
) : ViewModel(), ChatActions {

    /** Dictation, voice chat and Read aloud for the open chat. */
    val voice = VoiceController(
        audioApi, recorder, player, viewModelScope, appScope, voiceKeepAlive, deviceDictation,
        speechStreams = speechStreams,
        deviceLock = deviceLock,
        liveCalls = liveCalls,
        readAloudVoices = readAloudVoices ?: InMemoryReadAloudVoices(),
        readAloudKeepAlive = readAloudKeepAlive,
    )

    /** The profile's pet and its gallery. */
    val pets = PetController(petApi, viewModelScope)

    /** What the profile's agent has learned (`/journey`). */
    val journey = JourneyController(journeyApi, viewModelScope)

    /** Tokens and cost of the open chat. */
    val usage = UsageController(sessions, viewModelScope)

    /** Background processes the agent started in the open chat. */
    val processes = ProcessesController(viewModelScope, connection.idle)

    /** The folder snapshots Hermes took before the agent changed files in the open chat. */
    val checkpoints = CheckpointsController(viewModelScope)

    /** Runs goal, loop and heartbeat actions for the open chat's panel. */
    val control = SessionControlController(viewModelScope)

    /** The message the gateway's Next Prompt plugin expects next in the open chat. */
    val nextPrompt = NextPromptController(nextPromptApi, viewModelScope)

    override val composer = TextFieldState()
    val connectionState: StateFlow<ConnectionState> = connection.state
    val connectionIdle: StateFlow<Boolean> = connection.idle

    override val runningSend: StateFlow<RunningSend> = settings.settings
        .map { it?.runningSend ?: RunningSend.Steer }
        .stateIn(viewModelScope, SharingStarted.Eagerly, settings.settings.value?.runningSend ?: RunningSend.Steer)

    private var target: ChatTarget? = null
    private val _readPosition = MutableStateFlow<ChatReadPosition?>(null)
    internal val readPosition: StateFlow<ChatReadPosition?> = _readPosition.asStateFlow()
    /** Where the reader was in the open chat's list when it last left the screen; outlives the screen being rebuilt. */
    private var viewport: TranscriptViewport? = null

    /**
     * Where the reader was in [target]'s list, by its list's [key]. Not for the same chat reopened at a new read position
     * (from a notification), which opens at its "New messages" line: the screen asks before [open] has run.
     */
    internal fun viewportFor(key: Any?, target: ChatTarget): TranscriptViewport? =
        viewport?.takeIf { it.conversationKey == key && !reopensAtNewPosition(target) }

    private fun reopensAtNewPosition(target: ChatTarget) = target.readUpTo != null && target.readUpTo != this.target?.readUpTo

    internal fun saveViewport(value: TranscriptViewport) {
        viewport = value
    }

    private var readPositionJob: Job? = null
    private var readTail: Triple<String, String, Double>? = null

    /** Whether reaching the latest message should also mark the chat read on the gateway. */
    private var readTracked = false

    /** The open chat's position has been read for this opening, so [readTracked] is known. */
    private var readResolved = false

    private fun resolveReadPosition(owner: ChatTarget) {
        readPositionJob?.cancel()
        // The same chat reopened (a notification for it) keeps its transcript on screen while the new position is read.
        if (_readPosition.value?.target?.sameChatIdentity() != owner.sameChatIdentity()) _readPosition.value = null
        readTail = null
        readTracked = false
        // The kept position may be for this very target (reopened after signing in again); reads wait for the new one.
        readResolved = false
        releaseCaughtUp()
        readPositionJob = viewModelScope.launch {
            val id = owner.storedSessionId
            // No position from the list (or the notification) means it found nothing new: the chat opens at its end.
            val fallback = owner.readUpTo
            // Off the gateway the answer can't come; the saved copy shows at once rather than after the wait.
            val reachable = connectionState.value.let { it !is ConnectionState.Reconnecting && it !is ConnectionState.SessionExpired && it !is ConnectionState.Failed }
            val answer = if (id != null && reachable) {
                withTimeoutOrNull(READ_POSITION_WAIT_MS) { sessions.totals(owner.gateway.gatewayUrl, id, owner.profile) as? ApiResult.Success }
            } else null
            val shared = answer?.value?.lastReadAt?.takeIf { it.isFinite() && it >= 0 }
            // On a desktop bot opening, a positive watermark can lag a read this client already recorded when the
            // shared write failed or was interrupted. Zero is an explicit mark-unread. Only use an unconfirmed
            // gateway-clock read for this exact stored chat (never carry read state across session IDs).
            val position = if (owner.preferLocalRead && id != null && shared != null && shared > 0) {
                val local = seen?.seen(owner.gateway.gatewayUrl, owner.profile)?.first()
                val unconfirmed = local?.unconfirmedRead?.get(id)?.takeUnless { id in local.markedUnread }
                if (unconfirmed != null && shared >= unconfirmed) {
                    seen.confirmRead(owner.gateway.gatewayUrl, id, upTo = shared, profile = owner.profile)
                }
                maxOf(shared, unconfirmed ?: shared)
            } else shared?.takeIf { it > 0 } ?: fallback
            if (target != owner) return@launch
            // Keep the best-effort write when the lookup failed. External chats only use existing tracking.
            readTracked = answer == null || shared != null || answer.value.canStartReadTracking
            readResolved = true
            val before = _readPosition.value
            val visit = if (before == null) 0 else if (before.readUpTo == position) before.visit else before.visit + 1
            _readPosition.value = ChatReadPosition(owner, position, visit)
        }
    }

    /** Called only once the initial placement has finished and the latest messages are visible. */
    fun readLatest(owner: ChatTarget, rendered: ChatState) {
        val connected = connectionState.value
        if (target != owner || !shown.value || connected !is ConnectionState.Connected) return
        if (!readResolved || _readPosition.value?.target != owner) return
        val state = session.value?.state?.value ?: return
        val id = rendered.storedSessionId?.takeIf { it == state.storedSessionId } ?: return
        if (rendered.messages != state.messages) return
        if (!state.historyLoaded || !state.historyRead || state.running) return
        val tail = endOf(state) ?: return
        val storedReadAt = storedEndOf(state)
        val caughtUp = CaughtUp(owner.gateway.gatewayUrl, owner.profile, id)
        // Back on a chat already read to this end (the screen shown again): still caught up, nothing to send.
        if (readTail == tail) return holdCaughtUp(caughtUp)
        readTail = tail
        val tracked = readTracked
        viewModelScope.launch {
            seen?.markLooked(owner.gateway.gatewayUrl, id, tail.third, owner.profile)
            if (tracked && storedReadAt != null) {
                seen?.recordUnconfirmedRead(owner.gateway.gatewayUrl, id, storedReadAt, owner.profile)
            }
            var aborted = false
            // Read-now would clear a newer turn too. Check again after local storage and the gateway snapshot.
            fun stillAtEnd(): Boolean {
                // A share joins the same opening. Reopening the chat replaces this marker.
                if (readTail !== tail) {
                    aborted = true
                    return false
                }
                if (shown.value && connectionState.value === connected &&
                    session.value?.state?.value?.takeIf { !it.running }?.let(::endOf) == tail) return true
                readTail = null
                aborted = true
                return false
            }
            if (!stillAtEnd()) return@launch
            holdCaughtUp(caughtUp)
            if (tracked) {
                val result = sessions.setUnread(owner.gateway.gatewayUrl, id, unread = false, profile = owner.profile, stillCurrent = ::stillAtEnd)
                if (result is ApiResult.Success && !aborted && storedReadAt != null) {
                    seen?.confirmRead(owner.gateway.gatewayUrl, id, upTo = storedReadAt, profile = owner.profile)
                }
            }
        }
    }

    /** The chat's end: its stored id, last message and newest timestamp (the machinery's rows count too). */
    private fun endOf(state: ChatState): Triple<String, String, Double>? {
        val id = state.storedSessionId ?: return null
        val newest = state.messages.mapNotNull { it.sentAt ?: (it as? ChatMessage.Event)?.timestamp }.maxOrNull() ?: return null
        return Triple(id, state.messages.last().key, newest)
    }

    /** Newest gateway-clock timestamp from stored transcript rows (excludes local-clock live messages). */
    private fun storedEndOf(state: ChatState): Double? = state.messages
        .filter { it.hasGatewayTimestamp() }
        .mapNotNull { it.sentAt ?: (it as? ChatMessage.Event)?.timestamp }
        .maxOrNull()

    private fun ChatMessage.hasGatewayTimestamp(): Boolean =
        key.startsWith("row-") || (key.startsWith("h") && key.getOrNull(1)?.isDigit() == true)

    /** What this view model last told the [SeenStore] is caught up; another window's chat is left alone. */
    private var heldCaughtUp: CaughtUp? = null

    private fun holdCaughtUp(chat: CaughtUp) {
        heldCaughtUp = chat
        seen?.setCaughtUp(chat)
    }

    private fun releaseCaughtUp() {
        val held = heldCaughtUp ?: return
        heldCaughtUp = null
        if (seen?.caughtUp?.value == held) seen.setCaughtUp(null)
    }

    /** A chat window closed is no longer being read. */
    override fun onCleared() {
        releaseCaughtUp()
        // Closing a chat window cancels the debounced save along with the view model.
        draftOf?.let { open ->
            val chat = draftChat(open)
            val text = if (_editing.value != null) typedBeforeEdit else composer.text.toString()
            appScope.launch { saveDraft(open, chat, text) }
        }
        super.onCleared()
    }

    private val session = MutableStateFlow<ChatSession?>(null)
    private val widgetSession = MutableStateFlow<Pair<ChatSession, ChatTarget>?>(null)
    private var widgetCache: Pair<ChatSession, WidgetPreviewCache>? = null

    /** An external return uses the target actually bound to this source, including its draft and bot identity. */
    fun targetFor(source: ChatSession): ChatTarget? = target.takeIf { session.value === source }

    init {
        // Caught up only while the end that was read is still the end: a turn starting or a message coming in lets go.
        viewModelScope.launch {
            session.flatMapLatest { it?.state ?: flowOf(null) }.collect { state ->
                if (state == null || state.running || endOf(state) != readTail) releaseCaughtUp()
            }
        }
        // Off the gateway the chat hears of no new turns, while the lists may read them on reconnecting first.
        viewModelScope.launch { connectionState.collect { if (it !is ConnectionState.Connected) releaseCaughtUp() } }
        // A chat opened under the checkpoints sheet shows its own checkpoints, not the last chat's.
        viewModelScope.launch { session.collect { checkpoints.follow(it) } }
        viewModelScope.launch { session.collect { control.follow(it) } }
        viewModelScope.launch {
            val enabled = settings.settings.map { it?.suggestedReplies ?: true }
            widgetSession
                .map { bound -> bound?.let { (chat, owner) -> Triple(chat, owner.gateway.gatewayUrl, owner.profile) } }
                .distinctUntilChanged()
                .collect { bound -> nextPrompt.follow(bound?.second, bound?.third, bound?.first?.state, enabled) }
        }
    }

    internal val gatewayScreenOwner = host.session
    internal val chatOwnerVersion = host.ownerVersion

    internal val transcript: StateFlow<ChatTranscript> = widgetSession
        .flatMapLatest { bound ->
            if (bound == null) {
                widgetCache = null
                flowOf(ChatTranscript())
            } else {
                val (chat, owner) = bound
                // The same open session can be rebound under a new title. A different session starts an empty cache.
                val cache = widgetCache?.takeIf { it.first === chat }?.second
                    ?: WidgetPreviewCache().also { widgetCache = chat to it }
                val files = WidgetFiles(owner.gateway.gatewayUrl to owner.profile, { previewFile(it, owner) }, { downloadFile(it, owner) }, cache)
                chat.state.map { ChatTranscript(it, files, owner, chat) }
            }
        }
        .stateIn(viewModelScope, SharingStarted.Eagerly, ChatTranscript())

    val state: StateFlow<ChatState> = session
        .flatMapLatest { it?.state ?: flowOf(ChatState()) }
        .stateIn(viewModelScope, SharingStarted.Eagerly, ChatState())

    private val _picker = MutableStateFlow(ModelPickerState())
    private var loadJob: Job? = null
    val picker: StateFlow<ModelPickerState> = _picker.asStateFlow()

    // Up here, before the observers below: on a connection that is already up they run at once.

    /** The catalogs read over [modelsReadOver], by gateway and profile, with no chat's model marked. */
    private val modelsRead = mutableMapOf<Pair<GatewayUrl, String?>, ModelCatalog>()

    /** The connection [modelsRead] came over: a new one, perhaps to an updated gateway, starts over. */
    private var modelsReadOver: JsonRpcClient? = null

    /** What [loadJob] reads the catalog of. */
    private var modelsLoading: Pair<GatewayUrl, String?>? = null

    /** The picker's catalog was read for an earlier chat, or over an earlier connection. */
    private var modelsKept = false

    /** The connection the picker's catalog was asked for over, or found to be good for. */
    private var pickerReadOver: JsonRpcClient? = null

    /** The connection the default model in the picker's catalog came over. */
    private var defaultReadOver: JsonRpcClient? = null

    private val _attachments = MutableStateFlow<List<OutgoingAttachment>>(emptyList())

    /** Files waiting in the composer for the next send. */
    val attachments: StateFlow<List<OutgoingAttachment>> = _attachments.asStateFlow()

    private var imagePasteScope: CoroutineScope? = null

    /** Files picked in chats that aren't open, by [trayKey]; they live as long as the app does. */
    private val trays = mutableMapOf<String, List<OutgoingAttachment>>()

    private val _comments = MutableStateFlow<List<PendingComment>>(emptyList())

    /** Comments on parts of the chat, waiting in the composer for the next send. */
    val comments: StateFlow<List<PendingComment>> = _comments.asStateFlow()

    /** Comments left in chats that aren't open, by [trayKey], like [trays]. */
    private val commentTrays = mutableMapOf<String, List<PendingComment>>()
    private var lastCommentId = 0L

    /** The chat whose draft the composer holds; null while it's being restored, so nothing is saved over it. */
    private var draftOf: ChatTarget? = null

    private val _attachmentError = MutableStateFlow<ComposerNotice?>(null)
    val attachmentError: StateFlow<ComposerNotice?> = _attachmentError.asStateFlow()

    private val _editing = MutableStateFlow<String?>(null)

    /** The prompt being edited in the composer; the next send replaces it and everything after it. */
    val editing: StateFlow<String?> = _editing.asStateFlow()

    private val _editingQueued = MutableStateFlow(false)

    /**
     * The prompt [editing] is one still queued behind the running turn: the next send changes its text where it
     * waits (`prompt.replace_queued`), and cuts nothing, so it can go while the turn runs.
     */
    val editingQueued: StateFlow<Boolean> = _editingQueued.asStateFlow()

    /** What the composer held when the edit started, given back when it ends. */
    private var typedBeforeEdit = ""

    /** The stored row of the prompt being edited, which outlasts its key. */
    private var editingRowId: Long? = null

    private val _requests = Channel<ChatRequest>(Channel.BUFFERED)

    /** Commands the screen answers: a new chat, the model sheet, the sessions list. */
    val requests: Flow<ChatRequest> = _requests.receiveAsFlow()

    /**
     * Whether the chat screen is on screen ([onScreen]): started, and not swapped out for a room. A call can't
     * take the microphone from the background, and shouldn't start behind another screen.
     */
    private val shown = MutableStateFlow(true)
    internal val screenShown: StateFlow<Boolean> = shown.asStateFlow()
    private val inSight = combine(shown, connection.idle) { shows, idle -> shows && !idle }

    /**
     * The socket to the open chat's gateway. Null also while the user switches gateways: the connection is on the new one
     * before the chat is, and must not get what this chat asks for, least of all what is being typed in it.
     */
    private val client: JsonRpcClient? get() = target?.let { connection.clientFor(it.gateway.gatewayUrl) }

    private class CatalogRead(val chat: ChatTarget, val over: JsonRpcClient?, val answer: Deferred<SlashCatalog?>)

    /**
     * The commands and skills of the open chat's profile; fetched once per chat and connection, on the first `/`. The
     * read is its own job, so the letters typed while it's on its way wait for the one answer.
     */
    private var catalogRead: CatalogRead? = null

    /** The chat the `/` list is for: the open one, once [session] is its too. */
    private var commandsFor by mutableStateOf<ChatTarget?>(null)

    /** The chat [suggestions] last answered for. */
    private var suggestedFor: ChatTarget? = null

    /** What the `/` list answers: the same text in another chat, or over another connection, has other commands. */
    private data class SlashQuery(val text: String?, val chat: ChatTarget?, val over: JsonRpcClient?)

    /** Rows for the `/` list above the composer; empty hides it. */
    val suggestions: StateFlow<List<SlashSuggestion>> = combine(
        snapshotFlow { composer.text.toString() to commandsFor },
        // A lost link leaves the list as it is.
        connection.state.map { client }.runningReduce { last, now -> now ?: last }.distinctUntilChanged(),
    ) { (text, chat), over -> SlashQuery(text.takeIf(::isSlashQuery), chat, over) }
        .distinctUntilChanged()
        .debounce { if (it.text == null || it.text == "/") 0 else COMPLETION_DEBOUNCE_MS }
        .transformLatest { query ->
            // Another chat's commands go at once, not when this one's are in.
            if (query.chat != suggestedFor) emit(emptyList())
            suggestedFor = query.chat
            emit(if (query.text != null && query.chat != null) completions(query.text, query.chat) else emptyList())
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    init {
        viewModelScope.launch {
            connection.state.collect {
                // Another client may have changed the pet while this one was away.
                if (client != null) target?.let { open -> pets.bind(open.profile) }
            }
        }
        // The catalog names the default model, which a new chat shows until it has its own; it may have changed while
        // there was no connection.
        viewModelScope.launch {
            combine(connection.state, inSight) { _, seen -> client.takeIf { seen } }.distinctUntilChanged()
                .collect { if (it != null) checkModels(it) }
        }
        viewModelScope.launch {
            combine(state.map { Triple(it.runtimeSessionId, it.provider, it.model) }.distinctUntilChanged(), _picker) { _, _ -> }
                .collect { if (keptModelsFallShort()) loadModels() }
        }
        viewModelScope.launch {
            state
                .map { chat ->
                    chat.storedSessionId?.takeIf { chat.hasConversation }?.let { id ->
                        val bot = target?.bot
                        LastChat(id, chat.title, bot = bot?.name, botLabel = bot?.label)
                    }
                }
                // Distinct before dropping nulls, so returning to the same chat after a new one saves it again.
                .distinctUntilChanged()
                .filterNotNull()
                .collect { last ->
                    target?.let { lastChats.set(it.gateway.gatewayUrl, last, it.rememberedIn) }
                }
        }
        viewModelScope.launch {
            // A queued edit's prompt has no row yet: it's watched below, by whether it still waits.
            combine(state, _editing) { chat, key ->
                key?.takeIf { chat.historyLoaded && !_editingQueued.value }?.let { it to chat.promptNow(it, editingRowId) }
            }
                .filterNotNull()
                .collect { (key, now) ->
                    // A reload gives a prompt sent from here its stored key; it's still the same row.
                    if (now == null) editGone() else if (now != key) _editing.value = now
                }
        }
        viewModelScope.launch {
            // Its turn took the queued prompt before the edit went: it went as it was. What was typed for it stays in
            // the composer, to send as a message of its own or drop, and the screen says so. One a stop dropped never
            // ran: the edit just ends, and the stop gives its text back.
            combine(state, _editing, _editingQueued) { chat, key, queued ->
                key?.takeIf { queued }?.let { k ->
                    val prompt = chat.messages.firstOrNull { it.key == k } as? ChatMessage.User
                    when {
                        prompt == null -> QueuedEditWatch.Gone
                        !prompt.queued -> QueuedEditWatch.Started
                        else -> QueuedEditWatch.Waiting
                    }
                }
            }
                .filterNotNull()
                .distinctUntilChanged()
                .collect { watch ->
                    when (watch) {
                        QueuedEditWatch.Started -> queuedEditOvertaken()
                        QueuedEditWatch.Gone -> editGone()
                        QueuedEditWatch.Waiting -> Unit
                    }
                }
        }
        viewModelScope.launch {
            snapshotFlow { composer.text.toString() }
                .debounce(DRAFT_SAVE_DEBOUNCE_MS)
                // An edit isn't the chat's draft: the text it put aside is, and that's what a restart brings back.
                .collect { text -> draftOf?.let { saveDraft(it, draftChat(it), if (_editing.value != null) typedBeforeEdit else text) } }
        }
    }

    /** The chat a draft belongs to: its stored session, which a new chat gets with its first reply. */
    private fun draftChat(target: ChatTarget): String? = state.value.storedSessionId ?: target.storedSessionId

    private fun trayKey(target: ChatTarget, chat: String?) = trayKey(target.gateway.gatewayUrl, target.profile, chat)

    private fun trayKey(gateway: GatewayUrl, profile: String?, chat: String?) =
        "$gateway#${profile.orEmpty()}#${chat ?: DraftStore.NEW_CHAT}"

    /**
     * Saves [text] as the draft of [target]'s chat. Once a new chat has its stored session, the draft
     * typed before it moves there, so it doesn't come back in the next new chat.
     */
    private suspend fun saveDraft(target: ChatTarget, chat: String?, text: String) {
        if (chat != null && target.storedSessionId == null) drafts.set(target.gateway.gatewayUrl, null, "", target.profile)
        drafts.set(target.gateway.gatewayUrl, chat, text, target.profile)
    }

    /** Puts the open chat's text and files aside before another chat takes the composer. */
    private fun stashDraft() {
        val open = draftOf ?: return
        draftOf = null
        val text = composer.text.toString()
        val chat = draftChat(open)
        val tray = _attachments.value
        if (tray.isEmpty()) trays.remove(trayKey(open, chat)) else trays[trayKey(open, chat)] = tray
        val comments = _comments.value
        if (comments.isEmpty()) commentTrays.remove(trayKey(open, chat)) else commentTrays[trayKey(open, chat)] = comments
        viewModelScope.launch { saveDraft(open, chat, text) }
    }

    /**
     * Brings back [target]'s unsent text, files and comments. A draft brought from outside (a share, a
     * shortcut) into a new chat starts it clean instead: nothing is left from an earlier new chat. Into a
     * stored chat (a share to a bot) it comes after what the user had there, which stays. [typed] is the
     * composer's text just before, for when the same chat reopens before its saved draft is written.
     */
    private fun restoreDraft(target: ChatTarget, typed: String?) {
        val outside = target.draft != null
        val clean = outside && target.storedSessionId == null
        _attachments.value = trays.remove(trayKey(target, target.storedSessionId)).takeUnless { clean }.orEmpty()
        _comments.value = commentTrays.remove(trayKey(target, target.storedSessionId)).takeUnless { clean }.orEmpty()
        viewModelScope.launch {
            val saved = when {
                clean -> null
                typed != null -> typed
                else -> drafts.get(target.gateway.gatewayUrl, target.storedSessionId, target.profile)
            }
            val now = this@ChatViewModel.target
            if (now == null || !now.sameChatAs(target)) return@launch
            val shared = target.draft?.text?.takeIf { it.isNotBlank() && !clean }
            when {
                shared != null -> composer.setTextAndPlaceCursorAtEnd(listOfNotNull(saved?.takeIf { it.isNotBlank() }, shared).joinToString("\n"))
                saved != null && composer.text.isEmpty() -> composer.setTextAndPlaceCursorAtEnd(saved)
            }
            // The new chat may have moved to another project meanwhile; the draft is the one now open.
            draftOf = now
        }
    }

    /** Leaving records a running turn without advancing past messages the viewport actually showed. */
    fun markLooked() {
        val target = target ?: return
        releaseCaughtUp()
        val state = session.value?.state?.value ?: return
        val id = state.storedSessionId ?: return
        viewModelScope.launch {
            seen?.markLeftRunning(target.gateway.gatewayUrl, id, running = state.running, profile = target.profile)
        }
    }

    /**
     * [target] is the open new chat moved to another project before anything was sent in it: it keeps its session,
     * and with it the model picked and what's typed and attached, and its first send starts in the new folder.
     * False when it's another chat, or this one has begun on the gateway.
     */
    private fun moveNewChat(target: ChatTarget): Boolean {
        val open = this.target ?: return false
        val chat = session.value ?: return false
        if (open.storedSessionId != null || target.storedSessionId != null) return false
        if (open.copy(cwd = target.cwd, draft = target.draft, readUpTo = target.readUpTo, preferLocalRead = target.preferLocalRead) != target) return false
        if (chat !== host.session.value || !chat.startIn(target.cwd)) return false
        this.target = target
        if (draftOf == open) draftOf = target
        widgetSession.value = chat to target
        // A new chat's position is its end either way; it stays known, so the greeting doesn't blink to a spinner.
        _readPosition.value = _readPosition.value?.takeIf { it.target == open }?.copy(target = target) ?: ChatReadPosition(target, target.readUpTo)
        return true
    }

    /**
     * [target] is the stored chat already open, bringing a share picked for it: the share joins its composer after
     * what's typed, its files join the tray, and the chat itself (its place in the list, a voice chat) carries on.
     * False when it's another chat, brings nothing new, or its draft starts something.
     */
    private fun joinDraft(target: ChatTarget): Boolean {
        val open = this.target ?: return false
        val draft = target.draft ?: return false
        // A shortcut's draft that starts something (a call, a send) opens as before, which starts it.
        if (target.storedSessionId == null || draft === open.draft || draft.start != null) return false
        if (open.sameChatIdentity().copy(draft = null) != target.sameChatIdentity().copy(draft = null)) return false
        val chat = session.value ?: return false
        if (chat !== host.session.value) return false
        // The screen shows the transcript once its owner and read position name the target it was given; one still
        // being read would answer for the old target, so that opening goes the long way.
        val position = _readPosition.value?.takeIf { it.target == open && readResolved } ?: return false
        // An edit in progress holds an earlier prompt in the composer; the long way ends it first.
        if (_editing.value != null) return false
        this.target = target
        if (draftOf == open) draftOf = target
        widgetSession.value = chat to target
        _readPosition.value = position.copy(target = target)
        draft.text?.takeIf { it.isNotBlank() }?.let { shared ->
            val typed = composer.text.toString().takeIf { it.isNotBlank() }
            composer.setTextAndPlaceCursorAtEnd(listOfNotNull(typed, shared).joinToString("\n"))
        }
        takeDraft(draft)
        return true
    }

    /**
     * The same chat as [other], whatever its read position. A new chat stays itself when it moves to another project,
     * which also drops the draft it came with (already in the composer).
     */
    private fun ChatTarget.sameChatAs(other: ChatTarget): Boolean =
        if (storedSessionId == null && other.storedSessionId == null) {
            sameChatIdentity().copy(cwd = null, draft = null) == other.sameChatIdentity().copy(cwd = null, draft = null)
        } else sameChatIdentity() == other.sameChatIdentity()

    /** Opens [target]'s chat in the host, with the transcript's file callbacks bound to that target. */
    private fun bind(target: ChatTarget) {
        discardImagePastes()
        val chat = host.open(target.gateway.gatewayUrl, target.storedSessionId, target.title, target.profile, target.cwd)
        // Drop gateway/remote media bytes when binding a fresh session so files rewritten while away load fresh;
        // inline data: URLs are immutable and stay keyed by gateway and profile.
        if (session.value !== chat) mediaCache.keys.removeAll { !it.source.startsWith("data:") }
        session.value = chat
        commandsFor = target.sameChatIdentity()
        widgetSession.value = chat?.let { it to target }
    }

    fun open(target: ChatTarget) {
        // The same chat, perhaps with a new read position (reopened from a notification): the screen places the
        // "New messages" line from the target; the chat itself, its draft and any voice chat stay as they are.
        if (this.target?.sameChatIdentity() == target.sameChatIdentity()) {
            val changed = this.target != target || session.value !== host.session.value
            if (reopensAtNewPosition(target)) viewport = null
            this.target = target
            if (changed) resolveReadPosition(target)
            // An expired session or sign-out closes the host's chat; the same chat reopened after signing
            // back in needs a fresh session, not the stopped one this view model still holds. A voice chat
            // went with the stopped one (the host closed under it, as on adding the gateway already open).
            if (session.value !== host.session.value) {
                voice.stopAll()
                bind(target)
            }
            return
        }
        if (moveNewChat(target)) return
        if (joinDraft(target)) return
        markLooked()
        // An edit belongs to its chat; what was typed before it is that chat's draft.
        cancelEdit()
        val sameChat = target.storedSessionId != null && draftOf?.let {
            it.gateway.gatewayUrl == target.gateway.gatewayUrl && it.profile == target.profile && draftChat(it) == target.storedSessionId
        } == true
        val typed = composer.text.toString().takeIf { sameChat }
        stashDraft()
        this.target = target
        viewport = null
        resolveReadPosition(target)
        // A voice chat belongs to the chat it started in.
        voice.stopAll()
        composer.clearText()
        _attachmentError.value = null
        restoreDraft(target, typed)
        target.draft?.let(::takeDraft)
        if (target.storedSessionId == null) viewModelScope.launch { lastChats.set(target.gateway.gatewayUrl, null, target.profile) }
        bind(target)
        val needsModels = !keepsModels(target)
        if (client != null) {
            if (needsModels) loadModels()
            pets.bind(target.profile)
        }
        // After the new chat's session is bound: the call belongs to it.
        if (target.draft?.start == DraftStart.VoiceChat) startVoiceWhenConnected(target)
        if (target.draft?.start == DraftStart.Send) sendWhenConnected(target)
    }

    /** Sends the quick entry's prompt, already in the composer, once [target] can take it; a chat moved on from keeps it unsent. */
    private fun sendWhenConnected(target: ChatTarget) {
        viewModelScope.launch {
            val ready = withTimeoutOrNull(VOICE_CONNECT_WAIT_MS) { connectionState.first { it is ConnectionState.Connected } }
            if (this@ChatViewModel.target?.sameChatAs(target) != true) return@launch
            if (ready != null) send() else showNotice(ComposerNotice.PromptNotSent)
        }
    }

    /** The screen tells whether it's on screen (started) or gone to the background (stopped). */
    fun onScreen(shown: Boolean) {
        this.shown.value = shown
        // Something else in the chat's place (a room, the background) isn't reading it.
        if (!shown) releaseCaughtUp()
    }

    /**
     * Starts the Call Hermes shortcut's voice chat in [target] once the gateway is connected, as the Voice chat
     * button can't be pressed before then either, and while the app is on screen. A call that can't start in time
     * isn't started late, when the person may have moved on. A gateway that can't be reached gets a notice;
     * an expired sign-in shows its own screen, and someone who left the app knows why nothing rang.
     */
    private fun startVoiceWhenConnected(target: ChatTarget) {
        viewModelScope.launch {
            val ready = withTimeoutOrNull(VOICE_CONNECT_WAIT_MS) {
                combine(connectionState, shown) { state, shown -> state.takeIf { it !is ConnectionState.Connected || shown } }
                    .first { it is ConnectionState.Connected || it is ConnectionState.Failed || it is ConnectionState.SessionExpired }
            }
            if (this@ChatViewModel.target?.sameChatAs(target) != true) return@launch
            when {
                ready is ConnectionState.Connected -> _requests.send(ChatRequest.StartCall)
                ready is ConnectionState.Failed || (ready == null && connectionState.value !is ConnectionState.Connected) ->
                    showNotice(ComposerNotice.CallNotStarted)
            }
        }
    }

    /**
     * Fills the composer with what came from outside, to look over before sending: shared text and files,
     * or dictation started by the voice shortcut. Into a stored chat, the text waits for that chat's own
     * draft and goes after it ([restoreDraft]); the files join its tray.
     */
    private fun takeDraft(draft: ComposeDraft) {
        if (target?.storedSessionId == null) draft.text?.takeIf { it.isNotBlank() }?.let(composer::setTextAndPlaceCursorAtEnd)
        draft.notice?.let(::showAttachmentError)
        // After the notice: when the files overfill a tray that already held some, the tray limit is what to tell.
        if (draft.attachments.isNotEmpty()) addAttachments(draft.attachments)
        if (draft.start == DraftStart.Dictation) viewModelScope.launch { _requests.send(ChatRequest.StartDictation) }
        if (draft.start == DraftStart.Typing) viewModelScope.launch { _requests.send(ChatRequest.FocusComposer) }
    }

    fun startVoiceChat(ringback: Boolean = false) {
        val chat = session.value ?: return
        val target = target ?: return
        val pause = (settings.settings.value ?: AppSettings()).voicePause
        voice.startChat(chat, target.gateway.gatewayUrl, target.profile, pause.millis, ringback = ringback)
    }

    /** Starts dictating into the composer, or finishes the dictation in progress. */
    fun toggleDictation() {
        val target = target ?: return
        if (voice.dictation.value.recording) return voice.finishDictation()
        val engine = (settings.settings.value ?: AppSettings()).dictationEngine
        val typed = composer.text.toString()
        // The words so far show in the composer as they're said, unless the person edits it meanwhile.
        var shown = typed
        fun withSpoken(base: String, spoken: String) = if (base.isBlank()) spoken else "${base.trimEnd()} $spoken"
        voice.startDictation(
            target.gateway.gatewayUrl,
            target.profile,
            engine,
            onPartial = { partial ->
                if (composer.text.toString() == shown) {
                    shown = withSpoken(typed, partial)
                    composer.setTextAndPlaceCursorAtEnd(shown)
                }
            },
            // Cancelled (another chat, the app went away): the half-said words go, what was typed stays.
            onCancelled = { if (shown != typed && composer.text.toString() == shown) composer.setTextAndPlaceCursorAtEnd(typed) },
        ) { text ->
            val current = composer.text.toString()
            composer.setTextAndPlaceCursorAtEnd(withSpoken(if (current == shown) typed else current, text))
        }
    }

    /** A pet just adopted should show, even where this phone had hidden it. */
    fun showPet() {
        if (settings.settings.value?.showPet == false) settings.update { it.copy(showPet = true) }
    }

    /** Opens the journey for the open chat's profile. */
    fun loadJourney() {
        val target = target ?: return
        journey.load(target.gateway.gatewayUrl, target.profile)
    }

    /** Shows the usage sheet (from the chat menu). */
    fun openUsage() {
        viewModelScope.launch { _requests.send(ChatRequest.OpenUsage) }
    }

    /** Shows the background processes sheet (from the chat menu). */
    fun openProcesses() {
        viewModelScope.launch { _requests.send(ChatRequest.OpenProcesses) }
    }

    fun watchProcesses() = processes.start(session)

    fun killProcess(process: BackgroundProcess) = processes.kill(session, process)

    /** Shows the checkpoints sheet (from the chat menu, or `/rollback`). */
    fun openCheckpoints() {
        viewModelScope.launch { _requests.send(ChatRequest.OpenCheckpoints) }
    }

    /** Shows the goal and loops sheet (from the chat menu, or the strip above the composer). */
    fun openControl() {
        control.clearError()
        viewModelScope.launch { _requests.send(ChatRequest.OpenControl) }
    }

    override fun runControl(action: ControlAction, text: String?, index: Int?) = control.run(session.value, action, text, index)

    fun loadCheckpoints() = checkpoints.load(session.value)

    fun checkpointDiff(checkpoint: Checkpoint) = checkpoints.loadDiff(session.value, checkpoint)

    fun restoreCheckpoint(checkpoint: Checkpoint) = checkpoints.restore(session.value, checkpoint)

    fun loadUsage() {
        val target = target ?: return
        usage.load(target.gateway.gatewayUrl, state.value.storedSessionId, target.profile, session.value)
    }

    /**
     * Shows [target], just opened, the models an earlier chat of its profile read, or is reading; false when they must
     * be read. A stored chat brings its own model, so out of the catalog it only needs what that model can do, which is
     * the same all over the profile; the picker reads again when it opens. A new chat shows the profile's default,
     * which may have changed since.
     */
    private fun keepsModels(target: ChatTarget): Boolean {
        val profile = target.gateway.gatewayUrl to target.profile
        val earlier = modelsRead()[profile]
        // One that failed and waits to be tried again isn't worth waiting for.
        val loading = loadJob?.isActive == true && modelsLoading == profile && (_picker.value.loading || earlier != null)
        // One for another profile must not land in this chat's picker.
        if (!loading) loadJob?.cancel()
        val read = earlier.takeIf { target.storedSessionId != null }
        val kept = target.storedSessionId != null && (read != null || loading)
        modelsKept = kept
        if (read != null) pickerReadOver = client
        // Never the previous chat's own: that one marks its model, and this chat must not show it.
        _picker.update { it.copy(catalog = read, loading = loading && it.loading, error = null, confirm = null) }
        return kept
    }

    /**
     * The open chat runs on a model that isn't in the catalog kept from another chat, so it was added since; or the
     * gateway named none for it, so it shows the default. Asked of the chat itself: [state] can still be the last one's.
     */
    private fun keptModelsFallShort(): Boolean {
        val catalog = _picker.value.takeIf { modelsKept && !it.loading }?.catalog ?: return false
        val chat = session.value?.state?.value ?: return false
        return if (chat.model == null) chat.runtimeSessionId != null else catalog.find(chat.provider, chat.model) == null
    }

    /** Over a new connection, [over], reads the models again if the open chat shows what may have changed. */
    private fun checkModels(over: JsonRpcClient) {
        val open = target ?: return
        if (pickerReadOver === over) return
        if (_picker.value.catalog == null || startsOnDefault(open)) return loadModels()
        pickerReadOver = over
        modelsKept = true
        if (keptModelsFallShort()) loadModels()
    }

    /** Unsent and with nothing picked, [open] starts on its profile's default. */
    private fun startsOnDefault(open: ChatTarget) = open.storedSessionId == null && session.value?.state?.value?.model == null

    /** The open chat can't show its model without the catalog. */
    private fun needsModels() = _picker.value.catalog == null || session.value?.state?.value?.model == null

    /** [modelsRead], emptied first when it's from an earlier connection. */
    private fun modelsRead(): MutableMap<Pair<GatewayUrl, String?>, ModelCatalog> {
        val over = client
        if (over != null && over !== modelsReadOver) {
            modelsRead.clear()
            modelsReadOver = over
        }
        return modelsRead
    }

    private fun ModelCatalog.unmarked() = copy(currentModel = null, currentProvider = null)

    /**
     * Refreshes the catalog for the open chat (its current model marked). [withPrices] (when the picker opens) also
     * fetches prices the gateway left out, a few seconds later; see [ModelsApi.missingPrices]. A read that failed is
     * tried again, each time later, while the chat can't show its model without it.
     */
    fun loadModels(withPrices: Boolean = false) {
        // A load still running belongs to whatever chat was open when it started.
        loadJob?.cancel()
        val of = target?.let { it.gateway.gatewayUrl to it.profile } ?: return
        val chat = session.value
        val over = client
        modelsLoading = of
        modelsKept = false
        pickerReadOver = over
        _picker.update { it.copy(loading = true, error = null) }
        loadJob = viewModelScope.launch {
            var retryMs = MODELS_RETRY_MS
            while (!readModels(chat, of, over, withPrices)) {
                if (!needsModels()) return@launch
                delay(retryMs)
                retryMs = minOf(retryMs * 2, MODELS_RETRY_MAX_MS)
                inSight.first { it }
                // A new connection reads them by itself.
                if (over == null || client !== over || !needsModels()) return@launch
            }
        }
    }

    /** False when the models couldn't be read. */
    private suspend fun readModels(chat: ChatSession?, of: Pair<GatewayUrl, String?>, over: JsonRpcClient?, withPrices: Boolean): Boolean {
        // Without a live session the catalog marks the default of the chat's profile.
        val runtimeSessionId = chat?.state?.value?.runtimeSessionId
        val (gateway, profile) = of
        fun keep(catalog: ModelCatalog) {
            if (client === over) modelsRead()[of] = catalog
        }
        val catalog = try {
            models.options(gateway, runtimeSessionId, profile)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // The default of an earlier connection may no longer be what the chat starts on: better none than a wrong one.
            val outdated = defaultReadOver !== over && target?.let(::startsOnDefault) == true
            _picker.update { it.copy(catalog = if (outdated) it.catalog?.unmarked() else it.catalog, loading = false, error = e.message.orEmpty()) }
            return false
        }
        keep(catalog.unmarked())
        defaultReadOver = over
        // Another chat of the profile may be open by now, which took the read over.
        _picker.update { it.copy(catalog = if (session.value === chat) catalog else catalog.unmarked(), loading = false, error = null) }
        if (!withPrices) return true
        // Prices the gateway left out follow a few seconds later; the list works without them.
        val prices = try {
            models.missingPrices(gateway, catalog, runtimeSessionId, profile)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
        prices?.let { found ->
            keep(catalog.unmarked().withPrices(found))
            _picker.update { it.copy(catalog = it.catalog?.withPrices(found)) }
        }
        return true
    }

    fun selectModel(model: ModelOption, confirmed: Boolean = false) {
        val chat = session.value ?: return
        _picker.update { it.copy(confirm = null) }
        // A Bot Chat follows its bot's configuration: a model picked in it is the bot's, never pinned to the
        // chat alone, which would leave the bot and its chat running different models (#129460).
        target?.bot?.let { bot -> return setBotModel(chat, bot, model, confirmed) }
        viewModelScope.launch {
            val result = chat.setModel(model.id, model.provider, confirmed)
            if (session.value !== chat) return@launch
            if (result is ModelSwitch.NeedsConfirmation) _picker.update { it.copy(confirm = PendingSwitch(model, result.message)) }
        }
    }

    private fun setBotModel(chat: ChatSession, bot: BotIdentity, model: ModelOption, confirmed: Boolean) {
        viewModelScope.launch {
            try {
                val warning = bots.setModel(bot.name, model.id, model.provider, confirmed)
                if (warning == null) chat.showModel(model.id, model.provider)
                if (session.value !== chat) return@launch
                if (warning != null) {
                    _picker.update { it.copy(confirm = PendingSwitch(model, warning)) }
                } else {
                    _picker.update { it.copy(catalog = it.catalog?.copy(currentModel = model.id, currentProvider = model.provider)) }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                chat.showModel(null, null, error = getString(Res.string.chat_model_bot_change_failed, bot.label, e.message.orEmpty()).trim())
            }
        }
    }

    fun dismissConfirm() = _picker.update { it.copy(confirm = null) }

    fun setReasoningEffort(wire: String) {
        val chat = session.value ?: return
        viewModelScope.launch { chat.setReasoningEffort(wire) }
    }

    fun setFast(on: Boolean) {
        val chat = session.value ?: return
        viewModelScope.launch { chat.setFast(on) }
    }

    /** Files has its own history cursor so it never pages the open transcript. */
    internal fun chatFilesHistory(owner: ChatTarget, storedId: String): ChatFilesHistory {
        val gateway = owner.gateway.gatewayUrl
        return ChatFilesHistory(host.chatFiles(gateway, owner.profile, storedId)) { offset, limit ->
            (sessions.messages(gateway, storedId, limit, owner.profile, offset, inlineImages = false)
                as? ApiResult.Success)?.value?.messages
        }
    }

    private data class MediaCacheKey(
        val gateway: GatewayUrl?,
        val profile: String?,
        val scope: String?,
        val source: String,
    )

    private val mediaCache = mutableMapOf<MediaCacheKey, ByteArray>()

    private fun mediaKey(source: String, scope: String?) =
        MediaCacheKey(target?.gateway?.gatewayUrl, target?.profile, effectiveMediaScope(source, scope), source)

    override fun cachedMedia(source: String, scope: String?): ByteArray? {
        val key = mediaKey(source, scope)
        return mediaCache.remove(key)?.also { mediaCache[key] = it }
    }

    override suspend fun loadLinkPreview(url: String): LinkPreview? = linkPreviews?.load(url)

    @OptIn(ExperimentalEncodingApi::class)
    internal suspend fun fetchMediaBytes(source: String, owner: ChatTarget? = target): ByteArray? = when {
        source.startsWith("data:") -> runCatching { Base64.decode(source.substringAfter("base64,")) }.getOrNull()
        source.startsWith("http://") || source.startsWith("https://") -> (media.remote(source) as? ApiResult.Success)?.value
        else -> {
            val gateway = owner?.gateway?.gatewayUrl ?: return null
            (media.file(gateway, source.removePrefix("file://")) as? ApiResult.Success)?.value
        }
    }

    /**
     * The bytes behind a picture in the chat: a gateway path (`@image:` in a stored prompt,
     * `MEDIA:` in a reply), a web URL or a `data:` URL. Cached per gateway, profile, message scope
     * and source so overwritten same-path files in new messages or revisions load fresh; null when
     * it can't be had.
     */
    override suspend fun loadMedia(source: String, scope: String?): ByteArray? {
        val activeSession = session.value
        val key = mediaKey(source, scope)
        mediaCache.remove(key)?.let {
            mediaCache[key] = it
            return it
        }
        val result = fetchMediaBytes(source) ?: return null
        if (session.value === activeSession && mediaKey(source, scope) == key) {
            val supersededByNewer = key.scope?.let { nextScope ->
                val baseScope = nextScope.substringBefore('#')
                val nextRevision = mediaRevisionOf(nextScope)
                val hasNewer = mediaCache.keys.any { existing ->
                    existing != key &&
                        existing.gateway == key.gateway &&
                        existing.profile == key.profile &&
                        existing.source == key.source &&
                        existing.scope != null &&
                        existing.scope.substringBefore('#') == baseScope &&
                        mediaRevisionOf(existing.scope) > nextRevision
                }
                if (!hasNewer) {
                    mediaCache.keys.removeAll { existing ->
                        existing != key &&
                            existing.gateway == key.gateway &&
                            existing.profile == key.profile &&
                            existing.source == key.source &&
                            existing.scope != null &&
                            existing.scope.substringBefore('#') == baseScope &&
                            mediaRevisionOf(existing.scope) < nextRevision
                    }
                }
                hasNewer
            } ?: false
            if (!supersededByNewer) {
                mediaCache.remove(key)
                mediaCache[key] = result
                if (mediaCache.size > MAX_CACHED_MEDIA) mediaCache.remove(mediaCache.keys.first())
            }
        }
        return result
    }

    private fun mediaRevisionOf(scope: String): Int =
        scope.substringAfter('#', "").toIntOrNull() ?: 0

    /**
     * A delivered file fetched fresh without reading or writing [mediaCache], so Save and Share on
     * a rewritten file always get its current bytes (like [downloadFile]).
     */
    override suspend fun downloadMedia(source: String): ByteArray? = fetchMediaBytes(source)

    /**
     * The start of a gateway file a reply linked to, for its viewer; the reason in plain words
     * when the gateway won't hand it over.
     */
    suspend fun previewFile(file: GatewayFile): FileLoad = previewFile(file, target)

    internal suspend fun previewFile(file: GatewayFile, owner: ChatTarget?): FileLoad {
        val gateway = owner?.gateway?.gatewayUrl ?: return FileLoad.Failed(FileProblem.NotConnected)
        return media.fileLoad(gateway, file, owner.profile)
    }

    /**
     * A whole gateway file a reply linked to, through the chat's profile: for Save and Share, and for a
     * linked picture. Fetched each time, so a file the agent has since rewritten comes back as it is now.
     */
    suspend fun downloadFile(file: GatewayFile): FileDownload = downloadFile(file, target)

    internal suspend fun downloadFile(file: GatewayFile, owner: ChatTarget?): FileDownload {
        val gateway = owner?.gateway?.gatewayUrl ?: return FileDownload.Failed(FileProblem.NotConnected)
        return media.fileDownload(gateway, file, owner.profile)
    }

    /**
     * Adds picked files to the composer tray, up to [OutgoingAttachment.MAX_COUNT], each at most
     * [OutgoingAttachment.MAX_BYTES]: the pickers hold to that, a long paste or a drop may not.
     */
    fun addAttachments(picked: List<OutgoingAttachment>) {
        val tooLarge = picked.firstOrNull { it.size > OutgoingAttachment.MAX_BYTES }
        val fitting = picked.filter { it.size <= OutgoingAttachment.MAX_BYTES }
        val room = OutgoingAttachment.MAX_COUNT - _attachments.value.size
        when {
            tooLarge != null -> showNotice(ComposerNotice.FileTooLarge(tooLarge.name, OutgoingAttachment.MAX_BYTES / 1_000_000))
            fitting.size > room -> showNotice(ComposerNotice.TooManyAttachments(OutgoingAttachment.MAX_COUNT))
        }
        _attachments.update { it + fitting.take(room.coerceAtLeast(0)) }
    }

    /** An accepted paste belongs to the draft even while a sheet covers its composer. */
    internal fun pasteImages(owner: ChatTarget, read: suspend () -> Pair<List<OutgoingAttachment>, String?>) {
        if (target?.sameChatAs(owner) != true || _editing.value != null) return
        val chat = session.value ?: return
        if (chat !== host.session.value || chat.ownerVersion != host.ownerVersion.value) return
        val scope = imagePasteScope ?: CoroutineScope(
            viewModelScope.coroutineContext + SupervisorJob(viewModelScope.coroutineContext[Job]),
        ).also { imagePasteScope = it }
        scope.launch {
            // Time out the wait even if the provider is still blocked in native I/O.
            val reading = scope.async { read() }
            try {
                val result = withTimeoutOrNull(IMAGE_PASTE_TIMEOUT_MS) { reading.await() }
                if (imagePasteScope !== scope || chat !== host.session.value || chat.ownerVersion != host.ownerVersion.value) return@launch
                if (result == null) {
                    showNotice(ComposerNotice.ImagePasteTimedOut)
                    return@launch
                }
                val (picked, error) = result
                error?.let(::showAttachmentError)
                if (picked.isNotEmpty()) addAttachments(picked)
            } finally {
                reading.cancel()
            }
        }
    }

    private fun discardImagePastes() {
        val previousReads = imagePasteScope
        imagePasteScope = null
        previousReads?.cancel()
    }

    override fun removeAttachment(id: String) = _attachments.update { tray -> tray.filterNot { it.id == id } }

    override fun addComment(source: CommentSource, anchor: SelectionAnchor): Long {
        val comment = newComment(++lastCommentId, source, anchor)
        _comments.update { it + comment }
        return comment.id
    }

    override fun removeComment(id: Long) = _comments.update { tray -> tray.filterNot { it.id == id } }

    override fun reactToReply(key: String, reaction: ReplyReaction) {
        val chat = session.value ?: return
        viewModelScope.launch { chat.react(key, reaction) { session.value === chat } }
    }

    override fun explain(source: CommentSource, anchor: SelectionAnchor) {
        val chat = session.value
        val idle = chat != null && !state.value.running && connectionState.value is ConnectionState.Connected
        // One tap asks right away, unless it would sweep up a message being put together.
        if (idle && _comments.value.isEmpty() && composer.text.isBlank() && _attachments.value.isEmpty()) {
            val comment = newComment(++lastCommentId, source, anchor, note = EXPLAIN_NOTE)
            viewModelScope.launch {
                if (chat.submit(formatReview(listOf(comment), ""), emptyList(), queue = false) == SendOutcome.NotSent) {
                    returnDraft(chat, "", comments = listOf(comment))
                }
            }
        } else {
            _comments.update { it + newComment(++lastCommentId, source, anchor, note = EXPLAIN_NOTE) }
        }
    }

    override fun canAskAside() = composer.text.isEmpty() && _editing.value == null && _attachments.value.isEmpty()

    override fun askAside(source: CommentSource, anchor: SelectionAnchor) {
        if (!canAskAside()) return
        // The selection comes off the rendered text, so it carries the bidi isolates; the composer must not.
        val quote = stripBidiIsolates(anchor.text).replace(Regex("""\s+"""), " ").trim().let { if (it.length > ASIDE_QUOTE_MAX) it.take(ASIDE_QUOTE_MAX).trimEnd() + "…" else it }
        composer.setTextAndPlaceCursorAtEnd("/btw About “$quote” in ${source.label}: ")
    }

    /** Shows [message], already in words (a picker's or a share's own), over the composer. */
    fun showAttachmentError(message: String) = showNotice(ComposerNotice.Said(message))

    private fun showNotice(notice: ComposerNotice) = _attachmentError.update { notice }

    override fun dismissAttachmentError() = _attachmentError.update { null }

    /** Puts a picked row in the composer: a command gets a space for its argument, an option is the whole line. */
    override fun pickSuggestion(suggestion: SlashSuggestion) {
        composer.setTextAndPlaceCursorAtEnd(if (suggestion.kind == SlashKind.Option) suggestion.text else "${suggestion.text} ")
    }

    override fun useSuggestedReply(reply: SuggestedReply) {
        // Only into an empty composer, where the chip shows: what the user typed is never replaced.
        if (reply != nextPrompt.suggestion.value || composer.text.isNotEmpty()) return
        composer.setTextAndPlaceCursorAtEnd(reply.text)
        nextPrompt.used()
    }

    override fun dismissSuggestedReply() = nextPrompt.dismiss()

    private fun isSlashQuery(text: String): Boolean = '\n' !in text && SlashCommand.looksLikeCommand(text) || text == "/"

    private suspend fun completions(query: String, chat: ChatTarget): List<SlashSuggestion> = try {
        val runtimeId = session.value?.state?.value?.runtimeSessionId
        val catalog = catalog(chat)
        if (query == "/") {
            catalog?.suggestions.orEmpty().filterNot { SlashRoute.hidden(it.text.removePrefix("/"), catalog) }
        } else {
            slashApi.complete(chat.gateway.gatewayUrl, query, runtimeId, chat.profile).filter { row ->
                if (row.kind == SlashKind.Option) row.text.trim() != query.trim()
                else !SlashRoute.hidden(row.text.removePrefix("/").substringBefore(' '), catalog)
            }
        }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        emptyList()
    }

    private suspend fun catalog(chat: ChatTarget? = commandsFor): SlashCatalog? {
        if (chat == null) return null
        val over = client
        val read = catalogRead?.takeIf { it.chat == chat && it.over === over } ?: CatalogRead(
            chat,
            over,
            // Lazy, so a read that fails at once does so after it was kept, not before.
            viewModelScope.async(start = CoroutineStart.LAZY) {
                try {
                    slashApi.catalog(chat.gateway.gatewayUrl, session.value?.state?.value?.runtimeSessionId, chat.profile)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // The next letter asks again.
                    if (catalogRead?.let { it.chat == chat && it.over === over } == true) catalogRead = null
                    null
                }
            },
        ).also { catalogRead = it }
        return read.answer.await()
    }

    /** The thread whose chat is open, when the chat is one and is in the profile the threads were read for. */
    fun openThread(): ChatThread? {
        val repo = threads ?: return null
        val open = target ?: return null
        val scope = repo.scope.value ?: return null
        if (open.bot != null || scope.url != open.gateway.gatewayUrl || scope.profile != open.profile) return null
        return repo.threadFor(session.value?.state?.value?.storedSessionId ?: open.storedSessionId)
    }

    /**
     * Starts the open thread fresh and moves to its new chat. Asked for by [command] (`/new` or `/reset`), whose
     * failure shows in the chat like any command's output.
     */
    fun startThreadFresh(command: String = "/new") {
        val chat = session.value ?: return
        viewModelScope.launch { startThreadFresh(chat, command) }
    }

    private suspend fun startThreadFresh(chat: ChatSession, command: String) {
        val repo = threads ?: return
        val thread = openThread() ?: return
        try {
            val fresh = repo.startFresh(thread)
            _requests.send(ChatRequest.OpenChat(fresh.sessionId, fresh.title))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            chat.showCommandOutput(command, e.message ?: getString(Res.string.chat_cmd_fresh_failed, thread.name), failed = true)
        }
    }

    /** A command typed in the composer: answered here when this app has its own control for it, else run on the gateway. */
    private fun runCommand(chat: ChatSession, command: SlashCommand) {
        viewModelScope.launch {
            val arg = command.arg
            suspend fun onGateway() = chat.runCommand(command)?.let { text ->
                restorePrompts(chat, listOf(text))
            }
            when (val route = SlashRoute.of(command.name, catalog())) {
                // A bot keeps one chat forever, so a fresh start there is a fresh context, as on Desktop.
                SlashRoute.NewChat -> when {
                    target?.bot != null -> chat.compress(arg)
                    // A thread keeps its place: its chat is filed away and a new one takes over.
                    openThread() != null -> startThreadFresh(chat, "/${command.name}")
                    else -> _requests.send(ChatRequest.NewChat)
                }
                // Like Desktop: bare opens the picker, `/model <name>` is for the gateway to parse.
                SlashRoute.PickModel -> if (arg.isEmpty()) _requests.send(ChatRequest.PickModel) else onGateway()
                SlashRoute.BrowseSessions -> if (arg.isEmpty()) _requests.send(ChatRequest.BrowseSessions) else resume(chat, arg)
                SlashRoute.Stop -> chat.stopEverything()
                SlashRoute.Help -> chat.showCommandOutput("/help", helpText(catalog()))
                SlashRoute.Compress -> chat.compress(arg)
                SlashRoute.Status -> chat.status()
                SlashRoute.Aside -> chat.askAside(arg)
                SlashRoute.Background -> chat.runInBackground(arg)
                SlashRoute.Steer -> if (arg.isEmpty()) {
                    chat.showCommandOutput("/steer", getString(Res.string.chat_cmd_steer_usage))
                } else if (chat.steer(arg) == SendOutcome.NotSent) {
                    returnDraft(chat, "/steer $arg")
                }
                SlashRoute.Reasoning -> when (chat.reasoning(arg)) {
                    // The gateway's display words drive this app's own Thinking toggle too.
                    "show" -> settings.update { it.copy(showReasoning = true) }
                    "hide" -> settings.update { it.copy(showReasoning = false) }
                }
                SlashRoute.Yolo -> chat.toggleYolo()
                // Bare `/title` reports the title, which the gateway's command does.
                SlashRoute.Title -> when {
                    arg.isEmpty() -> onGateway()
                    // Its title is what makes it the bot's chat; renamed, the bot would start a new one.
                    target?.bot != null -> chat.showCommandOutput("/title", getString(Res.string.chat_cmd_title_bot), failed = true)
                    else -> chat.retitle(arg)
                }
                SlashRoute.Branch -> {
                    val count = arg.toIntOrNull()
                    if (arg.isNotEmpty() && (count == null || count < 1)) {
                        chat.showCommandOutput("/branch", getString(Res.string.chat_cmd_branch_usage), failed = true)
                    } else {
                        chat.branch(count)?.let { (id, title) -> _requests.send(ChatRequest.OpenChat(id, title)) }
                    }
                }
                SlashRoute.Profile -> profile(chat, arg)
                SlashRoute.Handoff -> chat.handoff(arg)
                SlashRoute.Skin -> skin(chat, arg)
                SlashRoute.Journey -> _requests.send(ChatRequest.OpenJourney)
                SlashRoute.Pet -> pet(chat, arg)
                SlashRoute.Voice -> if (arg.lowercase() in setOf("off", "stop")) voice.stopChat() else _requests.send(ChatRequest.StartVoice)
                // `/usage reset` and the like are the gateway's to run.
                SlashRoute.Usage -> if (arg.isEmpty()) _requests.send(ChatRequest.OpenUsage) else onGateway()
                SlashRoute.Rollback -> if (arg.isEmpty()) _requests.send(ChatRequest.OpenCheckpoints) else onGateway()
                is SlashRoute.Unavailable -> chat.showCommandOutput("/${command.name}", route.message, failed = true)
                SlashRoute.Gateway -> onGateway()
            }
        }
    }

    /** `/skin [light|dark|black|system]`: this app's theme; bare, it steps to the next one. */
    private suspend fun skin(chat: ChatSession, arg: String) {
        val current = settings.settings.value ?: AppSettings()
        val next = when (arg.lowercase()) {
            "" -> when (current.theme) {
                ThemeMode.System -> current.copy(theme = ThemeMode.Light)
                ThemeMode.Light -> current.copy(theme = ThemeMode.Dark)
                ThemeMode.Dark -> current.copy(theme = ThemeMode.System)
            }
            "light" -> current.copy(theme = ThemeMode.Light)
            "dark" -> current.copy(theme = ThemeMode.Dark, pureBlack = false)
            "black", "oled", "amoled" -> current.copy(theme = ThemeMode.Dark, pureBlack = true)
            "system", "auto", "default" -> current.copy(theme = ThemeMode.System)
            // The theme names stay as typed: they're the command's arguments.
            else -> return chat.showCommandOutput("/skin", getString(Res.string.chat_cmd_skin_usage), failed = true)
        }
        settings.update { next }
        val said = when (next.theme) {
            ThemeMode.System -> Res.string.chat_cmd_skin_system
            ThemeMode.Light -> Res.string.chat_cmd_skin_light
            ThemeMode.Dark -> if (next.pureBlack) Res.string.chat_cmd_skin_black else Res.string.chat_cmd_skin_dark
        }
        chat.showCommandOutput("/skin", getString(said))
    }

    /** `/pet [name|off]`: bare opens the gallery; a name adopts that pet; `off` puts it away. */
    private suspend fun pet(chat: ChatSession, arg: String) {
        when (arg.lowercase()) {
            "", "list", "gallery", "browse", "all" -> _requests.send(ChatRequest.OpenPets)
            "off", "hide", "disable", "none" -> try {
                pets.hide()
                chat.showCommandOutput("/pet", getString(Res.string.chat_cmd_pet_hidden))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                chat.showCommandOutput("/pet", e.message ?: getString(Res.string.chat_cmd_pet_hide_failed), failed = true)
            }
            else -> try {
                val name = pets.adopt(arg)
                if (name == null) {
                    chat.showCommandOutput("/pet", getString(Res.string.chat_cmd_pet_unknown, arg), failed = true)
                } else {
                    if (settings.settings.value?.showPet == false) settings.update { it.copy(showPet = true) }
                    chat.showCommandOutput("/pet", getString(Res.string.chat_cmd_pet_adopted, name))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                chat.showCommandOutput("/pet", e.message ?: getString(Res.string.chat_cmd_pet_adopt_failed, arg), failed = true)
            }
        }
    }

    /** `/resume <words>`: opens the best match among this profile's chats. */
    private suspend fun resume(chat: ChatSession, query: String) {
        val target = target ?: return
        when (val result = sessions.search(target.gateway.gatewayUrl, query, limit = 1, profile = target.profile)) {
            is ApiResult.Success -> result.value.firstOrNull()?.let { _requests.send(ChatRequest.OpenChat(it.id, it.displayTitle)) }
                ?: chat.showCommandOutput("/resume", getString(Res.string.chat_cmd_resume_none, query), failed = true)
            else -> chat.showCommandOutput("/resume", result.errorMessage ?: getString(Res.string.chat_cmd_resume_failed), failed = true)
        }
    }

    /** `/profile [name]`: names the current profile, or switches to another (its chats, memory and model). */
    private suspend fun profile(chat: ChatSession, name: String) {
        val target = target ?: return
        val roster = (profiles.roster(target.gateway.gatewayUrl) as? ApiResult.Success)?.value
            ?: return chat.showCommandOutput("/profile", getString(Res.string.chat_cmd_profile_failed), failed = true)
        val current = roster.profiles.find { it.name == (target.profile ?: roster.launch) }
        if (name.isEmpty()) {
            val others = roster.profiles.filter { it != current }.map { it.name }
            val here = getString(Res.string.chat_cmd_profile_current, current?.label ?: target.profile ?: roster.launch)
            chat.showCommandOutput(
                "/profile",
                if (others.isEmpty()) here else here + "\n" + getString(Res.string.chat_cmd_profile_others, others.joinToString(", ")),
            )
            return
        }
        val match = roster.profiles.find { it.name.equals(name, ignoreCase = true) }
            ?: return chat.showCommandOutput(
                "/profile",
                getString(Res.string.chat_cmd_profile_unknown, name, roster.profiles.joinToString(", ") { it.name }),
                failed = true,
            )
        if (match == current) return chat.showCommandOutput("/profile", getString(Res.string.chat_cmd_profile_already, match.label))
        _requests.send(ChatRequest.SwitchProfile(match.name.takeIf { it != roster.launch }))
    }

    private suspend fun helpText(catalog: SlashCatalog?): String {
        val rows = catalog?.suggestions.orEmpty().filterNot { SlashRoute.hidden(it.text.removePrefix("/"), catalog) }
        if (rows.isEmpty()) return getString(Res.string.chat_cmd_help_failed)
        val ungrouped = getString(Res.string.chat_cmd_help_group)
        return rows.groupBy { it.group ?: ungrouped }.entries.joinToString("\n\n") { (group, items) ->
            group + "\n" + items.joinToString("\n") { row -> if (row.description.isBlank()) row.text else "${row.text}  ${row.description}" }
        }
    }

    /**
     * Sends what's in the composer. Mid-turn it goes the way [mode] says, or the "While a reply is running"
     * setting when none was picked: steered into the running turn, queued for the next, or sent once the
     * turn is stopped. A steer can't carry files, so with attachments it queues instead.
     */
    override fun send(mode: RunningSend?, hideKeyboard: () -> Unit) {
        val chat = session.value ?: return
        val text = withoutEmptyListItem(composer.text)
        val attachments = _attachments.value
        val comments = _comments.value
        if (text.isBlank() && attachments.isEmpty() && comments.isEmpty()) return
        _editing.value?.let { key ->
            return if (_editingQueued.value) sendQueuedEdit(chat, key, text, comments) else sendEdit(chat, key, text, comments)
        }
        val command = SlashCommand.parse(text.trim()).takeIf { attachments.isEmpty() }
        if (command?.name == "") return
        discardImagePastes()
        // Commands run at once either way; they never become a turn to queue. Waiting comments stay for the next prompt.
        if (command != null) {
            composer.clearText()
            runCommand(chat, command)
            return
        }
        composer.clearText()
        _attachments.value = emptyList()
        _comments.value = emptyList()
        val outgoing = if (comments.isEmpty()) text else formatReview(comments, text)
        val running = if (state.value.running && chat.replyThreadRunning) RunningSend.Queue else {
            sendModeFor(state.value.running, mode, settings.settings.value?.runningSend, attachments.isNotEmpty())
        }
        viewModelScope.launch {
            val outcome = when (running) {
                null -> chat.submit(outgoing, attachments)
                RunningSend.Steer -> chat.steer(outgoing)
                RunningSend.Queue -> chat.submit(outgoing, attachments, queue = true)
                RunningSend.StopAndSend -> {
                    val result = chat.stopAndSubmit(outgoing, attachments)
                    restorePrompts(chat, result.dropped)
                    result.outcome
                }
            }
            // Give everything back if it never reached the gateway, so nothing typed or picked is lost. One
            // that may have arrived keeps its bubble to resend from instead, so it isn't in two places.
            if (outcome == SendOutcome.NotSent) returnDraft(chat, text, attachments, comments)
            // A new draft can have files or comments without any text when the acknowledgement arrives.
            if (outcome == SendOutcome.Sent && chat === session.value &&
                _attachments.value.isEmpty() && _comments.value.isEmpty() &&
                settings.settings.value?.hideKeyboardAfterSend == true
            ) {
                hideKeyboard()
            }
        }
    }

    internal suspend fun refreshReplyThreads(owner: ChatTarget, retry: Boolean = false) {
        if (target?.sameChatAs(owner) == true && owner.bot != null) session.value?.refreshReplyThreads(retry)
    }

    internal suspend fun loadThreadRoot(owner: ChatTarget, root: Long) {
        if (target?.sameChatAs(owner) == true && owner.bot != null) session.value?.loadAllHistory(untilThread = root)
    }

    internal fun markThreadRead(owner: ChatTarget, root: Long, answer: Long) {
        val chat = session.value ?: return
        if (target?.sameChatAs(owner) == true && owner.bot != null) {
            viewModelScope.launch { chat.markThreadRead(root, answer) }
        }
    }

    internal fun sendReplyInThread(owner: ChatTarget, root: Long, text: String, steerKey: String?, onResult: (SendOutcome) -> Unit) {
        val chat = session.value
        if (chat == null || target?.sameChatAs(owner) != true || owner.bot == null || chat.state.value.replyThreads == null) {
            onResult(SendOutcome.NotSent)
            return
        }
        viewModelScope.launch {
            val current = chat.state.value
            val outcome = if (steerKey != null && current.runningReplyThread() == (steerKey to root)) {
                chat.steer(text, replyThreadRoot = root)
            } else {
                chat.submit(text, queue = current.running, replyThreadRoot = root)
            }
            onResult(outcome)
        }
    }

    /** A refusal can arrive after another chat has taken the composer. */
    private suspend fun returnDraft(
        chat: ChatSession,
        text: String,
        files: List<OutgoingAttachment> = emptyList(),
        comments: List<PendingComment> = emptyList(),
    ) {
        val id = chat.state.value.storedSessionId
        val current = session.value
        // Two unstored chats share one new-chat draft on the same gateway and profile.
        if (chat === current || (current?.gateway == chat.gateway &&
                current.profile == chat.profile && current.state.value.storedSessionId == id)) {
            giveBack(text)
            _attachments.update { files + it }
            _comments.update { comments + it }
            return
        }
        val key = trayKey(chat.gateway, chat.profile, id)
        if (files.isNotEmpty()) trays[key] = files + trays[key].orEmpty()
        val (back, typed) = unsend(listOf(text)) { ++lastCommentId }
        if (comments.isNotEmpty() || back.isNotEmpty()) commentTrays[key] = comments + back + commentTrays[key].orEmpty()
        if (typed.isNotBlank()) drafts.prepend(chat.gateway, id, typed, chat.profile)
    }

    override fun sendPrompt(text: String) {
        val chat = session.value ?: return
        if (text.isBlank()) return
        val running = if (state.value.running && chat.replyThreadRunning) RunningSend.Queue else {
            sendModeFor(state.value.running, null, settings.settings.value?.runningSend, withAttachments = false)
        }
        viewModelScope.launch {
            val outcome = when (running) {
                null -> chat.submit(text, emptyList())
                RunningSend.Steer -> chat.steer(text)
                // Stopping someone's run from a box in another app is too much; it waits its turn instead.
                RunningSend.Queue, RunningSend.StopAndSend -> chat.submit(text, emptyList(), queue = true)
            }
            if (outcome == SendOutcome.NotSent) returnDraft(chat, text)
        }
    }

    internal fun sendCardAnswer(chat: ChatSession, from: ChatState, text: String, onResult: (SendOutcome) -> Unit) {
        fun ownsChat() = chat === session.value && chat === host.session.value && chat.ownerVersion == host.ownerVersion.value
        val state = chat.state.value
        val boundary = state.cardAnswerBoundary()
        if (!ownsChat() || boundary != from.cardAnswerBoundary()) {
            return onResult(SendOutcome.NotSent)
        }

        viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            // Reported even when the chat changed meanwhile: a card still drawn must not stay "sending".
            val outcome = if (state.running) chat.steer(text, fallbackToPrompt = false, replyThreadRoot = boundary.thread)
                else chat.submitCardAnswer(text, replyThreadRoot = boundary.thread)
            onResult(outcome)
        }
    }

    override fun interrupt() {
        val chat = session.value ?: return
        viewModelScope.launch { restorePrompts(chat, chat.interrupt()) }
    }

    private suspend fun restorePrompts(chat: ChatSession, prompts: List<String>) {
        if (prompts.isEmpty()) return
        val (comments, text) = unsend(prompts.filter { it.isNotBlank() }) { ++lastCommentId }
        returnDraft(chat, text, comments = comments)
    }

    override fun editLastPrompt(key: String) {
        val chat = session.value ?: return
        val state = state.value
        // Asked for in a dialog that may have stayed open: /undo takes whatever turn is last now.
        if (!state.canChangeChat(connectionState.value is ConnectionState.Connected)) return
        if (state.messages.lastOrNull { it is ChatMessage.User }?.key != key) return
        val undo = SlashCommand.parse("/undo") ?: return
        viewModelScope.launch {
            chat.runCommand(undo)?.let { restorePrompts(chat, listOf(it)) }
        }
    }

    override fun branchFrom(key: String) {
        val chat = session.value ?: return
        if (!state.value.canChangeChat(connectionState.value is ConnectionState.Connected)) return
        if (state.value.messages.none { it.key == key }) return
        viewModelScope.launch {
            chat.branchFrom(key)?.let { (id, title) -> _requests.send(ChatRequest.OpenChat(id, title)) }
        }
    }

    override fun regenerate(key: String) {
        val chat = session.value ?: return
        val state = state.value
        // Asked for in a dialog that may have stayed open while the chat moved on.
        if (!canRewind(state)) return
        val prompt = state.regenerateTarget(key) ?: return
        val text = prompt.sentText ?: return
        viewModelScope.launch { chat.rewind(prompt.key, text) }
    }

    override fun startEdit(key: String) {
        val state = state.value
        if (!canRewind(state) || !state.canEdit(key)) return
        val prompt = state.messages.firstOrNull { it.key == key } as? ChatMessage.User ?: return
        if (_editing.value == null) typedBeforeEdit = composer.text.toString()
        editingRowId = prompt.rowId
        _editingQueued.value = false
        _editing.value = key
        composer.setTextAndPlaceCursorAtEnd(prompt.text)
    }

    override fun startQueuedEdit(key: String) {
        val state = state.value
        if (connectionState.value !is ConnectionState.Connected || !state.canEditQueued(key)) return
        val prompt = state.messages.firstOrNull { it.key == key } as? ChatMessage.User ?: return
        if (_editing.value == null) typedBeforeEdit = composer.text.toString()
        editingRowId = null
        // Set first: the rewind edit's watch skips a queued edit.
        _editingQueued.value = true
        _editing.value = key
        composer.setTextAndPlaceCursorAtEnd(prompt.text)
    }

    override fun cancelEdit() {
        if (_editing.value == null) return
        _editing.value = null
        _editingQueued.value = false
        composer.setTextAndPlaceCursorAtEnd(typedBeforeEdit)
        typedBeforeEdit = ""
    }

    /** Where the queued prompt being edited is now. */
    private enum class QueuedEditWatch { Waiting, Started, Gone }

    /**
     * The queued prompt being edited left the queue first: its turn started with the text it had. The edit stays in
     * the composer, ahead of what it put aside, to send as a message of its own or drop; it isn't sent by itself.
     */
    private fun queuedEditOvertaken() {
        val original = (state.value.messages.firstOrNull { it.key == _editing.value } as? ChatMessage.User)?.text
        val edited = composer.text.toString().takeUnless { it.trim() == original?.trim() }.orEmpty()
        _editing.value = null
        _editingQueued.value = false
        composer.setTextAndPlaceCursorAtEnd(listOf(edited, typedBeforeEdit).filter { it.isNotBlank() }.joinToString("\n\n"))
        typedBeforeEdit = ""
        showNotice(ComposerNotice.QueuedEditOvertaken)
    }

    /**
     * Sends the edit of queued prompt [key]: its text becomes [text] (with any [comments]) where it waits, and it
     * moves to the back of the queue. Unchanged, the edit just ends. Turned down, the edit is back in the composer
     * while the prompt still waits; once its turn took it, what was typed stays there to send or drop.
     */
    private fun sendQueuedEdit(chat: ChatSession, key: String, text: String, comments: List<PendingComment>) {
        if (text.isBlank() && comments.isEmpty()) return
        val outgoing = if (comments.isEmpty()) text else formatReview(comments, text)
        val before = (state.value.messages.firstOrNull { it.key == key } as? ChatMessage.User)?.text
        if (outgoing.trim() == before?.trim()) return cancelEdit()
        _comments.value = emptyList()
        cancelEdit()
        viewModelScope.launch {
            val outcome = chat.replaceQueued(key, outgoing)
            if (outcome == QueuedEditOutcome.Replaced) return@launch
            if (session.value !== chat) return@launch returnDraft(chat, text, comments = comments)
            _comments.update { comments + it }
            if (outcome == QueuedEditOutcome.Failed && state.value.canEditQueued(key)) {
                typedBeforeEdit = composer.text.toString()
                _editingQueued.value = true
                _editing.value = key
                composer.setTextAndPlaceCursorAtEnd(text)
            } else {
                giveBack(text)
            }
        }
    }

    /**
     * The prompt being edited went (another client, or a regenerate above it, cut the chat): there's nothing left to
     * replace. What was typed for it stays, ahead of the text it put aside, to send as a new message or drop.
     */
    private fun editGone() {
        val edited = composer.text.toString()
        _editing.value = null
        _editingQueued.value = false
        composer.setTextAndPlaceCursorAtEnd(listOf(edited, typedBeforeEdit).filter { it.isNotBlank() }.joinToString("\n\n"))
        typedBeforeEdit = ""
    }

    /**
     * Sends the edit of prompt [key]: it and everything after it go, and [text] (with any [comments]) is sent
     * in its place. Files waiting in the composer stay for the next send. Turned down, the edit is back as it was.
     */
    private fun sendEdit(chat: ChatSession, key: String, text: String, comments: List<PendingComment>) {
        if (text.isBlank() && comments.isEmpty()) return
        val outgoing = if (comments.isEmpty()) text else formatReview(comments, text)
        _comments.value = emptyList()
        cancelEdit()
        viewModelScope.launch {
            if (chat.rewind(key, outgoing) != SendOutcome.NotSent) return@launch
            if (session.value !== chat) return@launch returnDraft(chat, text, comments = comments)
            // The prompt is back where it was if the gateway turned the edit down; carry on editing it.
            _comments.update { comments + it }
            if (state.value.messages.any { it.key == key }) {
                typedBeforeEdit = composer.text.toString()
                _editing.value = key
                composer.setTextAndPlaceCursorAtEnd(text)
            } else {
                giveBack(text)
            }
        }
    }

    /** Regenerate and edit change the stored transcript, so only while it [can change][canChangeChat]. */
    private fun canRewind(state: ChatState) = state.canChangeChat(connectionState.value is ConnectionState.Connected)

    internal suspend fun loadSubagentTranscript(owner: ChatTarget, id: String, cursor: String?): SubagentTranscriptRead? {
        val chat = session.value ?: return null
        fun stillOwnsChat() = session.value === chat && host.session.value === chat &&
            target?.sameChatIdentity() == owner.sameChatIdentity()
        if (!stillOwnsChat()) return null
        return chat.subagentTranscript(id, cursor).takeIf { stillOwnsChat() }
    }

    override fun stopSubagent(subagentId: String) {
        val chat = session.value ?: return
        viewModelScope.launch { chat.stopSubagent(subagentId) }
    }

    override fun answerConnection(request: ConnectionRequest, name: String?, allow: Boolean, values: Map<String, String>) {
        val chat = session.value ?: return
        viewModelScope.launch { chat.answerConnection(request, name, allow, values) }
    }

    override fun answer(request: InputRequest, result: JsonObject) {
        val chat = session.value ?: return
        viewModelScope.launch { chat.answer(request, result) }
    }

    override fun checkDelivery(key: String) {
        val chat = session.value ?: return
        viewModelScope.launch { chat.checkDelivery(key) }
    }

    override fun resend(key: String) {
        val chat = session.value ?: return
        viewModelScope.launch {
            // Not sent again after all: the text waits in the composer like any failed send.
            chat.resend(key)?.let { returnDraft(chat, it) }
        }
    }

    override fun dismissReactionFollowUp(key: String) {
        session.value?.dismissReactionFollowUp(key)
    }

    override fun editMessage(key: String) {
        session.value?.takeBack(key)?.let(::giveBack)
    }

    override fun dismissFailedSend(message: ChatMessage.User) {
        currentChat()?.dismissFailedSend(message)
    }

    override fun dismissUnconfirmedSend(key: String) {
        session.value?.dismissUnconfirmedSend(key)
    }

    /**
     * Puts [text] back in the composer, ahead of anything typed since, which stays. Comments it carries go
     * back to the tray as cards, not as their markup.
     */
    private fun giveBack(text: String) {
        val typed = takeComments(listOf(text))
        if (typed.isBlank()) return
        composer.setTextAndPlaceCursorAtEnd(if (composer.text.isBlank()) typed else "$typed\n\n${composer.text}")
    }

    /**
     * Moves the comments in sent [texts] back to the tray as cards, ahead of those waiting, and returns what
     * was typed around them, so no prompt comes back to the composer as its markup.
     */
    private fun takeComments(texts: List<String>): String {
        val (back, typed) = unsend(texts) { ++lastCommentId }
        if (back.isNotEmpty()) _comments.update { back + it }
        return typed
    }

    override fun retry() {
        session.value?.retry()
    }

    /** Catches the chat up after the app was away; see [ChatSession.resync]. Safe while it's still attached. */
    fun resync() {
        session.value?.resync()
    }

    /**
     * Tries the gateway again now instead of waiting out the backoff. Only while it's waiting: during an attempt
     * the wake would stay buffered and skip the wait after some later drop.
     */
    fun retryConnection() {
        if (connectionState.value is ConnectionState.Reconnecting) connection.retry()
    }

    override fun loadOlder() {
        val chat = session.value ?: return
        viewModelScope.launch { chat.loadOlder() }
    }

    override fun dismissError() {
        session.value?.dismissError()
    }

    override fun dismissNotice(key: String) {
        session.value?.dismissNotice(key)
    }

    private fun currentChat() = session.value?.takeIf { it === host.session.value && it.ownerVersion == host.ownerVersion.value }

    override fun dismissControl(control: SessionControl) { currentChat()?.dismissControl(control) }

    override fun dismissPlan(plan: TodoList) { currentChat()?.dismissPlan(plan) }

    override fun dismissSideCard(card: ChatMessage.Command) { currentChat()?.dismissSideCard(card) }

    override fun skipSpeech() = voice.skipSpeech()

    override fun sendVoiceNow() = voice.sendNow()

    override fun stopVoiceChat() = voice.stopChat()

    override fun toggleVoiceMute() = voice.toggleMute()

    override fun dismissVoiceChatError() = voice.dismissChatError()

    override fun dismissDictationError() = voice.dismissDictationError()

    override fun readAloud(key: String, text: String) {
        val target = target ?: return
        voice.readAloud(key, text, target.gateway.gatewayUrl, target.profile)
    }

    override fun stopReading() = voice.stopReading()

    override fun pauseReading() = voice.pauseReading()

    override fun resumeReading() = voice.resumeReading()

    override fun dismissReadAloudError() = voice.dismissReadAloudError()

    fun showTitle(title: String?) = session.value?.showTitle(title)

    private companion object {
        /** Full-size gateway photos are a few hundred KB each; keep a screenful or two. */
        const val MAX_CACHED_MEDIA = 24

        /** Typing pauses this long before asking the gateway for matches. */
        const val COMPLETION_DEBOUNCE_MS = 120L

        /** The waits after reads of the models that failed, doubled each time. */
        const val MODELS_RETRY_MS = 2_000L
        const val MODELS_RETRY_MAX_MS = 60_000L

        /** Typing pauses this long before the draft is written to storage. */
        const val DRAFT_SAVE_DEBOUNCE_MS = 400L

        const val IMAGE_PASTE_TIMEOUT_MS = 30_000L

        /** What Explain asks of the agent about the selection. */
        const val EXPLAIN_NOTE = "Explain this in more detail."

        /** How much of the selection a `/btw` question quotes. */
        const val ASIDE_QUOTE_MAX = 160

        /** How long the Call Hermes shortcut waits for the gateway (a cold start connects in a few seconds). */
        const val VOICE_CONNECT_WAIT_MS = 30_000L

        /** How long opening a chat waits for the gateway's read watermark before it uses the list's position. */
        const val READ_POSITION_WAIT_MS = 5_000L
    }
}

/** The start of gateway [file] for its viewer, read through [profile]; the reason in plain words when it can't be had. */
internal suspend fun MediaApi.fileLoad(gateway: GatewayUrl, file: GatewayFile, profile: String?): FileLoad =
    when (val result = readText(gateway, file.path, profile)) {
        is ApiResult.Success -> FileLoad.Ready(result.value)
        else -> FileLoad.Failed(fileError(result))
    }

/** The whole of gateway [file], read through [profile]: for Save, Share and a linked picture. */
internal suspend fun MediaApi.fileDownload(gateway: GatewayUrl, file: GatewayFile, profile: String?): FileDownload =
    when (val result = download(gateway, file.path, profile)) {
        is ApiResult.Success -> FileDownload.Ready(result.value)
        else -> FileDownload.Failed(fileError(result, whole = true))
    }

/** A notice over the composer, put into words by the chat screen. */
sealed interface ComposerNotice {
    /** Already in words: a file picker's or a share's own message. */
    data class Said(val text: String) : ComposerNotice

    /** The quick entry's prompt couldn't go out; it waits in the composer. */
    data object PromptNotSent : ComposerNotice

    /** The Call Hermes shortcut's call couldn't start. */
    data object CallNotStarted : ComposerNotice

    /** A queued message's turn started before its edit was sent; the edit waits in the composer. */
    data object QueuedEditOvertaken : ComposerNotice

    /** An Android clipboard provider didn't finish in time. */
    data object ImagePasteTimedOut : ComposerNotice

    /** More files were picked than a message carries. */
    data class TooManyAttachments(val max: Int) : ComposerNotice

    /** [name] is past the per-file limit of [megabytes] MB. */
    data class FileTooLarge(val name: String, val megabytes: Int) : ComposerNotice
}

/**
 * Why a gateway file couldn't be read, in the words the file viewer shows. [whole] is for the whole file
 * (Save, Share, a linked picture), where too large means past the phone's cap, not the preview's.
 */
internal fun fileError(result: ApiResult<*>, whole: Boolean = false): FileProblem = when (result) {
    is ApiResult.Failed -> when (result.status) {
        404 -> FileProblem.Missing
        403 -> if (result.message.contains("sensitive", ignoreCase = true)) {
            FileProblem.Private
        } else {
            FileProblem.Refused(result.message)
        }
        413 -> when {
            !whole -> FileProblem.TooLargeToPreview
            result.message == MediaApi.TOO_LARGE -> FileProblem.Said(MediaApi.TOO_LARGE)
            else -> FileProblem.TooLargeToHandOver
        }
        else -> FileProblem.Said(result.message.trimEnd('.') + ".")
    }
    ApiResult.SessionExpired -> FileProblem.SignInAgain
    ApiResult.RateLimited -> FileProblem.Busy
    is ApiResult.Unavailable -> FileProblem.Unreachable
    else -> FileProblem.CouldNotOpen
}
