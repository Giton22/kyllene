package dev.hermeskotlin.core.chat

import dev.hermeskotlin.core.cache.OfflineCache
import dev.hermeskotlin.core.connection.GatewayConnection
import dev.hermeskotlin.core.gateway.GatewayUrl
import dev.hermeskotlin.core.sessions.ActiveSessions
import dev.hermeskotlin.core.sessions.SessionsApi
import dev.hermeskotlin.core.settings.SettingsStore
import dev.hermeskotlin.core.settings.startInstruction
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * Owns the one open [ChatSession] for the whole app rather than for a screen, so a running turn keeps
 * streaming (and can be answered from a notification) after the UI goes away, and a recreated UI
 * picks the same session back up instead of starting over.
 */
class ChatHost(
    private val connection: GatewayConnection,
    private val sessions: SessionsApi,
    private val scope: CoroutineScope,
    private val risks: ToolRiskStore? = null,
    private val cache: OfflineCache? = null,
    /** Where the instruction a new chat starts with comes from (see [startInstruction]). */
    private val settings: SettingsStore? = null,
    /** What the gateway lists as live, so the open chat attaches while its session runs elsewhere. */
    private val active: ActiveSessions? = null,
    internal val replyThreadJournal: BotReplyThreadJournal? = null,
) {
    /** What a new chat started on this device tells the agent first: the setting, read when the chat is created. */
    val startInstruction: () -> String? = { settings?.startInstruction() }

    private val _session = MutableStateFlow<ChatSession?>(null)
    val session: StateFlow<ChatSession?> = _session.asStateFlow()

    private val _ownerVersion = MutableStateFlow(0L)
    /** Account/profile lifetime, retained across ordinary chat switches. Captured before an external action is made. */
    val ownerVersion: StateFlow<Long> = _ownerVersion.asStateFlow()

    /** Revokes external actions for the previous context without stopping its work. */
    fun invalidateOwner() = _ownerVersion.update { it + 1 }

    private val _sideChats = MutableStateFlow<Set<String>>(emptySet())

    /**
     * Stored ids of chats this device runs outside the open one, with their own [ChatSession] (the watch's).
     * Their owner tells their replies; the watcher and its notifications leave them alone, as for the open chat.
     */
    val sideChats: StateFlow<Set<String>> = _sideChats.asStateFlow()

    fun holdSideChat(storedId: String) = _sideChats.update { it + storedId }

    fun releaseSideChat(storedId: String) = _sideChats.update { it - storedId }

    private val _retitled = MutableSharedFlow<Pair<String, String?>>(extraBufferCapacity = 8)

    /** Chats renamed from the list, as (stored id, new title), for a window of its own showing one. */
    val retitled: SharedFlow<Pair<String, String?>> = _retitled.asSharedFlow()

    /** [storedId] was renamed to [title] from the list: the open chat, if it's that one, shows it, and so does any window. */
    fun retitled(storedId: String, title: String?) {
        _session.value?.takeIf { it.state.value.storedSessionId == storedId }?.showTitle(title)
        _retitled.tryEmit(storedId to title)
    }

    private var gateway: GatewayUrl? = null
    private var profile: String? = null
    private var sessionScope: CoroutineScope? = null

    /** Each closed chat's `/btw` and `/bg` cards, by gateway, profile and stored id, to show again when it reopens. */
    private val sideTasks = mutableMapOf<Triple<GatewayUrl, String?, String>, List<ChatMessage.Command>>()

    /** Retain dismissed IDs separately so an empty chat can't evict one with a running card. */
    private val dismissedSideTasks = mutableMapOf<Triple<GatewayUrl, String?, String>, Set<String>>()

    /** Start time (epoch ms) of each running chat left behind, so reopening it continues its elapsed clock. */
    private val runningTurnStarts = mutableMapOf<Triple<GatewayUrl, String?, String>, Long>()

    /**
     * The session for [storedSessionId] on [gateway] and [profile]: the open one when it is already that
     * chat, else a fresh one replacing it. A null [storedSessionId] always starts a new chat, in [cwd] when
     * given (a project's folder).
     */
    fun open(gateway: GatewayUrl, storedSessionId: String?, title: String?, profile: String? = null, cwd: String? = null): ChatSession {
        val current = _session.value
        if (current != null && current.ownerVersion == _ownerVersion.value && storedSessionId != null && this.gateway == gateway && this.profile == profile &&
            current.state.value.storedSessionId == storedSessionId
        ) {
            return current
        }
        stashSideTasks()
        pruneFinishedTurnStarts(gateway)
        closeOpen(clear = false)
        val childScope = CoroutineScope(scope.coroutineContext + SupervisorJob(scope.coroutineContext[Job]))
        this.gateway = gateway
        this.profile = profile
        sessionScope = childScope
        active?.watchProfiles(this, watchedProfilesFor(gateway, profile))
        val key = storedSessionId?.let { Triple(gateway, profile, it) }
        return try {
            ChatSession(
                gateway, storedSessionId, title, connection, sessions, childScope, profile, risks, cwd = cwd, cache = cache,
                sideTasks = key?.let(sideTasks::remove).orEmpty(), startInstruction = startInstruction, ownerVersion = _ownerVersion.value,
                dismissedSideTaskIds = key?.let(dismissedSideTasks::remove).orEmpty(), active = active,
                initialTurnStartedAtMillis = key?.let(runningTurnStarts::get),
                replyThreadJournal = replyThreadJournal,
            )
                .also { chat ->
                    if (cache != null) childScope.launch { cache.indexChatFiles(gateway, profile, chat.state) }
                    chat.start()
                }
                .also { _session.value = it }
        } catch (t: Throwable) {
            _session.value = null
            throw t
        }
    }

    fun chatFiles(gateway: GatewayUrl, profile: String?, id: String) = cache?.chatFiles(gateway, profile, id)

    /** Drops the open chat, e.g. on sign-out, and the side-task cards kept for others: they belonged to that account. */
    fun close() {
        invalidateOwner()
        sideTasks.clear()
        dismissedSideTasks.clear()
        runningTurnStarts.clear()
        active?.unwatchProfiles(this)
        closeOpen()
    }

    /** Keeps the open chat's side-task cards and running turn clock for when it reopens; the oldest chat's go past [KEPT_CHATS]. */
    private fun stashSideTasks() {
        val openGateway = gateway ?: return
        val state = _session.value?.state?.value ?: return
        val storedId = state.storedSessionId ?: return
        // A quick answer can beat the task id onto its card and add a second one; keep the answered card.
        val cards = state.messages.filterIsInstance<ChatMessage.Command>().filter { it.taskId != null }
            .groupBy { it.taskId }.values.map { same -> same.firstOrNull { !it.running } ?: same.first() }
        val key = Triple(openGateway, profile, storedId)
        if (cards.isNotEmpty()) {
            sideTasks[key] = cards
            if (sideTasks.size > KEPT_CHATS) sideTasks.remove(sideTasks.keys.first())
        }
        if (state.dismissedSideTaskIds.isNotEmpty()) {
            dismissedSideTasks[key] = state.dismissedSideTaskIds
            if (dismissedSideTasks.size > KEPT_CHATS) dismissedSideTasks.remove(dismissedSideTasks.keys.first())
        }
        val turnStart = state.turnStartedAtMillis
        if (state.running && turnStart != null) {
            runningTurnStarts.remove(key)
            runningTurnStarts[key] = turnStart
            if (runningTurnStarts.size > KEPT_CHATS) runningTurnStarts.remove(runningTurnStarts.keys.first())
        } else if (state.attachment is Attachment.Attached || state.attachment is Attachment.Failed) {
            // Only clear once this session actually learned it is idle (or failed), not when switched away mid-attach.
            runningTurnStarts.remove(key)
        }
    }

    /** Drops stashed starts for chats the latest live poll already confirmed idle, keeping active profiles watched. */
    private fun pruneFinishedTurnStarts(gateway: GatewayUrl) {
        val live = active?.live?.value ?: return
        val iter = runningTurnStarts.entries.iterator()
        while (iter.hasNext()) {
            val (key, startedAt) = iter.next()
            if (key.first != gateway) continue
            val askedAt = live.askedAtForSession(key.third, key.second)
            if (askedAt > startedAt && live.statuses[key.third]?.running != true) iter.remove()
        }
    }

    /** Open chat's profile plus any profiles with background running chats stashed on [gateway]. */
    private fun watchedProfilesFor(gateway: GatewayUrl, openProfile: String?): Set<String> = buildSet {
        openProfile?.let(::add)
        runningTurnStarts.keys.forEach { (gw, prof, _) -> if (gw == gateway && prof != null) add(prof) }
    }

    private fun closeOpen(clear: Boolean = true) {
        _session.value?.stop()
        sessionScope?.cancel()
        sessionScope = null
        gateway = null
        profile = null
        if (clear) _session.value = null
    }

    private companion object {
        const val KEPT_CHATS = 20
    }
}
