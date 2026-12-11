package dev.hermeskotlin.wear

import android.content.Context
import android.os.SystemClock
import androidx.wear.tiles.TileService
import com.google.android.gms.wearable.CapabilityClient
import com.google.android.gms.wearable.Node
import com.google.android.gms.wearable.Wearable
import dev.hermeskotlin.wearlink.LaterCall
import dev.hermeskotlin.wearlink.LaterHush
import dev.hermeskotlin.wearlink.WatchSpeaks
import dev.hermeskotlin.wearlink.CALL_EVENT_TYPES
import dev.hermeskotlin.wearlink.InOrder
import dev.hermeskotlin.wearlink.CallEnd
import dev.hermeskotlin.wearlink.CallEvents
import dev.hermeskotlin.wearlink.CallPhase
import dev.hermeskotlin.wearlink.CallPicture
import dev.hermeskotlin.wearlink.CallStart
import dev.hermeskotlin.wearlink.CallUpdate
import dev.hermeskotlin.wearlink.ChatList
import dev.hermeskotlin.wearlink.ChatListRequest
import dev.hermeskotlin.wearlink.HistoryRequest
import dev.hermeskotlin.wearlink.HistoryPage
import dev.hermeskotlin.wearlink.HistoryPager
import dev.hermeskotlin.wearlink.shouldLoadHistory
import dev.hermeskotlin.wearlink.PhoneStatus
import dev.hermeskotlin.wearlink.PhoneStatusRequest
import dev.hermeskotlin.wearlink.RecordedAsk
import dev.hermeskotlin.wearlink.ReplyPhase
import dev.hermeskotlin.wearlink.ReplySpeech
import dev.hermeskotlin.wearlink.ReplyUpdate
import dev.hermeskotlin.wearlink.RingEnd
import dev.hermeskotlin.wearlink.RingOn
import dev.hermeskotlin.wearlink.WatchRing
import dev.hermeskotlin.wearlink.WatchAsk
import dev.hermeskotlin.wearlink.WatchScope
import dev.hermeskotlin.wearlink.WatchChat
import dev.hermeskotlin.wearlink.WatchBot
import dev.hermeskotlin.wearlink.WatchStop
import dev.hermeskotlin.wearlink.WearCapabilities
import dev.hermeskotlin.wearlink.WearJson
import dev.hermeskotlin.wearlink.WearPaths
import dev.hermeskotlin.wearlink.DefaultCallTarget
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.util.UUID

/** One ask and where its turn stands: [asked] is what was typed or recognized here (null until the phone transcribes). */
data class WatchTurn(val askId: String, val asked: String?, val update: ReplyUpdate) {
    val running: Boolean get() = update.phase != ReplyPhase.Done && update.phase != ReplyPhase.Failed
    val said: String? get() = asked ?: update.heard
}

enum class CallStage {
    /** Opening the microphone and making the offer. */
    Starting,

    /** The phone is getting the voice model's answer, then the call connects. */
    Connecting,
    Live,
    Ended,
}

/**
 * A live voice call and where it stands: [caption] the latest words (the voice's when [captionIsVoice]), [thinking]
 * while Hermes works on a request ([working]: the tool), [speaking] while the voice talks, [level] your voice.
 */
data class WatchCallState(
    val id: String,
    val stage: CallStage,
    val caption: String? = null,
    val captionIsVoice: Boolean = false,
    val thinking: Boolean = false,
    val working: String? = null,
    val error: String? = null,
    val muted: Boolean = false,
    val speaking: Boolean = false,
    val level: Float = 0f,
    /** When it went live, on [android.os.SystemClock.elapsedRealtime], for the time on the call. */
    val liveSince: Long? = null,
    val scope: WatchScope? = null,
    val picture: CallPicture? = null,
) {
    val active: Boolean get() = stage != CallStage.Ended
}

/** How the phone stands, for what the watch can offer. */
enum class PhoneState {
    Unknown,

    /** No phone is connected to the watch. */
    NotConnected,

    /** A phone is connected, but without Herald (or with one too old to answer). */
    NoHerald,

    /** Herald is there, signed in to no gateway. */
    SignedOut,

    /** Herald is signed in, but not connected to its gateway right now; an ask waits for it a little. */
    Reconnecting,

    /** Herald gave up on its gateway (a setting or the server is wrong); asking won't help until that's fixed. */
    Unreachable,

    Ready,
}

/**
 * The watch's side of the companion: it sends what's asked to Herald on the phone, and turns what comes back into
 * [turn], [chats] and [phone]. It lives as long as the app, so updates that arrive with the screen off (through
 * [WatchListenerService]) are there when it's looked at again.
 *
 * In a debug build on a watch with no phone at all (an emulator not paired), [FakePhone] answers instead.
 */
class WatchLink(
    private val context: Context,
    private val store: WatchStore,
    private val speech: SpeechOut,
    private val scope: CoroutineScope,
    private val rings: WatchRings,
) {
    private val messages = Wearable.getMessageClient(context)
    private val channels = Wearable.getChannelClient(context)
    private val capabilities = Wearable.getCapabilityClient(context)
    private val nodes = Wearable.getNodeClient(context)
    /** One of the watch's own lines, in its language, for what the link tells the screen. */
    private fun say(id: Int): String = context.getString(id)
    private val notConnected get() = say(R.string.wear_phone_not_connected_detail)

    private val fake = if (BuildConfig.DEBUG) FakePhone(scope) { path, data -> onMessage(path, data) } else null

    private val _turn = MutableStateFlow<WatchTurn?>(null)
    val turn: StateFlow<WatchTurn?> = _turn.asStateFlow()

    private val _chats = MutableStateFlow<ChatList?>(null)
    val chats: StateFlow<ChatList?> = _chats.asStateFlow()

    private val historyPager = HistoryPager()
    private val _history = MutableStateFlow<HistoryPage?>(null)
    val history: StateFlow<HistoryPage?> = _history.asStateFlow()
    private val _historyLoading = MutableStateFlow(false)
    val historyLoading: StateFlow<Boolean> = _historyLoading.asStateFlow()
    private var historyJob: Job? = null
    private var historySupported = false
    private var historyOperation: String? = null

    private fun clearHistory() {
        historyOperation = null
        historyJob?.cancel()
        historyPager.reset()
        _history.value = null
        _historyLoading.value = false
    }

    private fun matchHistorySelection() {
        val choice = store.chat.value
        if (historyPager.select(choice.scope, choice.id, choice.botProfile)) clearHistory()
    }

    fun loadHistory(onEntry: Boolean) {
        matchHistorySelection()
        if (_history.value.shouldLoadHistory(onEntry)) readHistory(replacePending = onEntry)
    }

    /** Reloads the saved transcript; no ask, call or speech request is sent. */
    fun readHistory(older: Boolean = false, replacePending: Boolean = false) {
        matchHistorySelection()
        if (_historyLoading.value && !replacePending) return
        historyPager.cancelPending()
        historyJob?.cancel()
        val operation = UUID.randomUUID().toString()
        historyOperation = operation
        historyJob = scope.launch(main) {
            _historyLoading.value = true
            try {
                if (!profileChecked && !synchronizeProfile()) {
                    // Say why even before a first page: the screen would otherwise only offer Refresh.
                    val choice = store.chat.value
                    val here = choice.scope ?: store.phoneScope ?: WatchScope("")
                    _history.value = _history.value?.copy(error = notConnected, failureCode = null)
                        ?: HistoryPage(HistoryRequest("", here, store.phoneScope ?: here, choice.id, choice.botProfile), error = notConnected)
                    return@launch
                }
                val choice = store.chat.value
                val owner = choice.scope ?: return@launch
                val browsing = store.phoneScope ?: return@launch
                val offset = if (older) _history.value?.nextOffset ?: return@launch else 0
                val request = HistoryRequest(UUID.randomUUID().toString(), owner, browsing, choice.id, choice.botProfile, offset)
                historyPager.begin(request)
                _history.value = historyPager.page
                if (!historySupported) {
                    receiveHistory(HistoryPage(request, error = say(R.string.wear_history_update)))
                    return@launch
                }
                val problem = send(WearPaths.HISTORY, WearJson.encode(request)) { historyPager.loading && store.chat.value == choice }
                if (problem != null) receiveHistory(HistoryPage(request, error = problem))
                else {
                    delay(30_000)
                    receiveHistory(HistoryPage(request, error = say(R.string.wear_history_timeout)))
                }
            } finally {
                if (historyOperation == operation) _historyLoading.value = false
            }
        }
    }

    private fun receiveHistory(page: HistoryPage) {
        val choice = store.chat.value
        if (!profileChecked || page.request.scope != choice.scope || page.request.browserScope != store.phoneScope ||
            page.request.botProfile != choice.botProfile || page.request.chatId != choice.id) return
        if (historyPager.accept(page)) {
            _history.value = historyPager.page
            _historyLoading.value = false
        }
    }

    private val _phone = MutableStateFlow(PhoneState.Unknown)
    val phone: StateFlow<PhoneState> = _phone.asStateFlow()

    private val _liveVoice = MutableStateFlow(false)
    @Volatile private var botChats = false

    /** The phone's gateway talks live, so the watch can hold a voice call instead of sending what it heard. */
    val liveVoice: StateFlow<Boolean> = _liveVoice.asStateFlow()

    private val _call = MutableStateFlow<WatchCallState?>(null)
    val call: StateFlow<WatchCallState?> = _call.asStateFlow()

    // The call's state is the main thread's alone: the screen, the phone's messages and the call itself meet there.
    private val main = Dispatchers.Main.immediate

    /** Replies that came later while the one before was still speaking; each plays once that one is done. */
    private val laterWaiting = LaterReplies()

    /** The later reply whose voice was heard out last: the next waiting no longer waits on it. */
    @Volatile private var heardOut: String? = null

    /** Later replies hushed ([LaterHush]): up to which, for each phone app start. Any thread. */
    private val hushedLater = java.util.concurrent.ConcurrentHashMap<Long, Long>()

    init {
        // The phone voices a reply that comes later only for a watch that reads aloud: told it now and whenever it changes.
        scope.launch(main) {
            store.speak.collect { reportSpeaks() }
        }
        scope.launch(main) {
            var speakingFor: String? = null
            speech.speaking.collect { speaking ->
                if (speaking) {
                    speakingFor = _turn.value?.askId
                } else {
                    heardOut = speakingFor
                    playWaitingLater()
                }
            }
        }
    }

    /**
     * The next reply waiting, now that the voice is quiet: on screen first, so a clip that comes now follows it, then its
     * voice that came meanwhile. One with no voice to play makes way for the next at once.
     */
    private fun playWaitingLater() {
        while (true) {
            val next = laterWaiting.first() ?: return
            onReply(next.update)
            val askId = next.update.askId
            val clips = laterWaiting.take(askId)
            val plays = _turn.value?.askId == askId && askId != silenced && store.speak.value
            if (plays) clips.forEach { speech.clip(askId, it.index, it.count, it.mimeType, it.bytes) }
            // Its voice still coming: the next waits for it to end.
            if (plays && (clips.isNotEmpty() || next.update.speech == ReplySpeech.Coming)) {
                laterVoiceDue(askId)
                return
            }
        }
    }

    private fun laterHushed(askId: String): Boolean = isLaterHushed(askId, hushedLater)

    /**
     * Text was sent (or the chat stopped being read): later replies waiting, and one on screen whose voice hasn't begun,
     * don't sound, and a call asked for to tell one doesn't open. What's sounding plays on. Main thread.
     */
    private fun hushLater(hush: LaterHush) {
        hushedLater.merge(hush.base, hush.upTo) { a, b -> maxOf(a, b) }
        laterWaiting.drop(::laterHushed)
        rings.forgetLaterCalls { laterHushed(it.removePrefix(WearPaths.LATER_CALL_ID_PREFIX)) }
        val now = _turn.value ?: return
        if (now.update.unasked && laterHushed(now.askId) && speech.soundingFor != now.askId) {
            silenced = now.askId
            speech.stop()
        }
    }

    /** Hushed, and not the one already sounding (which plays on, its clips still coming in). */
    private fun laterHushedQuiet(askId: String): Boolean = laterHushed(askId) && speech.soundingFor != askId

    /** The voice of later reply [askId] should start soon; should none of it come, the next waiting isn't held for good. */
    private fun laterVoiceDue(askId: String) {
        scope.launch(main) {
            delay(LATER_VOICE_WITHIN_MS)
            if (!speech.speaking.value && _turn.value?.askId == askId) playWaitingLater()
        }
    }

    /**
     * Hangs the call just started up on its own once all is quiet for [quietMs]: nobody spoke (no new caption), the
     * voice made no sound here and Hermes isn't at work; counted from when the call is live. One that doesn't go live
     * within [LATER_CALL_UP_MS] hangs up too.
     */
    fun endWhenQuiet(quietMs: Long) {
        val id = _call.value?.id ?: return
        scope.launch(main) {
            var quiet = 0L
            var waited = 0L
            var caption: String? = null
            while (true) {
                val now = _call.value ?: return@launch
                if (now.id != id || !now.active) return@launch
                if (now.stage != CallStage.Live) {
                    waited += CALL_POLL_MS
                    if (waited >= LATER_CALL_UP_MS) return@launch endCall()
                } else {
                    quiet = if (now.speaking || now.thinking || now.caption != caption) 0 else quiet + CALL_POLL_MS
                    caption = now.caption
                    if (quiet >= quietMs) return@launch endCall()
                }
                delay(CALL_POLL_MS)
            }
        }
    }
    private var watchCall: WatchCall? = null
    private var callJob: Job? = null
    private var callUpdateSeq = 0
    private var callEventsSeq = 0
    private var callSends = InOrder<CallEvents> {}
    private var callSendGap: Job? = null

    private var watchdog: Job? = null
    private var askJob: Job? = null
    private val _profileReset = MutableStateFlow(0L)
    val profileReset: StateFlow<Long> = _profileReset.asStateFlow()
    @Volatile private var phoneNode: String? = store.phoneNode
    private var statusRequest: Pair<String, CompletableDeferred<Boolean>>? = null
    private var latestStatus: String? = null
    private var listRequest: String? = null
    private var profileChecked = false
    private var profileSync = false

    /** Checks the phone's browsing profile before the watch uses its remembered selection. */
    suspend fun synchronizeProfile(): Boolean = withContext(main) {
        statusRequest?.let { return@withContext it.second.await() }
        val id = UUID.randomUUID().toString()
        val waiting = CompletableDeferred<Boolean>()
        statusRequest = id to waiting
        latestStatus = id
        // profileChecked stays as it is: the screen checks every 30 s, and a page asked for before that must still
        // land. A changed profile resets the watch (resetProfile), which clears what came from the old one.
        scope.launch(main) {
            try {
                val chat = store.chat.value
                val problem = send(WearPaths.STATUS, WearJson.encode(
                    PhoneStatusRequest(chat.botProfile, id, chat.scope, store.accent.value?.revision),
                )) { statusRequest?.first == id }
                // Checked in: whether it reads aloud is told again if the phone hasn't heard it yet.
                if (problem == null) scope.launch(main) { reportSpeaks() }
                if (problem != null) {
                    if (statusRequest?.first == id) {
                        profileChecked = false
                        _chats.value = null
                    }
                } else if (withTimeoutOrNull(20_000) { waiting.await() } == null && statusRequest?.first == id) {
                    profileChecked = false
                    _phone.value = PhoneState.NoHerald
                    _chats.value = null
                }
            } finally {
                if (statusRequest?.first == id) statusRequest = null
                waiting.complete(false)
            }
        }
        waiting.await()
    }

    private fun resetProfile(next: WatchScope?) {
        clearHistory()
        stop()
        endCall()
        dismissCall()
        watchdog?.cancel()
        _turn.value = null
        _liveVoice.value = false
        _chats.value = null
        listRequest = null
        store.setChat(null, null, scope = next)
        store.phoneScope = next
        store.phoneNode = phoneNode
        _profileReset.value++
    }

    /** The ask whose voice was stopped here: its clips still arriving are dropped. */
    @Volatile private var silenced: String? = null

    /** Sends what was said or typed; with [audio], the phone has the gateway transcribe it first. */
    fun ask(text: String?, audio: ByteArray? = null, audioType: String? = null, typed: Boolean = false) {
        // [typed]: typed rather than said; without it, [text] is what the speech recognizer heard.
        laterWaiting.clear()
        speech.stop()
        dismissCall()
        val id = UUID.randomUUID().toString()
        val chat = store.chat.value
        val ask = WatchAsk(id, text.orEmpty().trim(), chat.id, speak = store.speak.value && speech.canPlay(), audioType = audioType, botProfile = chat.botProfile, scope = chat.scope, typed = typed)
        _turn.value = WatchTurn(id, text?.trim(), ReplyUpdate(id, if (audio != null) ReplyPhase.Transcribing else ReplyPhase.Sending, chatId = chat.id, title = chat.title))
        if (chat.botProfile != null && !botChats) return fail(id, say(R.string.wear_update_for_bots))
        val generation = _profileReset.value
        askJob?.cancel()
        askJob = scope.launch(main) {
            if (!synchronizeProfile()) return@launch fail(id, notConnected)
            if (generation != _profileReset.value || _turn.value?.askId != id) return@launch
            if (chat.scope != null && !profileSync) return@launch fail(id, say(R.string.wear_update_for_profiles))
            val bot = chat.botProfile != null
            val sent = if (audio != null) stream(WearPaths.recordingPath(id, bot), RecordedAsk.write(ask, audio)) { generation == _profileReset.value && profileChecked && _turn.value?.askId == id }
                else send(if (bot) WearPaths.BOT_ASK else WearPaths.ASK, WearJson.encode(ask)) { generation == _profileReset.value && profileChecked && _turn.value?.askId == id }
            if (sent != null) fail(id, sent)
        }
        watchdog?.cancel()
        watchdog = scope.launch {
            delay(ANSWER_WITHIN_MS)
            val now = _turn.value
            if (now != null && now.askId == id && now.update.seq == 0 && now.running) {
                _phone.value = PhoneState.NoHerald
                fail(id, NO_HERALD.text(context))
            }
        }
    }

    /** Stops the running turn, and the voice reading a reply. */
    fun stop() {
        askJob?.cancel()
        quiet()
        val now = _turn.value ?: return
        if (!now.running) return
        // The phone stops telling once it stops the turn: what came so far stays as the reply.
        _turn.update { it?.takeIf { t -> t.askId == now.askId }?.copy(update = now.update.copy(phase = ReplyPhase.Done, activity = null)) ?: it }
    }

    /**
     * Silences the reply: what plays stops, and clips still on their way are dropped. The phone is told while it
     * may still be making them, so it stops (and lets its connection go).
     */
    fun quiet() {
        laterWaiting.clear()
        speech.stop()
        val now = _turn.value ?: return
        silenced = now.askId
        if (now.running || now.update.speech == ReplySpeech.Coming) {
            scope.launch { send(WearPaths.STOP, WearJson.encode(WatchStop(now.askId))) }
        }
    }

    /**
     * Starts a live voice call in the chat: the watch makes the WebRTC call, the phone gets the voice model's
     * answer and runs the conversation. Needs the microphone permission.
     */
    private var defaultRequest: Pair<String, CompletableDeferred<DefaultCallTarget>>? = null
    private var resolvedDefault: String? = null

    suspend fun resolveDefaultCall(): DefaultCallTarget {
        if (!synchronizeProfile()) return DefaultCallTarget("", error = notConnected)
        if (!profileSync) return DefaultCallTarget("", error = say(R.string.wear_update_for_profiles))
        endCall()
        dismissCall()
        val id = UUID.randomUUID().toString()
        val waiting = CompletableDeferred<DefaultCallTarget>()
        defaultRequest = id to waiting
        return try {
            send(WearPaths.DEFAULT_CALL, WearJson.encode(id))?.let { return DefaultCallTarget(id, error = it) }
            val result = withTimeout(20_000) { waiting.await() }
            val owner = result.scope
            if (result.error == null && (owner == null || owner.gateway != store.phoneScope?.gateway || result.botProfile != null && owner.profile != result.botProfile)) {
                return DefaultCallTarget(id, error = say(R.string.wear_call_target_changed))
            }
            if (result.error == null) {
                store.setChat(result.chatId, result.title, result.botProfile, result.scope)
                matchHistorySelection()
                resolvedDefault = id
            }
            result
        } finally {
            if (defaultRequest?.first == id) defaultRequest = null
        }
    }

    private fun cancelDefault() {
        defaultRequest?.second?.cancel()
        defaultRequest = null
        resolvedDefault = null
    }

    private var pendingScopedRing: String? = null
    private var pendingScopedCall: String? = null

    fun startCall(defaultRequestId: String? = null, ring: WatchRing? = null) {
        if (ring != null && pendingScopedRing != ring.requestId) return
        if (_call.value?.active == true) {
            ring?.let { cancelScopedPickup(it.requestId) }
            return
        }
        quiet()
        val id = UUID.randomUUID().toString()
        callUpdateSeq = 0
        callEventsSeq = 0
        callSends = InOrder { batch -> watchCall?.let { call -> batch.events.forEach(call::send) } }
        _turn.value = null
        _call.value = WatchCallState(id, CallStage.Starting)
        if (ring != null) pendingScopedCall = id
        val chat = if (ring == null) store.chat.value else WatchChatChoice(ring.chatId, ring.title, scope = ring.scope)
        if (defaultRequestId != null && resolvedDefault != defaultRequestId) return finishCall(id, say(R.string.wear_default_call_target_changed))
        if (defaultRequestId == null && chat.botProfile != null && !botChats) return finishCall(id, say(R.string.wear_update_for_bot_calls))
        val generation = _profileReset.value
        callJob = scope.launch(main) {
            if (!synchronizeProfile()) return@launch finishCall(id, notConnected)
            if (generation != _profileReset.value || _call.value?.id != id) return@launch
            if (chat.scope != null && !profileSync) return@launch finishCall(id, say(R.string.wear_update_for_profiles))
            if (ring != null) {
                if (chat.scope?.gateway != store.phoneScope?.gateway) return@launch finishCall(id, say(R.string.wear_call_start_failed))
                store.setChat(chat.id, chat.title, scope = chat.scope)
                matchHistorySelection()
            }
            val ringing = launch { ringCall(defaultRequestId) { playCallRingback(context) } }
            val call = WatchCall(context)
            watchCall = call
            try {
                val offer = call.offer()
                if (generation != _profileReset.value || _call.value?.id != id) return@launch
                val path = when {
                    ring != null -> WearPaths.SCOPED_CALL_START
                    defaultRequestId != null -> WearPaths.DEFAULT_CALL_START
                    chat.botProfile != null -> WearPaths.BOT_CALL_START
                    else -> WearPaths.CALL_START
                }
                val start = CallStart(id, chat.id, offer, chat.botProfile, defaultRequestId, chat.scope, ring?.requestId)
                send(path, WearJson.encode(start)) { generation == _profileReset.value && profileChecked && _call.value?.id == id }?.let { return@launch finishCall(id, it) }
                if (pendingScopedCall == id) {
                    pendingScopedRing = null
                    pendingScopedCall = null
                }
                _call.update { if (it?.id == id && it.stage == CallStage.Starting) it.copy(stage = CallStage.Connecting) else it }
                launch {
                    delay(ANSWER_WITHIN_MS)
                    if (_call.value?.id == id && callUpdateSeq == 0) {
                        _phone.value = PhoneState.NoHerald
                        finishCall(id, NO_HERALD.text(context))
                    }
                }
                launch {
                    while (true) {
                        val speaking = call.speaking()
                        if (speaking) ringing.cancel()
                        _call.update { if (it?.id == id) it.copy(speaking = speaking, level = if (it.muted || speaking) 0f else call.micLevel()) else it }
                        delay(CALL_POLL_MS)
                    }
                }
                // The phone ends a call it no longer hears from: it's told the watch is still there.
                launch {
                    while (true) {
                        delay(HEARTBEAT_MS)
                        send(WearPaths.CALL_EVENTS, WearJson.encode(CallEvents(id, ++callEventsSeq, emptyList())))
                    }
                }
                forwardEvents(id, call, ringing)
                ringing.cancel()
                // The channel closed. When the phone ended it ("stop" said), its word is on the way; else it dropped.
                delay(DROP_GRACE_MS)
                if (_call.value?.let { it.id == id && it.active } == true) {
                    send(WearPaths.CALL_END, WearJson.encode(CallEnd(id)))
                    finishCall(id, say(R.string.wear_call_dropped))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                finishCall(id, e.message ?: say(R.string.wear_call_start_failed))
            } finally {
                ringing.cancel()
            }
        }
    }

    /**
     * Picks up the ring for [requestId]: the phone stops ringing, and the watch talks in its chat from now on. The
     * call itself is started by the screen that holds it ([startCall]). Null once it's no longer ringing.
     */
    fun answerRing(requestId: String): WatchRing? {
        val ring = rings.stop(requestId) ?: return null
        if (ring.scope != null) {
            pendingScopedRing?.let(::cancelScopedPickup)
            pendingScopedRing = requestId
            reportRingEnd(RingEnd(requestId, answered = true, claiming = true)) { pendingScopedRing == requestId }
        } else {
            store.setChat(ring.chatId, ring.title, scope = store.phoneScope?.let { WatchScope(it.gateway) })
            matchHistorySelection()
            reportRingEnd(RingEnd(requestId, answered = true))
        }
        return ring
    }

    /** Setup stopped before an offer went out: release the reservation even though the watch is silent. */
    fun cancelScopedPickup(requestId: String) {
        if (pendingScopedRing != requestId) return
        pendingScopedRing = null
        pendingScopedCall = null
        reportRingEnd(RingEnd(requestId))
    }

    private fun reportRingEnd(end: RingEnd, current: () -> Boolean = { true }) {
        val message = WearJson.encode(end)
        scope.launch(main) {
            // Retry a failed delivery while the same pickup is current.
            repeat(ANSWER_TRIES) {
                if (!current() || send(WearPaths.RING_END, message, current) == null) return@launch
                delay(ANSWER_AGAIN_MS)
            }
        }
    }

    /** Declines the ring for [requestId]: it stops here and on the phone, where the question waits as a notification. */
    fun declineRing(requestId: String) {
        rings.stop(requestId)
        if (pendingScopedRing == requestId) cancelScopedPickup(requestId)
        else scope.launch { send(WearPaths.RING_END, WearJson.encode(RingEnd(requestId))) }
    }

    /** Hangs up. */
    fun endCall() {
        cancelDefault()
        val now = _call.value?.takeIf { it.active } ?: return
        scope.launch { send(WearPaths.CALL_END, WearJson.encode(CallEnd(now.id))) }
        finishCall(now.id, null)
    }

    /** Turns the microphone off or on in the call, and tells the voice model so it doesn't wait on you. */
    fun toggleMute() {
        val now = _call.value?.takeIf { it.stage == CallStage.Live } ?: return
        val muted = !now.muted
        watchCall?.setMuted(muted)
        watchCall?.send(muteEvent(UUID.randomUUID().toString(), muted))
        _call.update { if (it?.id == now.id) it.copy(muted = muted, level = 0f) else it }
    }

    /** Puts away an ended call, and what went wrong in it. */
    fun dismissCall() {
        _call.update { if (it?.active == false) null else it }
    }

    /** What the voice model sends on the event channel goes to the phone, gathered a moment, the kinds it acts on. */
    private suspend fun forwardEvents(id: String, call: WatchCall, ringing: Job) {
        while (true) {
            val first = call.events.receiveCatching().getOrNull() ?: return
            if (endsRingback(eventType(first))) ringing.cancel()
            delay(EVENT_GATHER_MS)
            val batch = mutableListOf(first)
            while (true) batch += call.events.tryReceive().getOrNull() ?: break
            if (batch.any { endsRingback(eventType(it)) }) ringing.cancel()
            val wanted = batch.filter { eventType(it) in CALL_EVENT_TYPES }
            if (wanted.isNotEmpty()) send(WearPaths.CALL_EVENTS, WearJson.encode(CallEvents(id, ++callEventsSeq, wanted)))
        }
    }

    private fun finishCall(id: String, error: String?) {
        // Once: a call already over keeps how it ended, not what failed in it after.
        if (_call.value?.let { it.id == id && it.active } != true) return
        if (pendingScopedCall == id) pendingScopedRing?.let(::cancelScopedPickup)
        watchCall?.close()
        watchCall = null
        _call.update { if (it?.id == id) it.copy(stage = CallStage.Ended, picture = null, error = error, speaking = false, level = 0f, thinking = false, working = null) else it }
        // Something went wrong: what the phone can do may have changed (live voice gone, signed out).
        if (error != null) refreshPhone()
        callSendGap?.cancel()
        callJob?.cancel()
        callJob = null
    }

    private fun onCallUpdate(update: CallUpdate) {
        val now = _call.value ?: return
        // Only the call on screen, and never an older update over a newer one.
        if (update.callId != now.id || !now.active || update.seq <= callUpdateSeq) return
        callUpdateSeq = update.seq
        _phone.value = PhoneState.Ready
        update.chatId?.let { store.adoptChat(it, update.title ?: store.chat.value.title, update.scope) }
        matchHistorySelection()
        store.setStats(update.model, update.contextPercent)
        if (update.phase == CallPhase.Ended) {
            finishCall(now.id, update.error)
            return
        }
        // The phone repeats it until it hears from the call; the call takes the first.
        update.answerSdp?.let { sdp ->
            scope.launch(main) {
                try {
                    watchCall?.answer(sdp)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // Hung up meanwhile: the failure is only the call closing under it.
                    if (_call.value?.let { it.id == now.id && it.active } != true) return@launch
                    send(WearPaths.CALL_END, WearJson.encode(CallEnd(now.id)))
                    finishCall(now.id, e.message ?: say(R.string.wear_call_no_connect))
                }
            }
        }
        _call.update {
            if (it?.id != now.id || !it.active) it
            else it.copy(
                scope = update.scope ?: it.scope,
                stage = if (update.phase == CallPhase.Live) CallStage.Live else it.stage,
                liveSince = it.liveSince ?: SystemClock.elapsedRealtime().takeIf { update.phase == CallPhase.Live },
                caption = update.caption ?: it.caption,
                captionIsVoice = if (update.caption != null) update.captionIsVoice else it.captionIsVoice,
                thinking = update.thinking,
                working = update.working,
                error = update.error,
            )
        }
    }

    /** What Herald says to the voice model, in the order it was said, though messages may overtake each other. */
    private fun onCallSend(events: CallEvents) {
        val now = _call.value ?: return
        if (events.callId != now.id || !now.active) return
        val order = callSends
        order.add(events.seq, events)
        if (order.waiting && callSendGap?.isActive != true) callSendGap = scope.launch(main) { order.skipGaps() }
    }

    /**
     * A reply from the phone: one that came later waits while the one before still speaks, or while the voice of a later
     * reply on screen is still coming (its first clip may be on its way).
     */
    private fun receiveReply(update: ReplyUpdate) {
        // Hushed before it came: it doesn't show or sound. One for another gateway than the phone's now isn't for here.
        if (update.unasked && (laterHushedQuiet(update.askId) || update.scope?.gateway?.let { it != store.phoneScope?.gateway } == true)) return
        val now = _turn.value
        val voiceDue = now != null && now.askId != silenced && store.speak.value && now.askId != heardOut
        if (laterWaits(now, update, laterWaiting.holds(update.askId), speech.speaking.value, voiceDue)) {
            laterWaiting.hold(update)
            if (!speech.speaking.value && now != null) laterVoiceDue(now.askId)
            return
        }
        onReply(update)
        // Taken at once: clips of it that came before it play now.
        if (update.unasked) playEarly(update.askId)
    }

    /** The clips of later reply [askId] that came before it, once it's the one on screen. Main thread. */
    private fun playEarly(askId: String) {
        if (_turn.value?.askId != askId) return
        val clips = laterWaiting.takeEarly(askId)
        if (askId != silenced && store.speak.value) clips.forEach { speech.clip(askId, it.index, it.count, it.mimeType, it.bytes) }
    }

    fun newChat() {
        clearHistory()
        cancelDefault()
        speech.stop()
        // A call talks in its chat: another one hangs it up.
        endCall()
        dismissCall()
        store.setChat(null, null, scope = store.phoneScope.takeIf { profileSync && profileChecked })
        _liveVoice.value = false
        refreshPhone()
        _turn.value = null
    }

    fun pickChat(chat: WatchChat) {
        clearHistory()
        cancelDefault()
        speech.stop()
        if (chat.id != store.chat.value.id || store.chat.value.botProfile != null || _chats.value?.scope != store.chat.value.scope) endCall()
        dismissCall()
        store.setChat(chat.id, chat.title, scope = _chats.value?.scope)
        _liveVoice.value = false
        refreshPhone()
        _turn.value = null
    }

    fun pickBot(bot: WatchBot) {
        clearHistory()
        cancelDefault()
        speech.stop()
        if (bot.profile != store.chat.value.botProfile || _chats.value?.scope?.copy(profile = bot.profile) != store.chat.value.scope) endCall()
        dismissCall()
        store.setChat(null, bot.title, bot.profile, _chats.value?.scope?.copy(profile = bot.profile))
        _liveVoice.value = false
        refreshPhone()
        _turn.value = null
    }

    fun refreshChats() {
        scope.launch(main) {
            if (!profileChecked && !synchronizeProfile()) {
                _chats.value = ChatList(error = notConnected, botError = notConnected)
                return@launch
            }
            val id = UUID.randomUUID().toString()
            listRequest = id
            send(WearPaths.CHATS, WearJson.encode(ChatListRequest(id))) { profileChecked && listRequest == id }?.let {
                if (listRequest == id) _chats.value = ChatList(error = it, botError = it)
            }
        }
    }

    fun refreshPhone() {
        scope.launch(main) { synchronizeProfile() }
    }

    /** A message from the selected phone, or the debug fake phone. */
    fun onMessage(path: String, data: ByteArray, sourceNode: String? = null) {
        scope.launch(main) {
            if (sourceNode != null && sourceNode != phoneNode) {
                // None known yet (just updated) or another phone paired since: the reachable phone is taken, and its
                // profile is checked again before the watch's remembered chat is used. A ring then still rings.
                if (sourceNode != phoneNow()) return@launch
                if (phoneNode != sourceNode) {
                    phoneNode = sourceNode
                    profileChecked = false
                    // Later replies, and their clips, came from the phone before.
                    laterWaiting.clear()
                    clearHistory()
                    HeraldWatch.of(context).callDisplay.bindPhone(sourceNode)
                }
            }
            when (path) {
                WearPaths.PROFILE_CHANGED -> {
                    clearHistory()
                    profileChecked = false
                    statusRequest?.second?.complete(false)
                    statusRequest = null
                    synchronizeProfile()
                }
                WearPaths.DEFAULT_CALL -> WearJson.decode<DefaultCallTarget>(data)?.let { target ->
                    defaultRequest?.takeIf { it.first == target.requestId }?.second?.complete(target)
                }
                WearPaths.HISTORY -> WearJson.decode<HistoryPage>(data)?.let(::receiveHistory)
                WearPaths.REPLY -> WearJson.decode<ReplyUpdate>(data)?.let(::receiveReply)
                // Live voice and no call up: one is opened in that chat to tell a reply that came there later.
                WearPaths.LATER_CALL -> WearJson.decode<LaterCall>(data)?.let {
                    if (_call.value?.active != true && !laterHushed(it.id.removePrefix(WearPaths.LATER_CALL_ID_PREFIX))) rings.openLaterCall(it)
                }
                WearPaths.LATER_HUSH -> WearJson.decode<LaterHush>(data)?.let(::hushLater)
                WearPaths.CHATS -> WearJson.decode<ChatList>(data)?.let {
                    if (!profileChecked) return@let
                    if (profileSync) {
                        if (it.requestId != listRequest) return@let
                        if (it.scope != store.phoneScope) {
                            if (it.scope == null && (it.error != null || it.botError != null)) {
                                _chats.value = it.copy(chats = emptyList(), bots = emptyList())
                            }
                            refreshPhone()
                        } else _chats.value = it
                    } else if (it.requestId == null || it.requestId == listRequest) _chats.value = it
                }
                WearPaths.CALL_UPDATE -> WearJson.decode<CallUpdate>(data)?.let(::onCallUpdate)
                WearPaths.CALL_PICTURE -> if (data.size <= CallPicture.MAX_IMAGE_BYTES * 4 / 3 + 2_048) {
                    WearJson.decode<CallPicture>(data)?.let { picture ->
                        _call.update {
                            if (it?.active == true && picture.canReceiveFor(it.id, it.scope, store.phoneScope?.gateway)
                            ) it.copy(picture = picture) else it
                        }
                    }
                }
                WearPaths.CALL_SEND -> WearJson.decode<CallEvents>(data)?.let(::onCallSend)
                // Not over a call already on: the question is asked there anyway, and it waits on the phone.
                // On a call it doesn't ring over it: the phone, told nothing, rings on and shows its own call here.
                WearPaths.RING, WearPaths.SCOPED_RING -> WearJson.decode<WatchRing>(data)?.let {
                    if ((path == WearPaths.SCOPED_RING) != (it.scope != null)) return@let
                    if (_call.value?.active != true && rings.ring(it)) {
                        scope.launch { send(WearPaths.RING_ON, WearJson.encode(RingOn(it.requestId))) }
                    }
                }
                WearPaths.RING_END -> WearJson.decode<RingEnd>(data)?.let { rings.stop(it.requestId) }
                WearPaths.STATUS -> WearJson.decode<PhoneStatus>(data)?.let { status ->
                    if (status.accent?.let(store::setAccent) == true) TileService.getUpdater(context).requestUpdate(AskTileService::class.java)
                    val pending = statusRequest
                    if (status.requestId != latestStatus && (status.profileSync || status.requestId != null)) return@let
                    if (pending == null && (!profileChecked || status.activeScope != store.phoneScope)) return@let
                    profileSync = status.profileSync
                    val valid = status.signedIn && (!profileSync || status.activeScope != null)
                    if (valid && (store.phoneNode != phoneNode || store.phoneScope != status.activeScope)) resetProfile(status.activeScope)
                    else if (!valid && (store.phoneScope != null || store.chat.value.id != null || store.chat.value.botProfile != null || store.chat.value.scope != null || _chats.value != null)) resetProfile(null)
                    profileChecked = valid
                    botChats = status.botChats
                    historySupported = status.history
                    if (status.botProfile == store.chat.value.botProfile && (store.chat.value.scope == null || status.scope == store.chat.value.scope)) status.liveVoice?.let { _liveVoice.value = it }
                    _phone.value = when {
                        !status.signedIn -> PhoneState.SignedOut
                        status.connected -> PhoneState.Ready
                        status.failed -> PhoneState.Unreachable
                        else -> PhoneState.Reconnecting
                    }
                    pending?.second?.complete(valid)
                    if (valid && _chats.value == null) refreshChats()
                    if (valid && profileSync && store.chat.value.scope != null && status.scope != store.chat.value.scope) {
                        // The reset replaced the conversation whose voice capability was checked.
                        if (statusRequest?.first == status.requestId) statusRequest = null
                        refreshPhone()
                    }
                }
            }
        }
    }

    /** A clip of the reply's voice. */
    fun onSpeech(path: String, bytes: ByteArray, sourceNode: String? = null) {
        if (sourceNode != null && sourceNode != phoneNode) return
        val clip = WearPaths.parseSpeech(path) ?: return
        if (laterHushedQuiet(clip.askId)) return
        // A reply waiting its turn keeps its voice for then; so does one that hasn't come yet.
        val held = LaterReplies.Clip(clip.index, clip.count, clip.mimeType, bytes)
        if (laterWaiting.clip(clip.askId, held)) return
        if (clipComesEarly(clip.askId, _turn.value?.askId)) {
            laterWaiting.early(clip.askId, held)
            // The reply may have gone on screen meanwhile, on the main thread: it takes what came early then.
            scope.launch(main) { playEarly(clip.askId) }
            return
        }
        val now = _turn.value ?: return
        if (clip.askId != now.askId || clip.askId == silenced || !store.speak.value) return
        scope.launch(main) {
            if ((sourceNode == null || sourceNode == phoneNode) && _turn.value?.askId == clip.askId && clip.askId != silenced) speech.clip(clip.askId, clip.index, clip.count, clip.mimeType, bytes)
        }
    }

    private fun onReply(update: ReplyUpdate) {
        var taken = false
        _turn.update { now ->
            val next = nextTurn(now, update)
            taken = next != null
            next ?: now
        }
        if (!taken) return
        _phone.value = PhoneState.Ready
        // One that came unasked leaves the watch on the chat it's on.
        if (!update.unasked) {
            update.chatId?.let { store.adoptChat(it, update.title ?: store.chat.value.title, update.scope) }
            matchHistorySelection()
            store.setStats(update.model, update.contextPercent)
        }
        if (update.phase == ReplyPhase.Done) {
            if (update.text.isNotBlank()) {
                store.lastReply = update.text
                TileService.getUpdater(context).requestUpdate(AskTileService::class.java)
            }
            if (update.speech == ReplySpeech.Unavailable && update.askId != silenced && store.speak.value && update.text.isNotBlank()) {
                if (_turn.value?.askId == update.askId) speech.say(update.askId, spokenText(update.text))
            }
        }
    }

    private fun fail(askId: String, message: String) {
        _turn.update { now ->
            if (now == null || now.askId != askId || !now.running) now else now.copy(update = now.update.copy(phase = ReplyPhase.Failed, error = message, activity = null))
        }
    }

    /** Sends a message to Herald on the phone; null when it went, else what to tell the person. */
    private suspend fun send(path: String, data: ByteArray, current: () -> Boolean = { true }): String? = reach(path, data, current) { node ->
        messages.sendMessage(node, path, data).await()
    }

    private suspend fun stream(path: String, data: ByteArray, current: () -> Boolean = { true }): String? = reach(path, data, current) { node ->
        val channel = channels.openChannel(node, path).await()
        try {
            val output = channels.getOutputStream(channel).await()
            if (!current()) return@reach
            withContext(Dispatchers.IO) { output.use { it.write(data) } }
        } finally {
            channels.close(channel)
        }
    }

    /** Runs [block] with Herald's phone node; [path] and [data] go to the fake phone when it stands in. */
    private suspend fun reach(path: String, data: ByteArray, current: () -> Boolean = { true }, block: suspend (String) -> Unit): String? {
        return try {
            val node = reachablePhone()
            if (!current()) return say(R.string.wear_profile_changed_short)
            if (node == null) {
                if (fake != null) {
                    phoneNode = "debug-fake"
                    _phone.value = PhoneState.Ready
                    fake.receive(path, data)
                    return null
                }
                _phone.value = PhoneState.NotConnected
                return notConnected
            }
            if (path != WearPaths.STATUS && phoneNode != null && phoneNode != node.id) { profileChecked = false; return say(R.string.wear_phone_changed) }
            phoneNode = node.id
            HeraldWatch.of(context).callDisplay.bindPhone(node.id)
            block(node.id)
            null
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            say(R.string.wear_phone_unreachable_short)
        }
    }

    /** The phone Herald talks to now. */
    private suspend fun reachablePhone(): Node? {
        val phone = capabilities.getCapability(WearCapabilities.PHONE, CapabilityClient.FILTER_REACHABLE).await().nodes
        // A phone's capabilities can reach the watch minutes after Herald is installed or updated there: until
        // then the connected phone is tried anyway, and one without Herald never answers (ANSWER_WITHIN_MS).
        val connected = if (phone.isEmpty()) nodes.connectedNodes.await() else emptyList()
        return phone.firstOrNull { it.isNearby } ?: phone.firstOrNull() ?: connected.firstOrNull { it.isNearby } ?: connected.firstOrNull()
    }

    /** What the phone was last told of reading aloud, and which phone. Main thread. */
    private var speaksTold: Pair<String, Boolean>? = null

    /**
     * Tells the phone whether the watch reads replies aloud now ([WatchSpeaks]), unless it was told that already: when it
     * changes, and again each time the watch checks in with it, so one missed while out of reach isn't missed for good.
     * Nothing shows on the watch either way. Main thread.
     */
    private suspend fun reportSpeaks() {
        val node = phoneNow() ?: return
        val speaks = store.speak.value && speech.canPlay()
        if (speaksTold == node to speaks) return
        try {
            // Stamped, so one overtaken on the way by a newer one doesn't undo it on the phone.
            messages.sendMessage(node, WearPaths.SPEAKS, WearJson.encode(WatchSpeaks(speaks, System.currentTimeMillis()))).await()
            speaksTold = node to speaks
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Not now: told when it next checks in.
        }
    }

    private suspend fun phoneNow(): String? = try {
        reachablePhone()?.id
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }

    companion object {
        /** Kyllene on the phone didn't answer, for a screen to say. */
        val NO_HERALD = WatchLine.Res(R.string.wear_phone_no_app)
        private const val ANSWER_WITHIN_MS = 30_000L
        private const val CALL_POLL_MS = 100L
        private const val EVENT_GATHER_MS = 120L

        /** The phone gives up on a call after 30 s without a word from the watch. */
        private const val HEARTBEAT_MS = 10_000L
        private const val DROP_GRACE_MS = 2_000L
        private const val ANSWER_TRIES = 3
        private const val ANSWER_AGAIN_MS = 1_000L
    }
}

/** The `type` of an event-channel message; null for garbage. */
internal fun eventType(raw: String): String? = runCatching {
    (WearJson.json.parseToJsonElement(raw) as? JsonObject)?.get("type")?.jsonPrimitive?.contentOrNull
}.getOrNull()

/** The turn on screen once [update] comes, or null when it isn't taken and [now] stays. */
internal fun nextTurn(now: WatchTurn?, update: ReplyUpdate): WatchTurn? = when {
    // A reply that came later in the chat, unasked, once the watch's own ask is over: it's the one on screen now.
    update.unasked && update.askId != now?.askId && now?.running != true -> WatchTurn(update.askId, null, update)
    // Only the ask on screen, and never an older update over a newer one.
    now == null || update.askId != now.askId || update.seq <= now.update.seq -> null
    !now.running && update.phase != ReplyPhase.Done -> null
    else -> now.copy(update = update)
}

/**
 * Whether [update] from the phone waits its turn ([LaterReplies]) rather than going on screen now: a reply that came
 * later, unasked, while one of it already waits ([waiting]), or while the reply on screen [now], asked or not, still
 * speaks ([speaking]) or has its voice on the way ([voiceDue]: read aloud, not heard out yet; its first clip may not have
 * come yet).
 */
internal fun laterWaits(now: WatchTurn?, update: ReplyUpdate, waiting: Boolean, speaking: Boolean, voiceDue: Boolean): Boolean =
    update.unasked && (waiting || update.askId != now?.askId && (speaking || voiceDue && now?.update?.speech == ReplySpeech.Coming))

/** Whether [askId] is a reply that came later which [hushed] (phone app start → up to which) says not to sound. */
internal fun isLaterHushed(askId: String, hushed: Map<Long, Long>): Boolean {
    val (base, n) = WearPaths.parseLaterId(askId) ?: return false
    return n <= (hushed[base] ?: return false)
}

/** Whether a clip for [askId] is of a reply that came later and isn't on screen ([onScreen]) yet: kept until it comes. */
internal fun clipComesEarly(askId: String, onScreen: String?): Boolean = askId.startsWith(WearPaths.LATER_ID_PREFIX) && askId != onScreen

/** Tells the voice model the microphone is off or on again (its `session.input_audio.mute`). */
internal fun muteEvent(id: String, muted: Boolean): String = buildJsonObject {
    put("event_id", id)
    put("type", if (muted) "session.input_audio.mute" else "session.input_audio.unmute")
}.toString()

/** A reply as it should sound in the watch's own voice: the words, without the markdown around them. */
internal fun spokenText(markdown: String): String = markdown
    .replace(Regex("```[\\s\\S]*?(?:```|$)"), "")
    .replace(Regex("""\[([^\]]+)\]\(([^)]+)\)"""), "$1")
    .replace(Regex("`([^`]+)`"), "$1")
    .replace(Regex("""\bhttps?://\S+""", RegexOption.IGNORE_CASE), "")
    .replace(Regex("[*_~>#|]"), "")
    .replace(Regex("""\s+"""), " ")
    .trim()
