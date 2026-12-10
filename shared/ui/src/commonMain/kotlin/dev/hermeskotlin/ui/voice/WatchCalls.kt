package dev.hermeskotlin.ui.voice

import dev.hermeskotlin.core.network.ApiResult
import dev.hermeskotlin.core.phone.AgentCall
import dev.hermeskotlin.core.phone.CallOpeners
import dev.hermeskotlin.core.phone.CallOutcome
import dev.hermeskotlin.core.phone.liveOpener
import dev.hermeskotlin.core.voice.AudioApi
import dev.hermeskotlin.core.voice.LiveCall
import dev.hermeskotlin.core.wear.CallChat
import dev.hermeskotlin.core.wear.WatchCallLine
import dev.hermeskotlin.core.wear.WatchOutbox
import dev.hermeskotlin.core.wear.WatchRelay
import dev.hermeskotlin.core.wear.contextPercentOf
import dev.hermeskotlin.core.wear.modelOf
import dev.hermeskotlin.wearlink.WatchScope
import dev.hermeskotlin.wearlink.CallEnd
import dev.hermeskotlin.wearlink.CallEvents
import dev.hermeskotlin.wearlink.CallPhase
import dev.hermeskotlin.wearlink.CallPicture
import dev.hermeskotlin.wearlink.CallStart
import dev.hermeskotlin.wearlink.CallUpdate
import dev.hermeskotlin.wearlink.InOrder
import dev.hermeskotlin.wearlink.WearJson
import dev.hermeskotlin.wearlink.WearPaths
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.TimeSource
import dev.hermeskotlin.ui.resources.*
import org.jetbrains.compose.resources.getString

/**
 * Kyllene's side of a live voice call held by the watch. The watch makes the WebRTC call (its microphone and
 * speaker, straight to the voice model); this trades its offer for the model's answer through the gateway and
 * runs the conversation with [LiveConversation], as for a call on the phone: what the model sends on the call's
 * event channel comes from the watch, what Kyllene sends it goes back for the watch to send. Requests run as
 * Hermes turns in the watch's chat. One call at a time; a new one ends the last.
 *
 * Every message is handled on one thread, in the order it came, so a hang-up right after a start finds its call.
 * A watch that goes quiet (out of range, its app gone) ends the call here too: it says it's there every few seconds.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class WatchCalls(
    private val relay: WatchRelay,
    private val audio: AudioApi,
    private val outbox: WatchOutbox,
    appScope: CoroutineScope,
    private val openers: CallOpeners = CallOpeners(),
    private val thumbnail: (ByteArray) -> ByteArray? = { null },
) {
    private val serial = Dispatchers.Default.limitedParallelism(1)
    private val scope = CoroutineScope(appScope.coroutineContext + SupervisorJob(appScope.coroutineContext[Job]) + serial)
    private var running: Job? = null
    private var call: WatchHeldCall? = null
    private val starts = MutableStateFlow<Set<WatchHeldCall>>(emptySet())

    /** The watch [node] starts a call. Busy at once, before the caller returns, so the app may keep itself up. */
    fun start(node: String, start: CallStart, agent: AgentCall? = null) {
        if (start.ringRequestId != null && agent == null) {
            scope.launch {
                if (call?.id == start.id) return@launch
                val over = CallUpdate(start.id, CallPhase.Ended, seq = 1, error = getString(Res.string.watch_call_lost))
                outbox.sendSafely(node, WearPaths.CALL_UPDATE, WearJson.encode(over))
            }
            return
        }
        val wake = start.backgroundWake || start.wakeClaim != null
        val held = WatchHeldCall(start.id, node, start.offerSdp)
        // Reserve the start before counting it, including while it waits for the call dispatcher.
        while (true) {
            val before = starts.value
            if (wake && before.any { it.id == start.id && it.node == node }) return
            held.reservedWakeClaim = start.wakeClaim?.takeUnless { claim ->
                before.any { it.node == node && it.reservedWakeClaim == claim }
            }
            if (starts.compareAndSet(before, before + held)) break
        }
        val claimAlreadyReserved = start.wakeClaim != null && held.reservedWakeClaim == null
        // Keep the owning call's setup free to proceed while the refusal is being sent.
        if (!claimAlreadyReserved) relay.callStarted()
        scope.launch(start = CoroutineStart.ATOMIC) {
            val previous = running
            if (claimAlreadyReserved || wake && previous?.isCompleted == false) {
                try {
                    held.reservedWakeClaim?.let { relay.refuseWakeStart(node, it) }
                    val refused = CallUpdate(start.id, CallPhase.Ended, seq = 1, error = CatalogueWatchCallWords.say(WatchCallLine.OnAnotherCall))
                    outbox.sendSafely(node, WearPaths.CALL_UPDATE, WearJson.encode(refused))
                } finally {
                    finish(held, counted = !claimAlreadyReserved)
                }
                return@launch
            }
            // Before waiting on the last call: the watch's events and hang-up for this one find it meanwhile.
            call = held
            // Atomic, so it runs even when cancelled at once, and the call it counted is always let go.
            val job = scope.launch(start = CoroutineStart.ATOMIC) {
                try {
                    previous?.cancelAndJoin()
                    run(node, start, held, agent)
                } finally {
                    agent?.end(CallOutcome.Declined)
                    if (call === held) call = null
                }
            }
            job.invokeOnCompletion {
                if (held.chat == null) held.reservedWakeClaim?.let { relay.refuseWakeStart(node, it) }
                finish(held)
            }
            running = job
        }
    }

    private fun finish(held: WatchHeldCall, counted: Boolean = true) {
        if (counted) relay.callEnded(held.chat)
        starts.update { it - held }
    }

    /**
     * The voice model's events of a call as the watch got them, or (empty) that the watch is still there. A call
     * that's over here (the watch went quiet too long, Kyllene restarted) is told over, so the watch hangs up too.
     */
    fun events(node: String, events: CallEvents) {
        scope.launch {
            val held = call?.takeIf { it.id == events.callId }
            if (held != null) {
                held.received(events)
            } else {
                val over = CallUpdate(events.callId, CallPhase.Ended, seq = Int.MAX_VALUE, error = getString(Res.string.watch_call_lost))
                outbox.sendSafely(node, WearPaths.CALL_UPDATE, WearJson.encode(over))
            }
        }
    }

    /** Hung up on the watch. */
    fun end(end: CallEnd) {
        scope.launch { call?.takeIf { it.id == end.callId }?.hungUp() }
    }

    private suspend fun run(node: String, start: CallStart, held: WatchHeldCall, agent: AgentCall?) {
        if (held.over) return
        var seq = 0
        var last = CallUpdate(start.id, CallPhase.Connecting, chatId = start.chatId)
        val telling = Mutex()
        suspend fun tell(update: CallUpdate) {
            telling.withLock {
                last = update.copy(seq = ++seq)
                outbox.sendSafely(node, WearPaths.CALL_UPDATE, WearJson.encode(last))
            }
        }
        suspend fun end(error: String?) = tell(last.copy(phase = CallPhase.Ended, answerSdp = null, error = error, thinking = false, working = null))

        tell(last)
        if (agent?.isPending == false) return end(getString(Res.string.watch_call_lost))
        val chat = when (val found = relay.chatForCall(start.chatId, start.botProfile, start.defaultRequestId, node, start.scope,
            incoming = agent != null, backgroundWake = start.backgroundWake, wakeClaim = start.wakeClaim)) {
            is CallChat.Failed -> return end(found.message)
            is CallChat.Ready -> found
        }
        held.chat = chat
        suspend fun checkWakeCall() {
            if (start.wakeClaim == null) return
            if (!relay.wakeCallStillReady(chat)) error(getString(Res.string.watch_call_conversation_changed))
            if (held.over) error(getString(Res.string.watch_call_lost))
        }
        if (held.over) return
        val callScope = WatchScope(chat.gateway.value, chat.profile)
        // A slow connection can show the photo once this update arrives. If it stalls, Live will also carry it.
        withTimeoutOrNull(SCOPE_UPDATE_MS) { tell(last.copy(scope = callScope)) }
        if (held.over) return
        if (agent?.isPending == false) return end(getString(Res.string.watch_call_lost))
        when (val status = audio.voiceLiveStatus(chat.gateway, chat.profile)) {
            is ApiResult.Success -> {
                relay.liveVoiceIs(chat.gateway, status.value.live, chat.profile)
                if (!status.value.live) return end(getString(Res.string.watch_call_not_live))
            }
            else -> return end(liveFailure(status))
        }
        if (held.over) return

        val voice = MutableStateFlow(VoiceChatState(VoicePhase.Connecting, live = true))
        // A call the agent placed, picked up on the watch: the voice opens with why.
        val reason = agent?.reason ?: openers.take(start.chatId)
        val conversation = LiveConversation(held, chat.session, voice, opener = reason?.liveOpener())
        var answer: String? = null
        held.onAnswer = { sdp ->
            if (agent != null && (held.over || !agent.end(CallOutcome.Answered))) error(getString(Res.string.watch_call_lost))
            answer = sdp
            tell(last.copy(phase = CallPhase.Live, answerSdp = sdp))
        }
        // What the watch shows of the call, a few times a second at most: the captions, Hermes at work, the chat.
        val forward = scope.launch {
            var heldChat: String? = null
            combine(voice, chat.session.state) { v, s ->
                CallView(v.caption, v.captionIsVoice, v.phase == VoicePhase.Thinking, v.working, v.error?.let(::briefError), s.storedSessionId, s.title, modelOf(s), contextPercentOf(s))
            }.distinctUntilChanged().conflate().collect { view ->
                view.chatId?.takeIf { it != heldChat }?.let {
                    heldChat = it
                    relay.callChat(it)
                }
                if (last.phase == CallPhase.Live) {
                    tell(
                        last.copy(
                            answerSdp = answer.takeUnless { held.heard },
                            caption = view.caption,
                            captionIsVoice = view.captionIsVoice,
                            thinking = view.thinking,
                            working = view.working,
                            error = view.error,
                            chatId = view.chatId ?: last.chatId,
                            title = view.title ?: last.title,
                            model = view.model ?: last.model,
                            contextPercent = view.contextPercent ?: last.contextPercent,
                        ),
                    )
                }
                delay(UPDATE_EVERY_MS)
            }
        }
        // The answer goes again until the call's first events say the watch has it: a lost one would leave the
        // watch "Live" on a call that never connects.
        val answering = scope.launch {
            while (!held.heard) {
                delay(ANSWER_AGAIN_MS)
                val sdp = answer
                if (sdp != null && !held.heard && last.phase == CallPhase.Live) tell(last.copy(answerSdp = sdp))
            }
        }
        val watching = scope.launch { held.watch() }
        val artwork = scope.launch {
            val bytes = relay.callPicture(chat) ?: return@launch
            val picture = withContext(Dispatchers.Default) {
                thumbnail(bytes)?.let { CallPicture.fromBytes(start.id, callScope, it) }
            } ?: return@launch
            if (held.over) return@launch
            outbox.sendSafely(node, WearPaths.CALL_PICTURE, WearJson.encode(picture))
        }
        val error = try {
            conversation.run {
                held.connect { offer ->
                    val defaultRequest = start.defaultRequestId
                    if (defaultRequest != null && !relay.defaultCallCurrent(node, defaultRequest)) {
                        error(getString(Res.string.watch_call_target_changed))
                    }
                    if (agent?.isPending == false) error(getString(Res.string.watch_call_lost))
                    checkWakeCall()
                    when (val result = audio.startVoiceLive(chat.gateway, offer, conversation.history(), chat.profile)) {
                        is ApiResult.Success -> {
                            checkWakeCall()
                            result.value.ifBlank { error(getString(Res.string.voice_error_live_no_answer)) }
                        }
                        else -> error(liveFailure(result))
                    }
                }
            }
        } finally {
            withContext(NonCancellable) {
                artwork.cancel()
                watching.cancel()
                answering.cancel()
                forward.cancelAndJoin()
            }
        }
        // Hung up on the watch: nothing to tell. Otherwise ("stop" said, the call dropped, the watch gone quiet)
        // it's told, in case it's still there.
        if (!held.hungUp) end(if (held.lost) getString(Res.string.watch_call_lost) else error?.let(::briefError))
    }

    /** The watch's call as [LiveConversation] sees it: the model's events come from the watch, and go back to it. */
    private inner class WatchHeldCall(val id: String, val node: String, private val offer: String) : LiveCall {
        var reservedWakeClaim: String? = null
        var chat: CallChat.Ready? = null
        var onAnswer: (suspend (String) -> Unit)? = null

        /** Hung up on the watch. */
        var hungUp = false
            private set

        /** The watch stopped saying it's there. */
        var lost = false
            private set

        val over: Boolean get() = hungUp || lost

        /** The call's events have come from the watch: it has the answer, the call is through. */
        var heard = false
            private set

        private val incoming = Channel<String>(Channel.UNLIMITED)
        override val events: ReceiveChannel<String> = incoming
        private val order = InOrder<CallEvents> { batch -> batch.events.forEach { incoming.trySend(it) } }
        private var gap: Job? = null
        private var heardAt = TimeSource.Monotonic.markNow()
        private val outgoing = Channel<String>(Channel.UNLIMITED)

        override suspend fun connect(answer: suspend (offerSdp: String) -> String) {
            val sdp = answer(offer)
            onAnswer?.invoke(sdp)
            scope.launch { sendBatches() }
        }

        /** A batch from the watch, put back in order if it overtook another. Empty, it only says the watch is there. */
        fun received(batch: CallEvents) {
            heardAt = TimeSource.Monotonic.markNow()
            if (batch.events.isNotEmpty()) heard = true
            order.add(batch.seq, batch)
            if (order.waiting && gap?.isActive != true) gap = scope.launch { order.skipGaps() }
        }

        fun hungUp() {
            hungUp = true
            incoming.close()
        }

        /** Ends the call once the watch has said nothing for a while. */
        suspend fun watch() {
            while (true) {
                delay(WATCH_CHECK_MS)
                if (heardAt.elapsedNow().inWholeMilliseconds > WATCH_QUIET_MS) {
                    lost = true
                    incoming.close()
                    return
                }
            }
        }

        override fun send(event: String): Boolean = outgoing.trySend(event).isSuccess

        /** What Kyllene says to the model, gathered a moment so a reply's sentences go to the watch together. */
        private suspend fun sendBatches() {
            var seq = 0
            while (true) {
                val first = outgoing.receiveCatching().getOrNull() ?: return
                delay(SEND_GATHER_MS)
                val batch = mutableListOf(first)
                while (true) batch += outgoing.tryReceive().getOrNull() ?: break
                outbox.sendSafely(node, WearPaths.CALL_SEND, WearJson.encode(CallEvents(id, ++seq, batch)))
            }
        }

        // The watch shows its own call: it knows when the voice talks and how loud you are.
        override fun speaking(): Boolean = false

        override fun micLevel(): Float = 0f

        // Muting is the watch's: it turns its microphone off and tells the model itself.
        override fun setMuted(muted: Boolean) = Unit

        override fun close() {
            incoming.close()
            gap?.cancel()
            // The close command LiveConversation sends last still goes, then the sender stops.
            outgoing.close()
        }
    }

    private data class CallView(
        val caption: String?,
        val captionIsVoice: Boolean,
        val thinking: Boolean,
        val working: String?,
        val error: String?,
        val chatId: String?,
        val title: String?,
        val model: String?,
        val contextPercent: Int?,
    )

    private suspend fun WatchOutbox.sendSafely(node: String, path: String, data: ByteArray): Boolean = try {
        send(node, path, data)
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        false
    }

    companion object {
        private const val SCOPE_UPDATE_MS = 500L
        private const val UPDATE_EVERY_MS = 250L
        private const val ANSWER_AGAIN_MS = 1_500L
        private const val SEND_GATHER_MS = 60L
        private const val WATCH_CHECK_MS = 5_000L

        /** The watch says it's there every 10 s; three missed and it's gone. */
        private const val WATCH_QUIET_MS = 30_000L
    }
}
