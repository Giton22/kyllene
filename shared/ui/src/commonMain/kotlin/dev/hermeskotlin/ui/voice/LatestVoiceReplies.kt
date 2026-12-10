package dev.hermeskotlin.ui.voice

import dev.hermeskotlin.core.auth.AuthUser
import dev.hermeskotlin.core.chat.ChatHost
import dev.hermeskotlin.core.chat.ChatSession
import dev.hermeskotlin.core.chat.LatestInput
import dev.hermeskotlin.core.gateway.GatewayUrl
import dev.hermeskotlin.core.voice.readAloudText
import dev.hermeskotlin.core.wear.WatchLater
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.incrementAndFetch
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield

/**
 * Only while the person turned it on ([enabled]; off by default). One latest input for the whole app, the phone's and
 * its watch's ([LatestInput]): while it's a spoken request, every new reply in the chat it went to is read aloud once,
 * on the device it was spoken to. Text sent anywhere keeps them quiet until the next spoken request; text the gateway
 * turns down doesn't count ([textRefused]).
 *
 * - What's read: what [ChatSession.laterTurns] tells of that chat as it happens: a turn the gateway starts there (a
 *   background process or a delegation finishing), a scheduled job's note (it needs the row's `completion_note`
 *   metadata naming cron, as hermes-agent 0.22.6 and later writes it), and the reply to a request of this app's that no
 *   voice is reading (the voice chat or the call ended before it came). Never history, a turn whose start wasn't seen,
 *   tool output, a partial reply, another chat or another account's; each once. Replies wait their turn, one after
 *   another, however long the one before takes.
 * - Opening another chat, a draft or reconnecting isn't input. When the screen or the watch lets the chat go, it's
 *   followed in a session of its own ([reopen]) until the screen or the watch opens it again. Signing out, another
 *   account or profile, another gateway, or someone else's prompt in the chat ends it.
 * - On the phone, with the profile's live voice off: read as Read aloud reads a reply (the gateway's voice, the same
 *   player). Out of sight it plays while the connection keeps the app up, with the media notification when Android lets
 *   that service start. Live on ([talksLive]): told in a call going on in the chat; otherwise a live call is opened in
 *   the chat to tell it, which hangs up after [quietEndMs] with nobody speaking. Only once no other voice has the
 *   microphone or the speaker.
 * - On the watch ([WatchLater.tellLater]): shown there and voiced by the gateway when the watch reads replies aloud,
 *   once its own ask or call is over. Live on: told in the watch's call going on in the chat; with none, the watch is
 *   asked to open one there ([WatchLater.callForLater]), which tells it and hangs up after [quietEndMs] of quiet; when
 *   no call comes within a minute (a locked watch, say), it's shown and voiced there as without live voice.
 * - Text, the switch turned off or the end of the chat's following stop what's due, on the phone and, for what was told
 *   to the watch and hasn't begun to sound there, on the watch ([WatchLater.hushLater]); a reading or a call already
 *   sounding is left to its own controls.
 */
@OptIn(ExperimentalAtomicApi::class)
class LatestVoiceReplies(
    /** Reads and calls for it, and nothing else: no screen's voice, so no chat on screen is needed. */
    private val voice: VoiceController,
    /** The thread [voice] is driven on (the main one), for as long as the app runs. */
    private val scope: CoroutineScope,
    /** The person's opt-in (Settings › Voice › Read background results aloud): off, nothing is armed or read. */
    private val enabled: StateFlow<Boolean>,
    /** The gateway's verified account, or null when it can't say; a reply is read only on the one that asked. */
    private val account: suspend (GatewayUrl) -> String? = { null },
    /** Whether the gateway's profile talks live (GPT-Live) and this phone can place the call. */
    private val talksLive: suspend (GatewayUrl, String?) -> Boolean = { _, _ -> false },
    /** The watch's side, where there is one: its chat, whether it's busy, and how a reply is told there. */
    private val watch: () -> WatchLater? = { null },
    /** The app's open chat, and the account and profile it's under. */
    private val host: ChatHost? = null,
    /** A session of its own for the stored chat on this gateway and profile, or null when the gateway isn't that one. */
    private val reopen: (GatewayUrl, String, String?) -> OwnChat? = { _, _, _ -> null },
    /** How long a due reply waits for another voice to let go. */
    private val busyWaitMs: Long = BUSY_WAIT_MS,
    /** How long a call opened to tell a reply stays up with nobody speaking. */
    private val quietEndMs: Long = QUIET_END_MS,
    /** What became of each reply, and of each armed chat that went off; for tests and diagnostics. */
    private val onOutcome: (Outcome) -> Unit = {},
) : LatestInput {
    /**
     * How a reply, or the armed chat, ended. [Told]: said in a call, or sent to the watch. [Called]: a live call opened
     * (on the phone, or by the watch when asked) to tell it. [Refused]: it couldn't start.
     */
    enum class Outcome { Off, Silenced, NoWords, Busy, Refused, Read, Told, Called }

    /** A session this opened itself to follow its chat, and how it's let go for good. */
    class OwnChat(val session: ChatSession, val close: () -> Unit)

    private class Armed(val gateway: GatewayUrl, val profile: String?, val watch: String?, val owner: Long?) {
        /** The account that asked, once the gateway has said; null: it couldn't say. */
        val account = CompletableDeferred<String?>()
        /** It was said in a live call on its watch, not in an ask: the watch's ask voice doesn't read its reply. */
        @kotlin.concurrent.Volatile var inWatchCall = false
        /** The session the chat is followed in now. */
        @kotlin.concurrent.Volatile var chat: ChatSession? = null
        /** A session this opened itself to follow the chat; closed when it's let go. */
        var own: OwnChat? = null
        /** Following the chat. */
        var work: Job? = null
        /** The replies due or being read: all end with it. */
        val dues = SupervisorJob()
        /** Replies already taken, so one told twice is read once. Only on [scope]'s thread. */
        val told = ArrayDeque<String>()
        /** Sessions followed so far: a legacy gateway's turn is known only by its place in the session telling it. */
        var follows = 0
    }

    /**
     * [entry], armed by the spoken request [order] (where it stands among the inputs). Replaced whole, never changed in
     * place, so taking the slot is one step that a reply coming at that moment sees either side of.
     */
    private class Slot(val entry: Armed, val order: Long)

    /** The latest text [text], the latest text's place before it, and the chat it let go: given back if it's turned down. */
    private class Refusable(val text: Long, val textBefore: Long, val ended: Slot?)

    /** Inputs, voice and text, in the order this app took them. */
    private val inputs = AtomicLong(0L)
    /** The latest text's place among the inputs: nothing spoken before it is read. */
    private val lastText = AtomicLong(0L)
    /** The one armed chat; null: nothing is read. */
    private val slot = AtomicReference<Slot?>(null)
    /** What the latest text changed, until the gateway has taken it or turned it down ([textRefused]). */
    private val refusable = AtomicReference<Refusable?>(null)
    /** One reply at a time. */
    private val reading = Mutex()

    init {
        scope.launch { enabled.collect { on -> if (!on) release(slot.load()?.entry) } }
    }

    /** The session the armed chat is followed in, or null; for tests and diagnostics. */
    val armedChat: ChatSession? get() = slot.load()?.entry?.chat

    override fun voiceInput(): Long = inputs.incrementAndFetch()

    override fun voiceSent(order: Long, chat: ChatSession, gateway: GatewayUrl, profile: String?, watch: String?) {
        while (true) {
            if (lastText.load() > order) return
            val held = slot.load()
            if (held != null && held.order > order) return
            val entry = held?.entry
            // The same chat, spoken to on the same device: it stays armed, so a reply waiting for the speaker is still read.
            if (entry != null && entry.watch == watch && entry.gateway == gateway && entry.profile == profile && entry.chat?.let { same(it, chat) } == true) {
                // In one step: an input taken on another thread meanwhile has this look again.
                if (slot.compareAndSet(held, Slot(entry, order))) {
                    entry.inWatchCall = watch != null && VoicedChats.call(chat, watch) != null
                    return
                }
                continue
            }
            if (!enabled.value) return release(entry)
            return arm(chat, gateway, profile, watch, order)
        }
    }

    override fun textInput(): Long {
        val order = inputs.incrementAndFetch()
        // Only ever forward: text told on another thread a moment later may have taken its place first.
        var before = lastText.load()
        while (before < order && !lastText.compareAndSet(before, order)) before = lastText.load()
        // Not a chat armed by a request spoken since, on another thread.
        val ended = releaseBefore(order)
        if (before < order) refusable.store(Refusable(order, before, ended))
        // Nor what a watch was told and hasn't begun to say.
        watch()?.hushLater()
        return order
    }

    /**
     * The gateway turned down the text [order]: it's as if it wasn't sent, and the chat it let go is armed again for what
     * comes from now on, unless text was sent or a request spoken since. What it stopped stays stopped.
     */
    override fun textRefused(order: Long) {
        val refused = refusable.load()?.takeIf { it.text == order } ?: return
        if (!refusable.compareAndSet(refused, null) || !lastText.compareAndSet(order, refused.textBefore)) return
        val ended = refused.ended ?: return
        val chat = ended.entry.chat ?: return
        if (!enabled.value || ended.entry.owner != host?.ownerVersion?.value) return
        arm(chat, ended.entry.gateway, ended.entry.profile, ended.entry.watch, ended.order)
    }

    /** Empties the slot of [entry]. */
    private fun release(entry: Armed?) {
        while (entry != null) {
            val held = slot.load()
            if (held?.entry !== entry) return
            if (slot.compareAndSet(held, null)) return letGo(entry)
        }
    }

    /** Empties the slot of a chat armed by a request older than [order]; what it held, or null. */
    private fun releaseBefore(order: Long): Slot? {
        while (true) {
            val held = slot.load() ?: return null
            if (held.order >= order) return null
            if (slot.compareAndSet(held, null)) {
                letGo(held.entry)
                return held
            }
        }
    }

    /** What [entry] was due to read ends with it, and so does its following; a reading or a call already going doesn't. */
    private fun letGo(entry: Armed) {
        onOutcome(Outcome.Off)
        entry.dues.cancel()
        // What its watch was told and hasn't begun to say doesn't, there either.
        if (entry.watch != null) watch()?.hushLater()
        entry.work?.cancel()
        entry.own?.let { own ->
            scope.launch {
                // A call opened there to tell a reply still runs in that session: it goes once the call is over.
                VoicedChats.changes.first { !VoicedChats.voices(own.session) }
                own.close()
            }
        }
    }

    /** Still turned on, the armed chat, and no text since its spoken request. */
    private fun live(entry: Armed): Boolean {
        val held = slot.load()
        return enabled.value && held?.entry === entry && lastText.load() < held.order
    }

    /** Arms [chat] at once, on the account and profile it was spoken under; from any thread. */
    private fun arm(chat: ChatSession, gateway: GatewayUrl, profile: String?, watch: String?, order: Long) {
        val entry = Armed(gateway, profile, watch, host?.ownerVersion?.value).also {
            it.chat = chat
            it.inWatchCall = watch != null && VoicedChats.call(chat, watch) != null
        }
        val armed = Slot(entry, order)
        while (true) {
            val held = slot.load()
            if (lastText.load() > order || held != null && held.order > order) return
            if (slot.compareAndSet(held, armed)) {
                held?.entry?.let(::letGo)
                break
            }
        }
        // Subscribed before this returns: only what happens in the chat from now on, a reply that comes while the
        // gateway is asked who is signed in included.
        val work = scope.launch(start = CoroutineStart.UNDISPATCHED) { follow(entry, chat) }
        entry.work = work
        // Let go meanwhile: its following goes too.
        if (slot.load()?.entry !== entry) work.cancel()
        // An account the gateway doesn't name is never the one that asked. Out of reach a moment: asked again until it
        // says (a reply meanwhile waits for it).
        scope.launch(entry.dues) {
            val account = accountWhenTold(gateway)
            entry.account.complete(account)
            if (account == null) release(entry)
        }
        if (!live(entry)) release(entry)
    }

    /** Follows the chat wherever it's open, until it can't be followed or someone else speaks in it. */
    private suspend fun follow(entry: Armed, first: ChatSession) {
        // Signing out, another account or profile: what was asked under it is over, wherever the chat is followed.
        val owner = entry.owner
        val ownerChanged = if (host != null && owner != null) scope.launch { host.ownerVersion.first { it != owner }; release(entry) } else null
        try {
            var chat: ChatSession? = first
            while (chat != null && live(entry)) {
                entry.chat = chat
                if (!followIn(entry, chat)) break
                chat = next(entry, chat)
            }
            release(entry)
        } finally {
            ownerChanged?.cancel()
        }
    }

    /** Takes [chat]'s replies until it closes (true) or someone else's input comes in it (false). */
    private suspend fun followIn(entry: Armed, chat: ChatSession): Boolean = coroutineScope {
        val follow = ++entry.follows
        // Opened again on the screen or the watch: followed there, and this one's own session goes.
        val back = if (chat === entry.own?.session) launch {
            combine(host?.session ?: flowOf(null), watch()?.session ?: flowOf(null)) { a, b -> listOf(a, b) }
                .first { open -> open.any { it != null && it !== chat && !it.stopped && same(it, chat) } }
            chat.stop()
        } else null
        var closed = true
        chat.laterTurns.onSubscription { if (chat.stopped) emit(ChatSession.LaterTurn.Closed) }.takeWhile { turn ->
            when (turn) {
                ChatSession.LaterTurn.Closed -> false
                ChatSession.LaterTurn.OtherInput -> {
                    closed = false
                    false
                }
                is ChatSession.LaterTurn.Final -> {
                    take(entry, chat, turn, if (turn.identity.startsWith(LEGACY)) "$follow:${turn.identity}" else turn.identity)
                    true
                }
            }
        }.collect()
        back?.cancel()
        closed
    }

    private fun take(entry: Armed, chat: ChatSession, turn: ChatSession.LaterTurn.Final, key: String) {
        if (!live(entry)) return
        if (key in entry.told) return
        entry.told.addLast(key)
        while (entry.told.size > TOLD_KEPT) entry.told.removeFirst()
        if (turn.own) {
            val node = entry.watch
            val alreadyVoiced = if (node == null) {
                VoicedChats.voices(chat, null) || watch()?.let { relay ->
                    // The watch ask still reads its reply after a clarification answered on the phone.
                    val watchChat = relay.session.value
                    relay.asking.value && watchChat != null && same(chat, watchChat) && !VoicedChats.watchCall(chat)
                } == true
            } else {
                VoicedChats.call(chat, node) != null || watch()?.session?.value === chat && !entry.inWatchCall
            }
            if (alreadyVoiced) return
        }
        scope.launch(entry.dues) { onOutcome(due(entry, chat, turn)) }
    }

    /**
     * Where the chat is followed once [closed] let it go: its session on the screen or the watch, or one of its own on
     * the same gateway and profile. Null when it can't be: signed out, another account or profile, another gateway.
     */
    private suspend fun next(entry: Armed, closed: ChatSession): ChatSession? {
        if (closed === entry.own?.session) {
            entry.own?.close()
            entry.own = null
        }
        if (host != null && entry.owner != null && host.ownerVersion.value != entry.owner) return null
        val storedId = closed.state.value.storedSessionId ?: return null
        // A chat opened in its place settles first.
        yield()
        // A turn seen starting there and still going is told where the chat is followed next, when it ends.
        listOfNotNull(host?.session?.value, watch()?.session?.value)
            .firstOrNull { !it.stopped && it.gateway == entry.gateway && it.profile == entry.profile && it.state.value.storedSessionId == storedId }
            ?.let {
                closed.handLaterStartsTo(it)
                return it
            }
        val own = reopen(entry.gateway, storedId, entry.profile) ?: return null
        entry.own = own
        closed.handLaterStartsTo(own.session)
        // Let go while it opened: its session goes with it.
        if (!live(entry)) own.close()
        return own.session
    }

    /** Each reply in its turn, however long the one before takes. */
    private suspend fun due(entry: Armed, chat: ChatSession, turn: ChatSession.LaterTurn.Final): Outcome {
        if (readAloudText(turn.body).isEmpty()) return Outcome.NoWords
        return reading.withLock { deliver(entry, chat, turn) }
    }

    private suspend fun deliver(entry: Armed, chat: ChatSession, turn: ChatSession.LaterTurn.Final): Outcome {
        if (!live(entry)) return Outcome.Silenced
        // Calls that ended before their voice was up, so it never got the reply: not told in again. One whose voice had
        // only its start leaves the rest to be told.
        val failed = ArrayList<LiveConversation>()
        var rest = turn
        fun callIn(node: String?) = VoicedChats.call(chat, node)?.takeIf { call -> failed.none { it === call } }
        callIn(entry.watch)?.let { call ->
            tellInCall(entry, call, rest) { rest = it }?.let { return it }
            failed += call
        }
        val talks = talksLive(entry.gateway, entry.profile)
        val node = entry.watch
        if (node != null) {
            val relay = watch() ?: return Outcome.Refused
            withTimeoutOrNull(busyWaitMs) { relay.busy.first { !it } } ?: return Outcome.Busy
            callIn(node)?.let { call ->
                tellInCall(entry, call, rest) { rest = it }?.let { return it }
                failed += call
            }
            if (!stillAsked(entry)) return Outcome.Silenced
            // A call there that couldn't take it: shown and voiced as without live voice.
            if (talks && failed.isEmpty()) return callOnWatch(entry, relay, node, chat, rest)
            return tellOnWatch(entry, relay, node, chat, rest)
        }
        // Only once no other voice has the microphone or the speaker, and this one's last reading or call is over; a call
        // started in the chat meanwhile takes it. Looked at again once the gateway has said who is signed in. A call that
        // couldn't take it (none could be made, or it ended before its voice was up or had it all): read the ordinary way.
        var live = talks && failed.isEmpty()
        while (true) {
            withTimeoutOrNull(busyWaitMs) { while (callIn(null) == null && voiceBusy()) delay(BUSY_POLL_MS) } ?: return Outcome.Busy
            val call = callIn(null)
            if (call != null) {
                tellInCall(entry, call, rest) { rest = it }?.let { return it }
                failed += call
                live = false
                continue
            }
            if (!stillAsked(entry)) return Outcome.Silenced
            if (voiceBusy()) continue
            if (!live) break
            rest = callAndTell(entry, chat, rest) ?: return if (live(entry)) Outcome.Called else Outcome.Silenced
            live = false
        }
        voice.readAloud(rest.identity, rest.body, entry.gateway, entry.profile)
        if (voice.reading.value.key != turn.identity) return Outcome.Refused
        // One after another: the next waits for this one to end. Let go once it sounded, it plays on; let go before (text
        // sent while its voice was being made), it doesn't start. Another voice taking the speaker stops it itself (a voice
        // chat, Read aloud by hand); one taking the microphone (dictation) stops it here.
        var sounded = false
        try {
            coroutineScope {
                val sounding = launch {
                    voice.sounding.first { it }
                    sounded = true
                }
                val taken = launch {
                    VoiceUse.byOthers(voice).first { it }
                    if (voice.reading.value.key == turn.identity) voice.stopReading()
                }
                voice.reading.first { it.key != turn.identity }
                sounding.cancel()
                taken.cancel()
            }
        } finally {
            if (!sounded && voice.reading.value.key == turn.identity) voice.stopReading()
        }
        return Outcome.Read
    }

    /** Another voice has the microphone or the speaker, or this one's reading or call isn't over. */
    private fun voiceBusy(): Boolean = VoiceUse.byOthersNow(voice) || voice.anotherReading || VoiceChats.on ||
        voice.reading.value.key != null || voice.chat.value.phase != VoicePhase.Off

    /**
     * Live voice on the watch with no call up: the watch is asked to open one in the chat (its call screen comes on and
     * calls, as when the person starts one, and the watch hangs it up once quiet); the reply is told there once it's up.
     */
    private suspend fun callOnWatch(entry: Armed, relay: WatchLater, node: String, chat: ChatSession, turn: ChatSession.LaterTurn.Final): Outcome {
        val storedId = chat.state.value.storedSessionId ?: return Outcome.Refused
        if (!relay.callForLater(node, storedId, chat.state.value.title, entry.gateway, entry.profile)) return Outcome.Refused
        // The watch didn't call (locked, no microphone permission or notifications, its screen never opened): told
        // there as without live voice instead.
        val call = withTimeoutOrNull(WATCH_CALL_UP_MS) {
            VoicedChats.changes.first { VoicedChats.call(chat, node) != null }
            VoicedChats.call(chat, node)
        } ?: return tellOnWatch(entry, relay, node, chat, turn)
        // Told once its voice is up; one that ended before (its setup failed) leaves it, or what its voice didn't have,
        // to be shown and voiced there.
        val left = toldIn(entry, call, turn) ?: return if (live(entry)) Outcome.Called else Outcome.Silenced
        return tellOnWatch(entry, relay, node, chat, left)
    }

    /** Shown on watch [node] and voiced there by the gateway when it reads aloud, once its own ask is over. */
    private suspend fun tellOnWatch(entry: Armed, relay: WatchLater, node: String, chat: ChatSession, turn: ChatSession.LaterTurn.Final): Outcome {
        withTimeoutOrNull(busyWaitMs) { relay.busy.first { !it } } ?: return Outcome.Busy
        if (!live(entry) || !stillAsked(entry)) return Outcome.Silenced
        return if (relay.tellLater(node, chat.state.value.storedSessionId, turn.body, entry.gateway, entry.profile) { live(entry) }) Outcome.Told else Outcome.Refused
    }

    /**
     * Told in [call] going on in the chat once its voice is up; null when it ended before, so it's told another way: all
     * of it, or what its voice didn't have, given to [rest].
     */
    private suspend fun tellInCall(entry: Armed, call: LiveConversation, turn: ChatSession.LaterTurn.Final, rest: (ChatSession.LaterTurn.Final) -> Unit): Outcome? {
        if (!stillAsked(entry)) return Outcome.Silenced
        val left = toldIn(entry, call, turn) ?: return if (live(entry)) Outcome.Told else Outcome.Silenced
        rest(left)
        return null
    }

    /**
     * Hands [turn] to [call], unless something newer comes first, and waits until its voice has it: null then; otherwise
     * what's left to tell another way, when the call ended before its voice had it all (only what it didn't have), or it
     * didn't come up within [LIVE_TOLD_MS] (then it's not told there late either).
     */
    private suspend fun toldIn(entry: Armed, call: LiveConversation, turn: ChatSession.LaterTurn.Final): ChatSession.LaterTurn.Final? {
        val claim = ReportClaim()
        var unsaid: String? = null
        val report = LiveReport(turn.body, { live(entry) && claim.take() }, untold = { unsaid = it })
        if (claim.settle(withTimeoutOrNull(LIVE_TOLD_MS) { call.report(report).await() })) return null
        return unsaid?.let { turn.copy(body = it) } ?: turn
    }

    /** Opens a live call in [chat] to tell [turn] and waits until its voice has it, as [toldIn]; [turn] when none could be made. */
    private suspend fun callAndTell(entry: Armed, chat: ChatSession, turn: ChatSession.LaterTurn.Final): ChatSession.LaterTurn.Final? {
        val claim = ReportClaim()
        val told = CompletableDeferred<Boolean>()
        var unsaid: String? = null
        voice.startChat(
            chat, entry.gateway, entry.profile, report = turn.body, endWhenQuietMs = quietEndMs,
            reportWanted = { live(entry) && claim.take() }, reportTold = told, reportUntold = { unsaid = it },
        )
        if (claim.settle(withTimeoutOrNull(LIVE_TOLD_MS) { told.await() })) return null
        return unsaid?.let { turn.copy(body = it) } ?: turn
    }

    /**
     * Who has a reply handed to a call: the call, when its voice takes it, or what waits for it, when it gives up on it
     * after [LIVE_TOLD_MS]. Never both, so a reply given up on isn't told in the call late as well.
     */
    private class ReportClaim {
        private val state = AtomicInt(OPEN)

        /** The call takes it: false when it was given up on. */
        fun take(): Boolean = state.compareAndSet(OPEN, TAKEN) || state.load() == TAKEN

        /** [result] of the wait, or null when it timed out: then given up on, unless the call took it just now. */
        fun settle(result: Boolean?): Boolean = result ?: !state.compareAndSet(OPEN, GIVEN_UP)

        private companion object {
            const val OPEN = 0
            const val TAKEN = 1
            const val GIVEN_UP = 2
        }
    }

    /**
     * Still the account that asked, and still armed; asked right before a reply goes out. Another account, or none,
     * ends the armed chat: the first account coming back doesn't bring it back.
     */
    private suspend fun stillAsked(entry: Armed): Boolean {
        val asked = entry.account.await()
        // Not known now (the gateway out of reach a moment): this one isn't read, and the chat stays armed.
        val now = try { account(entry.gateway) } catch (e: CancellationException) { throw e } catch (_: Exception) { return false }
        if (asked == null || now != asked) {
            release(entry)
            return false
        }
        return live(entry)
    }

    /** The account signed in to [gateway] once the gateway can say; null when it names none. */
    private suspend fun accountWhenTold(gateway: GatewayUrl): String? {
        while (true) {
            try {
                return account(gateway)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                delay(ACCOUNT_AGAIN_MS)
            }
        }
    }

    /** The same stored chat on the same gateway and profile, whichever session has it open. */
    private fun same(a: ChatSession, b: ChatSession): Boolean {
        if (a === b) return true
        val id = a.state.value.storedSessionId ?: return false
        return a.gateway == b.gateway && a.profile == b.profile && id == b.state.value.storedSessionId
    }

    companion object {
        const val BUSY_WAIT_MS = 10 * 60_000L
        /** A call opened to tell a reply hangs up after this long with nobody speaking (the product spec's default). */
        const val QUIET_END_MS = 10_000L
        /** How long a call's voice may take to have a reply handed to it: its own 30 s to come up, and setting up. */
        private const val LIVE_TOLD_MS = 90_000L
        /** How long the watch gets to bring its call screen up and connect a call asked of it. */
        private const val WATCH_CALL_UP_MS = 60_000L
        private const val BUSY_POLL_MS = 250L
        private const val ACCOUNT_AGAIN_MS = 5_000L
        private const val TOLD_KEPT = 64
        private const val LEGACY = "legacy:"

        /**
         * An account as the gateway says it (`GET /api/auth/me`: `provider` and `user_id`, both needed); null when it
         * doesn't say.
         */
        fun accountOf(user: AuthUser?): String? {
            val provider = user?.provider?.takeIf { it.isNotBlank() } ?: return null
            val id = user.userId?.takeIf { it.isNotBlank() } ?: return null
            return "$provider\u0000$id"
        }
    }
}
