package dev.hermeskotlin.ui.sessions

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.hermeskotlin.core.chat.AgentMessage
import dev.hermeskotlin.core.chat.AttentionTracker
import dev.hermeskotlin.core.chat.InputRequest
import dev.hermeskotlin.core.chat.Waiting
import dev.hermeskotlin.core.chat.readableReplyText
import dev.hermeskotlin.core.connection.ConnectionState
import dev.hermeskotlin.core.connection.GatewayConnection
import dev.hermeskotlin.core.gateway.GatewayUrl
import dev.hermeskotlin.core.network.ApiResult
import dev.hermeskotlin.core.sessions.SEEN_SLACK_SECONDS
import dev.hermeskotlin.core.sessions.SessionListFilter
import dev.hermeskotlin.core.sessions.SessionMessage
import dev.hermeskotlin.core.sessions.SessionSummary
import dev.hermeskotlin.core.sessions.SessionsApi
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Clock

/**
 * The chats other than the one on screen: the Sessions badge, the banner over the chat, Next and the buzz. Reads
 * [sessions]' list (its rows, the gateway and profile it is bound to, and each read of it) and the live statuses;
 * with alerts off there is no watch, only an explicit long press can ask for live status.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class OtherChatsViewModel(
    /** The sidebar's list, shared with it: its rows are the other chats, and coming back may read it again. */
    private val sessions: SessionsViewModel,
    private val api: SessionsApi,
    private val connection: GatewayConnection,
    attention: AttentionTracker,
) : ViewModel() {

    /** Stamps when the list was read and when the watch was left. */
    internal var clock: Clock = Clock.System

    private val liveAttention = attention.liveAttention
    private val waiting = attention.waiting
    private val running = attention.running
    private val requestsByChat = attention.requestsByChat

    /** Whether the chat is on screen with the app in the foreground ([setChatShown]). */
    private val chatShown = MutableStateFlow(false)

    /** Every id the chat on screen goes by: it never counts as another chat. */
    private val openIds = MutableStateFlow<Set<String>>(emptySet())

    /** The bots' chats, which the list doesn't have (they're hidden sessions); waiting and running are filled in here. */
    private val botChats = MutableStateFlow<List<OtherChatRow>>(emptyList())

    /**
     * The list has been read since the chat came on screen, the gateway or profile changed, or the link
     * came back; until then the watch only takes stock, so what the read brings in isn't news.
     */
    private val freshList = MutableStateFlow(false)

    private val watch = OtherChatsWatch()

    /**
     * The recent list as last read, for the other chats. It stands while the archive shows or a list is being
     * read again: neither means the chats went away, and taking them out would drop what was news about them.
     */
    private val recentRows = MutableStateFlow<List<SessionSummary>>(emptyList())

    private val _others = MutableStateFlow(OtherChats())

    /** The chats other than the one on screen, as last worked out while the chat showed. */
    val others: StateFlow<OtherChats> = _others.asStateFlow()

    private val _badge = MutableStateFlow(SessionsBadge())

    /** What the Sessions button shows: chats waiting on the user and replies that are news, not every unread chat. */
    val badge: StateFlow<SessionsBadge> = _badge.asStateFlow()

    private val _banner = MutableStateFlow<OtherChatEvent?>(null)

    /** What newly happened in another chat, for the banner over the chat; null when there's nothing to say. */
    val banner: StateFlow<OtherChatEvent?> = _banner.asStateFlow()

    private val _otherChatEvents = MutableSharedFlow<OtherChatEvent>(extraBufferCapacity = 4)

    /** Each waiting request that newly happens in another chat, once, e.g. to buzz when one starts waiting. */
    val otherChatEvents: SharedFlow<OtherChatEvent> = _otherChatEvents.asSharedFlow()

    /** The chat is on screen with the app in the foreground, as [setChatShown] last said. */
    private var chatOnScreen = false

    /** "Alerts for other chats" is on ([setOtherChats]): off, no automatic watch. */
    private var otherChatsOn = false

    /** The banner is wanted; off, no banner is kept and no reply's text is read for one. */
    private var bannerOn = true

    /** When the list was last read from the gateway (epoch ms), so coming back soon after needn't read it again. */
    private var listReadAt: Long? = null

    private var replyJob: Job? = null
    private val replyWake = Channel<Unit>(Channel.CONFLATED)
    private val pendingReplies = mutableMapOf<String, PendingReply>()
    private val verifiedReplies = mutableMapOf<Pair<String?, String>, ReplyMarker>()

    private fun resetReplyChecks() {
        replyJob?.cancel()
        pendingReplies.clear()
        verifiedReplies.clear()
        while (replyWake.tryReceive().isSuccess) Unit
    }

    /** The recent chats read while the sidebar shows another list, if one is under way. */
    private var recentJob: Job? = null

    /**
     * The user's settings for other chats: [enabled] is the switch for the whole feature, [banner] the strip over
     * the chat. Turned off, what was watched is forgotten, so turning it on again starts afresh.
     */
    fun setOtherChats(enabled: Boolean, banner: Boolean) {
        bannerOn = banner
        if (!banner) {
            resetReplyChecks()
            _banner.value = null
        }
        if (enabled == otherChatsOn) return
        otherChatsOn = enabled
        watchIfShown()
        // After the watch stopped, which marks when it was left: off, there's no time away to count from.
        if (!enabled) {
            watch.clear()
            _others.value = OtherChats()
            _badge.value = SessionsBadge()
            _banner.value = null
            resetReplyChecks()
            recentJob?.cancel()
        }
    }

    /**
     * The chat is on screen with the app in the foreground, or no longer is. Only then (and with
     * [setOtherChats] on) are the other chats watched: that collects the live statuses, so the gateway's live
     * list is polled while the chat shows, not only while the sidebar does (and not at all in the background).
     * Coming back takes stock afresh, so what happened while away shows on the badge but never as a burst of banners.
     */
    fun setChatShown(shown: Boolean) {
        chatOnScreen = shown
        watchIfShown()
    }

    private fun watchIfShown() {
        val shown = chatOnScreen && otherChatsOn
        if (chatShown.value == shown) return
        if (shown) watch.reset() else watch.left(clock.now().toEpochMilliseconds() / 1000.0)
        freshList.value = false
        // The banner stays: a rotation passes through here, and its own timer takes away one gone stale meanwhile.
        chatShown.value = shown
        if (!shown) {
            resetReplyChecks()
            return
        }
        // A list read a moment ago (back from Settings, a plugin page) still holds; an older one is read again,
        // and the watch waits for that read before anything counts as new.
        val readAt = listReadAt
        val connected = connection.state.value is ConnectionState.Connected
        // Only with Recent showing: then each change on the gateway read the recent chats meanwhile. Another list
        // (the archive) read only itself, and the recent chats wait for this read.
        val recent = sessions.state.value.filter == SessionListFilter.Recent
        if (connected && recent && readAt != null && clock.now().toEpochMilliseconds() - readAt < LIST_FRESH_MS) freshList.value = true else sessions.refreshQuietly()
    }

    /**
     * The chat on screen now goes by [ids] (a bot's chat by both of its ids); its banner, if any, goes. It leaves
     * the other chats at once, not after they settle, so the badge and Next don't send the user back to it.
     */
    fun setOpenChat(ids: Set<String>) {
        pendingReplies.keys.removeAll(ids)
        openIds.value = ids
        _banner.update { event -> event?.takeUnless { it.chatId in ids } }
        val others = OtherChats(_others.value.chats.filterKeys { it !in ids })
        _others.value = others
        _badge.value = watch.badge(others)
    }

    /** The bots' chats, from the roster, for the badge and the banner. */
    fun setBotChats(rows: List<OtherChatRow>) {
        botChats.value = rows
    }

    /**
     * Takes away the banner for [event], matched by chat and time.
     */
    fun dismissBanner(event: OtherChatEvent) {
        _banner.update { if (it != null && it.chatId == event.chatId && it.atMillis == event.atMillis) null else it }
    }

    /** The next other chat needing the user: requests oldest first, then replies oldest first; null when none does. */
    fun nextChat(): OtherChat? = watch.queue(_others.value).firstOrNull { it.id !in openIds.value }

    /** With alerts off, check live status only for the gesture and confirmation. Never assume an empty cache is idle. */
    private suspend fun manualReplies(binding: ListBinding): OtherChats? {
        val connected = connection.state.value as? ConnectionState.Connected ?: return null
        if (connected.gateway != binding.gateway.gatewayUrl) return null
        val cutoff = Clock.System.now().toEpochMilliseconds() - 10_000L
        val live = withTimeoutOrNull(4_000L) {
            liveAttention.first { it.sessions.belongsTo(connected.client) && it.sessions.askedAtMillis >= cutoff }
        } ?: return null
        if (connection.state.value !== connected || sessions.binding.value != binding) return null
        fun idle(id: String, profile: String?) = live.sessions.askedAtForSession(id, profile) >= cutoff &&
            id !in live.waiting && live.running[id] != true && id !in requestsByChat.value
        val seen = sessions.seen.value ?: return null
        val rows = recentRows.value.mapNotNull { row ->
            if (!seen.isUnread(row) || !idle(row.id, binding.profile)) return@mapNotNull null
            OtherChatRow(OtherChat(row.id, row.displayTitle, unread = true, activityAt = row.activityAt))
        }
        val bots = botChats.value.filter { row -> row.chat.replied && row.ids.all { idle(it, row.chat.bot) } }
        return OtherChats.of(rows + bots, openIds.value)
    }

    /** Freeze the replies when the prompt opens, not when the user eventually confirms. */
    suspend fun prepareMarkAllRead(onBotRead: (GatewayUrl, String, String, Double?) -> Unit): (() -> Unit)? {
        val binding = sessions.binding.value ?: return null
        val watching = otherChatsOn
        fun valid() = chatOnScreen && sessions.binding.value == binding && otherChatsOn == watching
        suspend fun snapshot() = if (watching) _others.value else manualReplies(binding)
        val replies = snapshot()?.chats?.values?.filter { it.replied } ?: return null
        if (replies.isEmpty() || !valid()) return null
        return {
            viewModelScope.launch {
                if (!valid()) return@launch
                val latest = snapshot() ?: return@launch
                if (!valid()) return@launch
                // A request may already be waiting before the badge catches up.
                fun busy(id: String) = id in openIds.value || id in requestsByChat.value ||
                    (watching && (id in waiting.value || running.value[id] == true))
                val rows = recentRows.value.associateBy { it.id }
                for (chat in replies) {
                    val current = latest.chats[chat.id] ?: continue
                    if (!current.replied || current.bot != chat.bot || current.activityAt != chat.activityAt) continue
                    val profile = chat.bot
                    if (profile != null) {
                        val row = botChats.value.firstOrNull { it.chat.id == chat.id && it.chat.bot == profile } ?: continue
                        fun stillCurrent() = valid() && row in botChats.value &&
                            row.chat.unread && row.chat.activityAt == chat.activityAt && row.ids.none { busy(it) }
                        if (!stillCurrent()) continue
                        val url = binding.gateway.gatewayUrl
                        viewModelScope.launch {
                            val result = api.setUnread(url, chat.id, false, profile, ::stillCurrent)
                            if (result is ApiResult.Success && stillCurrent()) onBotRead(url, profile, chat.id, chat.activityAt)
                        }
                    } else {
                        val row = rows[chat.id] ?: continue
                        if (busy(chat.id) || row.activityAt != chat.activityAt || sessions.seen.value?.isUnread(row) != true) continue
                        // The original row is also what setUnread restores if the gateway refuses the write.
                        sessions.setUnread(row, false)
                    }
                }
            }
        }
    }

    /**
     * How far the listed chat [id] had been read, taken before it counts as read now, as a sidebar tap does,
     * for opening it from elsewhere (the banner, Next). Null when it isn't listed or has nothing new.
     */
    fun openListed(id: String): Double? {
        val state = sessions.state.value
        // The recent rows too: the sidebar may show the archive, and the chat is in the recent list.
        val session = (state.sessions + state.projectSessions.orEmpty() + recentRows.value).firstOrNull { it.id == id } ?: return null
        val readUpTo = sessions.readUpTo(session)
        return readUpTo
    }

    /**
     * Keeps up with the sidebar's list: another gateway or profile starts afresh, each read of it counts as the
     * list read, the list going stale loses that, and the recent rows are kept as last read.
     */
    private fun followList() {
        viewModelScope.launch {
            var last: ListBinding? = null
            sessions.binding.collect { binding ->
                if (binding == null || binding == last) return@collect
                val newGateway = last?.gateway != binding.gateway
                last = binding
                // Another gateway or profile: its chats are other chats, and what was said about the last ones goes.
                watch.clear()
                freshList.value = false
                listReadAt = null
                _others.value = OtherChats()
                _badge.value = SessionsBadge()
                _banner.value = null
                resetReplyChecks()
                recentJob?.cancel()
                recentRows.value = emptyList()
                // Bots are the gateway's, not the profile's: the roster doesn't change with the profile, so nothing would
                // hand them back after a profile switch. Another gateway's roster replaces them as it loads.
                if (newGateway) botChats.value = emptyList()
            }
        }
        viewModelScope.launch {
            sessions.listReads.collect { read ->
                when (read) {
                    is ListRead.Asked -> readRecentAlongside(read)
                    is ListRead.Done -> {
                        // Only the recent list speaks for the other chats: the archive read while the chat is hidden
                        // reads no recent rows, so coming back must read them again.
                        if (read.filter == SessionListFilter.Recent) listReadAt = clock.now().toEpochMilliseconds()
                        freshList.value = true
                    }
                    // Said by the same look at the link that reads the list again once it's back.
                    ListRead.Stale -> {
                        freshList.value = false
                        listReadAt = null
                    }
                }
            }
        }
        viewModelScope.launch {
            // Only the recent list, once read: the archive showing, or the list emptied while it is read again
            // (a filter changed back), shouldn't make every chat leave and come back.
            sessions.state.collect { state ->
                if (state.filter == SessionListFilter.Recent && !state.loading) {
                    recentRows.value = (state.sessions + state.projectSessions.orEmpty()).distinctBy { it.id }
                }
            }
        }
    }

    /**
     * While the sidebar shows another list (the archive), the recent chats are read too, on the same triggers as
     * the list (a change on the gateway, a reconnect, the chat coming back), so a reply in one still reaches the
     * badge, the banner and Next. Only while the chat shows: nothing is read for this in the background. Only the
     * plain recent list; a picked project's chats wait for Recent to show again. The sidebar's state is untouched.
     */
    private fun readRecentAlongside(read: ListRead.Asked) {
        recentJob?.cancel()
        if (read.filter == SessionListFilter.Recent || !chatShown.value) return
        val url = read.gateway
        val profile = read.profile
        recentJob = viewModelScope.launch {
            val limit = recentRows.value.size.coerceIn(SessionsApi.PAGE_SIZE, 100)
            val result = api.list(url, limit = limit, filter = SessionListFilter.Recent, profile = profile)
            if (result !is ApiResult.Success || sessions.binding.value?.let { it.gateway.gatewayUrl to it.profile } != url to profile) return@launch
            // Recent may have come back meanwhile; then its own read speaks for the recent chats.
            if (sessions.state.value.filter == SessionListFilter.Recent) return@launch
            recentRows.value = result.value.sessions
        }
    }

    /** Whether a reconnect (or coming back) has settled: connected, the list read again, and a moment for the live statuses. */
    private val settled = combine(
        chatShown,
        connection.state.map { it is ConnectionState.Connected }.distinctUntilChanged(),
        sessions.binding.map { binding -> binding?.let { it.gateway.gatewayUrl to it.profile } }.distinctUntilChanged(),
    ) { shown, connected, _ ->
        shown && connected
    }.flatMapLatest { live ->
        flow {
            emit(false)
            if (!live) return@flow
            freshList.first { it }
            delay(SETTLE_MS)
            emit(true)
        }
    }

    // After everything the watch reads is set up.
    init {
        followList()
        watchOtherChats()
    }

    @OptIn(FlowPreview::class)
    private fun watchOtherChats() {
        viewModelScope.launch {
            chatShown.flatMapLatest { shown ->
                if (!shown) return@flatMapLatest emptyFlow()
                val chats = sessions.checkedChats(recentRows)
                val listed = combine(chats, waiting, running, requestsByChat) { (rows, unread, pending), waiting, running, requests ->
                    Listed(
                        rows.map { s ->
                            // A slow history read mustn't move the banner's cutoff past the reply it is checking.
                            val prior = if (s.id in pending) _others.value.chats[s.id] else null
                            OtherChatRow(
                                OtherChat(
                                    s.id, s.displayTitle, waiting[s.id], prior?.unread ?: (s.id in unread),
                                    running[s.id] == true, if (prior == null) s.activityAt else prior.activityAt,
                                    requestId = requests[s.id]?.id, readUpTo = prior?.readUpTo ?: unread[s.id],
                                ),
                            )
                        },
                        waiting,
                        running,
                        requests,
                    )
                }
                combine(listed, botChats, openIds, settled) { listed, bots, open, settled ->
                    val botRows = bots.map { row ->
                        row.copy(
                            chat = row.chat.copy(
                                waiting = row.ids.firstNotNullOfOrNull { listed.waiting[it] },
                                running = row.ids.any { listed.running[it] == true },
                                requestId = row.ids.firstNotNullOfOrNull { listed.requests[it]?.id },
                            ),
                        )
                    }
                    OtherChats.of(listed.rows + botRows, open) to settled
                }
                // The list and the live statuses move separately (a turn's end bumps the list before the poll
                // says it stopped): let a change settle, so a turn just starting doesn't read as a reply.
                .debounce(OTHERS_SETTLE_MS)
            }.collect { (others, settled) ->
                _others.value = others
                if (!settled) resetReplyChecks()
                pendingReplies.keys.retainAll(others.chats.filterValues { it.unread }.keys)
                verifiedReplies.keys.removeAll { (_, id) -> id !in others.chats }
                var candidateCount = 0
                val event = watch.update(others, clock.now().toEpochMilliseconds(), settled) { chat, after ->
                    if (bannerOn) {
                        val pending = pendingReplies[chat.id]
                        if (pending == null) {
                            pendingReplies[chat.id] = PendingReply(after)
                        } else {
                            pending.failures = 0
                            pending.nextCheckAtMillis = 0L
                        }
                        candidateCount++
                    }
                }
                _badge.value = watch.badge(others)
                // A banner for something since dealt with (answered, read, archived) goes.
                _banner.update { shown -> shown?.takeIf { others.stillTrue(it) } }
                if (event?.waiting == true) {
                    val shown = event.copy(more = event.more - candidateCount, preview = previewOf(requestsByChat.value[event.chatId]))
                    _otherChatEvents.tryEmit(shown)
                    if (bannerOn) _banner.value = shown
                }
                if (candidateCount > 0 || pendingReplies.keys.any { others.chats[it]?.replied == true }) checkReplies()
            }
        }
    }

    private fun checkReplies() {
        replyWake.trySend(Unit)
        if (replyJob?.isActive == true) return
        val binding = sessions.binding.value ?: return
        val connected = connection.state.value as? ConnectionState.Connected ?: return
        replyJob = viewModelScope.launch {
            fun watching() = sessions.binding.value == binding && connection.state.value === connected &&
                chatShown.value && bannerOn
            while (watching()) {
                while (replyWake.tryReceive().isSuccess) Unit
                val now = clock.now().toEpochMilliseconds()
                val ready = pendingReplies.entries.mapNotNull { (id, candidate) ->
                    val chat = _others.value.chats[id]?.takeIf { it.replied } ?: return@mapNotNull null
                    if (candidate.nextCheckAtMillis > now) return@mapNotNull null
                    chat to candidate
                }
                if (ready.isEmpty()) {
                    val nextAt = pendingReplies.entries
                        .filter { (id, _) -> _others.value.chats[id]?.replied == true }
                        .minOfOrNull { (_, candidate) -> candidate.nextCheckAtMillis }
                        ?: break
                    val waitMs = (nextAt - now).coerceAtLeast(0L)
                    if (waitMs > 0L) withTimeoutOrNull(waitMs) { replyWake.receive() }
                    continue
                }
                val checked = ready.mapNotNull { (chat, candidate) ->
                    checkReply(binding, chat, candidate)
                }
                if (!watching()) return@launch
                val confirmed = checked.mapNotNull { (chat, profile, candidate, reply) ->
                    val current = _others.value.chats[chat.id] ?: return@mapNotNull null
                    if (pendingReplies[chat.id] !== candidate || chat.id in openIds.value || !current.replied) return@mapNotNull null
                    if (current.activityAt != chat.activityAt || current.readUpTo != chat.readUpTo || current.bot != chat.bot) {
                        candidate.nextCheckAtMillis = 0L
                        return@mapNotNull null
                    }
                    pendingReplies.remove(chat.id)
                    reply?.let { (marker, words) ->
                        verifiedReplies[profile to chat.id] = marker
                        OtherChatEvent(chat.id, current.title, OtherChatCall.Reply, chat.bot, preview = previewOf(words)) to chat.activityAt
                    }
                }
                if (_banner.value?.waiting != true) {
                    val lead = confirmed.maxByOrNull { (_, at) -> at ?: 0.0 }?.first
                    if (lead != null) _banner.value = lead.copy(more = confirmed.size - 1, atMillis = clock.now().toEpochMilliseconds())
                }
            }
        }
    }

    private suspend fun checkReply(binding: ListBinding, chat: OtherChat, candidate: PendingReply): CheckedReply? {
        val url = binding.gateway.gatewayUrl
        val profile = chat.bot ?: binding.profile
        fun failed(result: ApiResult<*>): CheckedReply? {
            val retryable = result is ApiResult.Unavailable || result is ApiResult.RateLimited
            if (retryable && ++candidate.failures < REPLY_MAX_FAILED_CHECKS) {
                candidate.nextCheckAtMillis = clock.now().toEpochMilliseconds() + REPLY_RECHECK_MS
                return null
            }
            return CheckedReply(chat, profile, candidate, null)
        }
        var result = api.messages(url, chat.id, limit = REPLY_ROWS, profile = profile, inlineImages = false)
        if (result is ApiResult.Unavailable && candidate.failures == 0) {
            delay(REPLY_RETRY_MS)
            result = api.messages(url, chat.id, limit = REPLY_ROWS, profile = profile, inlineImages = false)
        }
        val page = result as? ApiResult.Success ?: return failed(result)
        // The Bot roster can lag behind a read on another client. The stored session row has the shared watermark.
        val botRead = if (chat.bot != null) {
            val totals = api.totals(url, chat.id, profile)
            (totals as? ApiResult.Success ?: return failed(totals)).value.lastReadAt
        } else null
        val watermark = listOfNotNull(chat.readUpTo, botRead).filter { it.isFinite() && it > 0 }.maxOrNull()
        val cutoff = listOfNotNull(candidate.after, watermark).maxOrNull()
        val last = verifiedReplies[profile to chat.id]
        val reply = page.value.messages.asReversed().firstNotNullOfOrNull { row ->
            if (watermark != null && (row.timestamp ?: Double.NEGATIVE_INFINITY) <= watermark) return@firstNotNullOfOrNull null
            row.bannerText(chat.bot != null)?.takeIf { row.isNewReply(cutoff, last, chat.activityAt) }?.let { ReplyMarker(row) to it }
        }
        return CheckedReply(chat, profile, candidate, reply)
    }

    private fun SessionMessage.isNewReply(after: Double?, last: ReplyMarker?, activityAt: Double?): Boolean {
        if (messageUid != null && messageUid == last?.uid) return false
        if (id != null && last != null && id == last.id && sessionId == last.session) return false
        val at = timestamp
        val cutoff = maxOf(after ?: Double.NEGATIVE_INFINITY, last?.timestamp ?: Double.NEGATIVE_INFINITY)
        if (at != null && cutoff.isFinite() && at > cutoff) return true
        // On a first observation with no earlier boundary, the stored reply must account for the activity itself.
        if (at != null && !cutoff.isFinite() && activityAt != null && at + SEEN_SLACK_SECONDS >= activityAt) return true
        val previousId = last?.id ?: return false
        return (at == null || at == cutoff && last.timestamp == at) &&
            sessionId == last.session && id?.let { it > previousId } == true
    }

    private fun SessionMessage.bannerText(bot: Boolean): String? = when {
        isHidden || stopped -> null
        role == "assistant" && displayKind != "failed_turn" && storedToolCalls.isEmpty() && imageCount > 0 -> readableReplyText() ?: ""
        bot && role == "user" -> AgentMessage.parse(text, requireEnvelope = displayKind == "internal_notification")?.body
        else -> readableReplyText()
    }

    private data class ReplyMarker(val uid: String?, val session: String?, val id: Long?, val timestamp: Double?) {
        constructor(row: SessionMessage) : this(row.messageUid, row.sessionId, row.id, row.timestamp)
    }

    private class PendingReply(val after: Double?) {
        var failures = 0
        var nextCheckAtMillis = 0L
    }

    private data class CheckedReply(
        val chat: OtherChat,
        val profile: String?,
        val candidate: PendingReply,
        val reply: Pair<ReplyMarker, String>?,
    )

    private class Listed(
        val rows: List<OtherChatRow>,
        val waiting: Map<String, Waiting>,
        val running: Map<String, Boolean>,
        val requests: Map<String, InputRequest>,
    )

    private companion object {
        /** A history tail, including tools that may follow the visible reply. */
        const val REPLY_ROWS = 40
        const val REPLY_RETRY_MS = 750L
        const val REPLY_RECHECK_MS = 10_000L
        const val REPLY_MAX_FAILED_CHECKS = 3

        /** After a reconnect's list read, how long the live statuses get to catch up before changes count as news. */
        const val SETTLE_MS = 3_000L

        /** A list read this recently still holds when the chat comes back on screen; an older one is read again. */
        const val LIST_FRESH_MS = 30_000L

        /** How long the other chats must hold still before a change in them counts. */
        const val OTHERS_SETTLE_MS = 1_500L
    }
}
