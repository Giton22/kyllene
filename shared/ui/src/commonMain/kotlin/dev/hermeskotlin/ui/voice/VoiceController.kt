package dev.hermeskotlin.ui.voice

import kotlinx.coroutines.flow.combine
import dev.hermeskotlin.core.chat.ChatMessage
import dev.hermeskotlin.core.chat.ChatSession
import dev.hermeskotlin.core.chat.ChatState
import dev.hermeskotlin.core.chat.InputAnswers
import dev.hermeskotlin.core.chat.InputRequest
import dev.hermeskotlin.core.chat.SendOutcome
import dev.hermeskotlin.core.gateway.GatewayUrl
import dev.hermeskotlin.core.network.ApiResult
import dev.hermeskotlin.core.network.errorMessage
import dev.hermeskotlin.core.phone.CallReason
import dev.hermeskotlin.core.phone.liveOpener
import dev.hermeskotlin.core.phone.spokenOpener
import dev.hermeskotlin.core.settings.DictationEngine
import dev.hermeskotlin.core.voice.AudioApi
import dev.hermeskotlin.core.voice.BargeIn
import dev.hermeskotlin.core.voice.BargeInSettings
import dev.hermeskotlin.core.voice.DeviceDictation
import dev.hermeskotlin.core.voice.DeviceDictationUnavailable
import dev.hermeskotlin.core.voice.LiveAudioOutput
import dev.hermeskotlin.core.voice.LiveCalls
import dev.hermeskotlin.core.custom.ReplyOutput
import dev.hermeskotlin.core.custom.VoiceDevice
import dev.hermeskotlin.core.custom.WatchReplyOutput
import dev.hermeskotlin.core.custom.WatchReplyRoute
import dev.hermeskotlin.core.voice.ReadAloudVoices
import dev.hermeskotlin.core.voice.InMemoryReadAloudVoices
import dev.hermeskotlin.core.voice.ReadAloudControls
import dev.hermeskotlin.core.voice.ReadAloudKeepAlive
import dev.hermeskotlin.core.voice.VoiceKeepAlive
import dev.hermeskotlin.core.voice.Recording
import dev.hermeskotlin.core.voice.SpeechPlayer
import dev.hermeskotlin.core.voice.SpeechStream
import dev.hermeskotlin.core.voice.SpeechStreamEvent
import dev.hermeskotlin.core.voice.SpeechStreams
import dev.hermeskotlin.core.voice.SpokenAudio
import dev.hermeskotlin.core.voice.VoiceActivity
import dev.hermeskotlin.core.voice.VoiceAnswers
import dev.hermeskotlin.core.voice.DeviceLock
import dev.hermeskotlin.core.voice.VoiceRecorder
import dev.hermeskotlin.core.voice.isTtsEcho
import dev.hermeskotlin.core.voice.isVoiceStopCommand
import dev.hermeskotlin.core.voice.readAloudText
import dev.hermeskotlin.core.voice.speakableText
import dev.hermeskotlin.core.voice.speechChunks
import dev.hermeskotlin.core.voice.speakableSoFar
import dev.hermeskotlin.ui.resources.*
import kotlin.concurrent.Volatile
import org.jetbrains.compose.resources.getString
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.flow.transformWhile
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

enum class VoicePhase {
    Off, Connecting, Listening, Transcribing, Thinking, Speaking,
    /** Talk ([VoiceMode.Manual]) waits for the next press, its microphone closed. */
    Ready,
}

data class VoiceChatState(
    val phase: VoicePhase = VoicePhase.Off,
    /** Live microphone level while listening, 0..1. */
    val level: Float = 0f,
    /** Speech has been picked up in this turn, so a pause will send it. */
    val hearing: Boolean = false,
    /** The last thing that went wrong; the conversation carries on where it can. */
    val error: String? = null,
    /** A GPT-Live call rather than Desktop's listen, send and read aloud. */
    val live: Boolean = false,
    /** The microphone is off in a live call. */
    val muted: Boolean = false,
    /** The latest words said, as captions: yours, or the voice's when [captionIsVoice]. */
    val caption: String? = null,
    val captionIsVoice: Boolean = false,
    /** The tool Hermes is running for the request, while it works. */
    val working: String? = null,
    /** Talking over the reply cuts in (the profile's `voice.barge_in`). */
    val bargeIn: Boolean = false,
    /** Talk, Phone Live off ([VoiceMode.Manual]): each request is recorded until it's sent or dropped. */
    val manual: Boolean = false,
    val audioOutput: LiveAudioOutput? = null,
)

data class DictationState(
    val recording: Boolean = false,
    val transcribing: Boolean = false,
    val level: Float = 0f,
    val error: String? = null,
) {
    val active: Boolean get() = recording || transcribing
}

/** A reply read aloud from the chat, outside a voice chat. */
data class ReadAloudState(
    /** The reply being read, by its message key; null when none is. */
    val key: String? = null,
    /** Why the last reply couldn't be read. */
    val error: String? = null,
    /** The reply is held where it is, to go on from there. */
    val paused: Boolean = false,
)

/**
 * Voice on this device, Desktop's way: the phone records, the gateway transcribes with the profile's
 * speech-to-text and voices replies with its text-to-speech, and the phone plays them.
 *
 * Dictation drops a transcript into the composer. A voice chat loops: listen until you stop talking,
 * send what you said, wait for the reply, read it aloud, listen again; saying "stop" ends it. Read aloud
 * voices one finished reply from the chat.
 *
 * When the profile picked GPT-Live (`voice.voice_chat_mode: gpt-live`) and the device can make the call
 * ([liveCalls]), a voice chat is a live call instead: see [LiveConversation].
 */
class VoiceController(
    private val audio: AudioApi,
    private val recorder: VoiceRecorder,
    private val player: SpeechPlayer,
    private val scope: CoroutineScope,
    /** Outlives the screen, so the speech engine lease is released even as it closes. */
    private val appScope: CoroutineScope,
    /** Keeps a voice chat going with the screen off or another app in front. */
    private val keepAlive: VoiceKeepAlive? = null,
    /** The phone's own speech recognizer, for dictation with [DictationEngine.Device]. */
    private val deviceDictation: DeviceDictation? = null,
    /** The voice of replies read aloud, so one read again is the same take. */
    private val readAloudVoices: ReadAloudVoices = InMemoryReadAloudVoices(),
    /** Voices a reply while it's still being written; without it, a reply is read out once it's done. */
    private val speechStreams: SpeechStreams? = null,
    /** An approval is only taken by voice while the phone is unlocked. */
    private val deviceLock: DeviceLock = DeviceLock.None,
    /** Holds Read aloud up while Herald is out of sight; without it, leaving the app stops the reading. */
    private val readAloudKeepAlive: ReadAloudKeepAlive? = null,
    /**
     * The connected watch, which reads a Talk reply when that's where it belongs. Not last, so a trailing lambda still
     * goes to [liveCalls].
     */
    private val watchOutput: () -> WatchReplyOutput? = { WatchReplyRoute.output },
    private val liveCalls: LiveCalls? = null,
) {
    private val _chat = MutableStateFlow(VoiceChatState())
    val chat: StateFlow<VoiceChatState> = _chat.asStateFlow()

    private val _dictation = MutableStateFlow(DictationState())
    val dictation: StateFlow<DictationState> = _dictation.asStateFlow()

    private val _reading = MutableStateFlow(ReadAloudState())
    val reading: StateFlow<ReadAloudState> = _reading.asStateFlow()

    private var chatJob: Job? = null
    /** The chat started last on this screen, ended or not; an older chat's end never writes over its panel. */
    private var lastChat: Job? = null
    /** The chat its earphones ended ([headsetLost]); its own end says why, in the state that ends it. */
    private var headsetEnded: Job? = null
    private var stoppedByUser = false
    /** The chat was ended by one started on another screen ([VoiceChats.endOthers]), which its panel says. */
    private var endedElsewhere = false

    init {
        // A voice chat started on another screen takes the microphone and the speaker from this one's dictation and
        // Read aloud too. Told for as long as this controller's scope lives.
        val quiet = VoiceChats.quietWith(this) {
            cancelDictation()
            stopReading()
        }
        scope.coroutineContext[Job]?.invokeOnCompletion { quiet() }
    }
    private var speechJob: Job? = null
    /** The gateway whose speech socket couldn't open in this chat; its replies are read out once they're done. */
    private var noSpeechStream: GatewayUrl? = null
    /** What of this turn's reply went to the speech socket, as it was written. */
    private var voicedSoFar = ""
    /** The speech socket stopped because the turn waited on the user, so what came after it is read out. */
    private var voicedUntilAsked = false
    private var dictationJob: Job? = null
    private var readingJob: Job? = null
    /** The reading in progress is held up by [readAloudKeepAlive], so it carries on out of sight. */
    private var readingHeld = false
    /** What the platform's controls do to the reading in progress. */
    private val readAloudControls = object : ReadAloudControls {
        override fun pause() = pauseReading()

        override fun resume() = resumeReading()

        override fun stop() = stopReading()
    }
    /** The recognizer the dictation in progress listens with; null when the gateway transcribes it. */
    private var dictating: DeviceDictation? = null
    /**
     * The dictation in progress was asked to finish; a gateway fallback doesn't start recording then. Read on the
     * recorder's thread too, as its level comes in.
     */
    @Volatile private var dictationFinished = false
    private var live: LiveConversation? = null
    private var held = false
    /** The room's quiet floor as the chat's last listen over the voice left it, for the next one. */
    private var roomFloor = 0f
    /** Herald went out of sight since the chat started. */
    private var away = false
    /** The voice is sounding right now; someone talking over it has to be louder than its bleed. */
    private val playing = MutableStateFlow(false)
    /** What the voice has been given to say of the reply, to tell its echo from someone cutting in. */
    private var voiced = ""
    /** The chained chat's barge-in settings, read once per chat; null outside one. */
    private var bargeIn: Deferred<BargeInSettings>? = null
    /** The microphone wouldn't listen over the voice in this chat; it isn't asked again. */
    private var cantListenOver = false
    /** The last hold was one nobody talked through, the voice's own echo or a knock ([heardOver]). */
    private var echoHeld = false
    /**
     * Holds nobody talked through in this turn's reply, streamed or read out after (#264); counted for the turn, so a
     * reply that moves from the speech socket to being read out doesn't start over.
     */
    private var echoHolds = 0

    /** The chained chat running, whose microphone Mute holds shut; null outside one. */
    private var chained: Job? = null
    private var chainedAudio: (() -> Unit)? = null

    /** Presses that start Talk's next recording; null outside a Talk chat. */
    private var talkPresses: Channel<Unit>? = null
    /** The press that started the Talk chat records at once, without waiting at Ready first. */
    private var talkArmed = false
    /** The Talk request under way (recording, sending, read aloud); End drops it, back to Ready. */
    private var talkTurn: Job? = null
    /**
     * The watch picked for this turn's reply when its voice became due ([watchRouteNow]); null: the phone's. It's only
     * ever picked for its earphones, so it reads only through them.
     */
    private var watchRoute: WatchReplyOutput? = null

    /**
     * A Talk reply is read on the watch when [ReplyOutput] picks it from what's connected now (earphones on the watch
     * and none on the phone) and the watch said it can play it. A watch that said nothing (none, or an older one) never
     * is: the phone reads.
     */
    private fun watchRouteNow(): WatchReplyOutput? {
        if (talkPresses == null) return null
        val watch = watchOutput() ?: return null
        val state = watch.watchOutput() ?: return null
        val device = ReplyOutput.choose(VoiceDevice.Phone, player.earphonesConnected(), state.earphones)
        return watch.takeIf { device == VoiceDevice.Watch && state.canPlay }
    }

    /**
     * Reads [text] on the watch, through its earphones only; Skip, End, the chat ending, a new request there or its
     * Stop cut it. Nothing of it reached the watch (not connected, refused, no answer): it isn't read anywhere, rather
     * than on the phone's speaker; and once it went, it's never read again here.
     */
    private suspend fun speakOnWatch(watch: WatchReplyOutput, text: String, gateway: GatewayUrl, profile: String?) = coroutineScope {
        voiced = text
        val chunks = speechChunks(text, maxChars = WATCH_CLIP_CHARS)
        val job = launch {
            watch.play(gateway.value, chunks.size, earphonesOnly = true) { index ->
                if (index >= chunks.size) null
                else when (val result = audio.speak(gateway, chunks[index], profile)) {
                    is ApiResult.Success -> result.value
                    else -> {
                        _chat.update { it.copy(error = result.errorMessage ?: getString(Res.string.voice_error_voice_reply)) }
                        null
                    }
                }
            }
        }
        speechJob = job
        // Only this reading's own job is let go: a newer one keeps its Skip.
        try { job.join() } finally { if (speechJob === job) speechJob = null }
    }

    /** Send was asked for this Talk recording; told to the recorder again once it's running. */
    @Volatile private var talkSend = false
    /** Herald is out of sight now (unlike [away], which stays set until the next chat). */
    private var outOfSight = false

    /**
     * [pauseMs] is how long a quiet spell after speech has to last before it's sent. [opener]: a call the agent placed,
     * which the voice opens by saying why.
     */
    fun startChat(
        session: ChatSession,
        gateway: GatewayUrl,
        profile: String?,
        pauseMs: Long = VoiceActivity().silenceMs,
        opener: CallReason? = null,
        ringback: Boolean = false,
        /** Talk or a live call for a chat started on the phone; the chat's own voice otherwise. */
        mode: VoiceMode = VoiceMode.Stock,
    ) {
        if (chatJob?.isActive == true) return
        cancelDictation()
        // The voice chat has the speaker now.
        stopReading()
        // Connecting while it checks for a live call: nothing listens yet, so Mute isn't offered until it does.
        _chat.value = VoiceChatState(VoicePhase.Connecting, manual = mode == VoiceMode.Manual)
        stoppedByUser = false
        endedElsewhere = false
        roomFloor = 0f
        noSpeechStream = null
        // A new chat listens over its replies afresh, even one that starts by answering a question already asked.
        echoHolds = 0
        away = false
        var windingDown = emptyList<Job>()
        val job = scope.launch(start = CoroutineStart.LAZY) {
            var ringing: Job? = null
            try {
                // Inside the try, so an End while it waits still puts the panel back. One that hasn't ended by then
                // is stuck, and no later chat waits on it again.
                if (withTimeoutOrNull(WIND_DOWN_MS) { windingDown.joinAll() } == null) VoiceChats.forget(windingDown)
                ringing = if (ringback) launch {
                    try {
                        while (isActive) {
                            player.playRingback()
                            delay(3_000)
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        // A connection cue must never prevent the call.
                    }
                } else null
                // Talk never becomes a live call, and the microphone opens only for the press that started it.
                if (mode == VoiceMode.Manual) {
                    ringing?.cancelAndJoin()
                    converseManual(session, gateway, profile)
                    return@launch
                }
                // Asked while the live check goes on: a chained chat needs it before its first listen.
                val talkOver = async { audio.bargeIn(gateway, profile) }
                if (startLive(session, gateway, profile, opener) { ringing?.cancelAndJoin() }) {
                    talkOver.cancel()
                    return@launch
                }
                ringing?.cancelAndJoin()
                // Phone Live on is a live call or nothing: the gateway's reason, not the chained chat instead.
                if (mode == VoiceMode.Live) {
                    talkOver.cancel()
                    val why = runCatching { getString(Res.string.voice_error_live_unavailable) }.getOrNull() ?: LIVE_UNAVAILABLE
                    _chat.update { it.copy(error = why) }
                    return@launch
                }
                converseChained(session, gateway, profile, pauseMs, opener, talkOver)
            } finally {
                ringing?.cancel()

                // Also a chat ended before it found its mode (End during the status check). An ending the person
                // chose needs no explanation; one forced by an error keeps it, and one ended by a chat started on
                // another screen says so. A newer chat keeps its own.
                // Looked up past the cancel that ended it, before it's known whose panel this is. Without the catalogue
                // (Android host tests have no resources) it ends as if hung up, as before.
                // Earphones gone ended it: that's said in this same state, the first Off anyone sees, in the
                // catalogue's words or, without it, the default ones.
                val mine = coroutineContext.job
                val why = when {
                    headsetEnded === mine -> withContext(NonCancellable) { runCatching { getString(Res.string.voice_error_headset_lost) }.getOrNull() } ?: HEADSET_LOST
                    endedElsewhere -> withContext(NonCancellable) { runCatching { getString(Res.string.voice_error_ended_elsewhere) }.getOrNull() }
                    else -> null
                }
                if (headsetEnded === mine) headsetEnded = null
                // And only while no newer chat has started here, even one already over.
                if ((chatJob == null || chatJob === mine) && lastChat === mine) {
                    _chat.update { VoiceChatState(error = why ?: it.error.takeUnless { stoppedByUser }) }
                }
            }
        }
        chatJob = job
        lastChat = job
        // One chat at a time, app-wide. This one counts as on first, so another screen's, ending at once inside
        // endOthers on the main thread, leaves the call service up for it. It routes only once every earlier one (this
        // screen's last, still winding down, too) has let its route and microphone go.
        VoiceChats.started(job, this) {
            endedElsewhere = true
            stopChat()
        }
        windingDown = VoiceChats.endOthers(this, job)
        // Held now, on the tap: Android only lets the microphone go to the background from the foreground.
        held = keepAlive?.hold(
            onEnd = ::stopChat,
            onLost = {
                held = false
                // Refused after the app already went away: it can't listen from there.
                if (away) stopChat()
            },
        ) == true
        // After the hold, so a chat that can't start (its screen closing) still lets it go.
        job.invokeOnCompletion {
            VoiceChats.ended(job)
            if (chatJob === job || chatJob == null) held = false
            // The call service is one for all: up while a chat is on, here or on another screen, and let go once none
            // is, by whichever ends last, whether or not it's still this screen's newest.
            if (!VoiceChats.on) keepAlive?.release()
        }
        job.start()
    }

    /** Desktop's chained voice chat: listen, send what you said, read the reply aloud, until it ends. */
    private suspend fun converseChained(
        session: ChatSession,
        gateway: GatewayUrl,
        profile: String?,
        pauseMs: Long,
        opener: CallReason?,
        settings: Deferred<BargeInSettings>,
    ) = coroutineScope {
        // Only talk-over needs call audio, for its echo cancelling. The route is settled before the first listen or
        // the opener, since changing it under a recording or a voice clips them. A gateway that can't say has
        // talk-over on, so it gets call audio.
        // Every chained chat asks, talk-over on or not, so earphones with a microphone take it as a live call
        // takes them, and a pair that goes away ends it rather than moving it to the speaker (HeadsetAudio).
        val chat = chatJob
        val closeAudio: () -> Unit = player.chainedChatAudio(settings.await().enabled) { headsetLost(chat) }
        chainedAudio = closeAudio
        if (player.headsetMicUnavailable()) {
            val why = runCatching { getString(Res.string.voice_error_headset_mic_unavailable) }.getOrNull() ?: HEADSET_MIC_UNAVAILABLE
            _chat.update { it.copy(error = why) }
        }
        appScope.launch { audio.ttsLease(gateway, active = true, profile) }
        bargeIn = settings
        cantListenOver = false
        val running = coroutineContext.job
        chained = running
        // Not a live call after all: it's this chat, and Mute is offered from here.
        _chat.update { if (it.phase == VoicePhase.Connecting) it.copy(phase = VoicePhase.Listening) else it }
        var failures = 0
        var cutIn: String? = null
        try {
            if (opener != null) {
                val said = opener.spokenOpener()
                _chat.update { it.copy(phase = VoicePhase.Speaking, caption = said, captionIsVoice = true) }
                speak(said, gateway, profile)
            }
            while (currentCoroutineContext().isActive) {
                val turn = converseOnce(session, gateway, profile, VoiceActivity(silenceMs = pauseMs), cutIn)
                cutIn = null
                when (turn) {
                    is Turn.CutIn -> {
                        failures = 0
                        cutIn = turn.transcript
                    }
                    Turn.End -> break
                    Turn.Done -> failures = 0
                    // Nobody spoke: nothing failed, nor came right. The last error stays on show meanwhile.
                    Turn.Quiet -> Unit
                    Turn.Failed -> {
                        // A provider that keeps failing would loop forever; give up after a few in a row.
                        if (++failures >= MAX_FAILURES) break
                        delay(RETRY_PAUSE_MS)
                    }
                }
            }
        } finally {
            bargeIn = null
            // A newer chat may have started while this one wound down; it keeps its own.
            if (chained === running) chained = null
            appScope.launch { audio.ttsLease(gateway, active = false, profile) }
            if (chainedAudio === closeAudio) chainedAudio = null
            closeAudio()
        }
        settings.cancel()
    }

    /**
     * Herald went out of sight. Dictation stops; a voice chat carries on when it's held up, like a call, and stops
     * otherwise, since Android doesn't let the app listen from the background. Read aloud carries on when it's held
     * up, like music (Android blocks listening in the background, not playing), and stops otherwise.
     */
    fun onBackground() {
        away = true
        outOfSight = true
        cancelDictation()
        if (!readingHeld) stopReading()
        if (!held) stopChat()
        // Talk waiting at Ready goes with Herald.
        else if (_chat.value.phase == VoicePhase.Ready) stopChat()
    }

    /** Herald is in sight again: Talk may wait at Ready. */
    fun onForeground() {
        outOfSight = false
    }

    /**
     * Talk (Phone Live off), one request at a time. Each is recorded until it's sent or dropped, voiced as the
     * chained chat voices a reply, then the chat waits at [VoicePhase.Ready] for the next press ([talk]); it never
     * listens on its own, nor over the reply. Earphones take each request as they take the chained chat; between
     * requests nothing is routed, so music and calls have the audio as usual.
     */
    private suspend fun converseManual(session: ChatSession, gateway: GatewayUrl, profile: String?) = coroutineScope {
        appScope.launch { audio.ttsLease(gateway, active = true, profile) }
        val presses = Channel<Unit>(Channel.CONFLATED)
        talkPresses = presses
        talkArmed = true
        bargeIn = null
        cantListenOver = true
        var openingExistingQuestion = true
        try {
            while (isActive) {
                val mayOpenQuestion = openingExistingQuestion || !session.usesCanonicalControls()
                openingExistingQuestion = false
                val turn = async {
                    val reply = ChatSession.ManualReply()
                    try {
                        converseOnce(session, gateway, profile, MANUAL_TALK, null, manualReply = reply, mayOpenQuestion = mayOpenQuestion)
                    } finally {
                        withContext(NonCancellable) { session.takeManualFinal(reply) }
                    }
                }
                talkTurn = turn
                val result = try {
                    turn.await()
                } catch (e: CancellationException) {
                    // The chat ending goes on ending; End only dropped this request, and the chat is Ready again.
                    currentCoroutineContext().ensureActive()
                    null
                } finally {
                    if (talkTurn === turn) talkTurn = null
                    closeTalkAudio()
                }
                // "Stop" said, or a microphone that can't record: the chat ends, as the chained chat does.
                if (result == Turn.End) break
            }
        } finally {
            if (talkPresses === presses) talkPresses = null
            talkTurn = null
            appScope.launch { audio.ttsLease(gateway, active = false, profile) }
        }
    }

    /** In Talk, waits at Ready for a press, unless the chat's first press is still to be recorded. */
    private suspend fun awaitTalk() {
        val presses = talkPresses ?: return
        if (talkArmed) {
            talkArmed = false
        } else {
            _chat.update { it.copy(phase = VoicePhase.Ready, level = 0f, hearing = false, working = null, bargeIn = false) }
            // Out of sight, Talk doesn't wait at Ready: the chat ends.
            if (outOfSight) {
                stopChat()
                currentCoroutineContext().ensureActive()
            }
            presses.receive()
        }
        talkSend = false
    }

    /**
     * Nothing to send. Talk was sent on purpose, so it says it caught nothing, and is Ready again with nothing
     * sent; the chained chat listens again quietly, as before.
     */
    private suspend fun talkSilence(): Heard {
        if (talkPresses != null) {
            val why = runCatching { getString(Res.string.voice_error_nothing_heard) }.getOrNull() ?: NOTHING_HEARD
            _chat.update { it.copy(error = why) }
        }
        return Heard.Silence
    }

    private fun closeTalkAudio() {
        chainedAudio?.let { chainedAudio = null; it() }
    }

    /** Talk is Ready: record the next request (the Mic button, or the earphones). */
    fun talk() {
        if (_chat.value.phase == VoicePhase.Ready && chatJob?.isActive == true) {
            talkPresses?.trySend(Unit)
        }
    }

    /**
     * End. In Talk, a request under way is dropped, unsent if it's still being recorded or written down, and
     * the chat is Ready again; at Ready, End closes the chat. Any other voice ends as [stopChat] ends it.
     */
    fun end() {
        val turn = talkTurn
        if (_chat.value.manual && _chat.value.phase != VoicePhase.Ready && turn != null && turn.isActive) {
            turn.cancel()
        } else {
            stopChat()
        }
    }

    /**
     * Runs a GPT-Live call when the profile picked it and it can start; false to fall back to the chained chat
     * (another mode, no OpenAI key on the gateway, an older gateway, or no WebRTC on this device).
     */
    private suspend fun startLive(session: ChatSession, gateway: GatewayUrl, profile: String?, opener: CallReason?, onConnectionResult: suspend () -> Unit): Boolean {
        val calls = liveCalls ?: return false
        val status = audio.voiceLiveStatus(gateway, profile)
        if (status !is ApiResult.Success || !status.value.live) return false
        val call = calls.create() ?: return false
        _chat.value = VoiceChatState(VoicePhase.Connecting, live = true, audioOutput = call.audioOutput)
        val conversation = LiveConversation(call, session, _chat, deviceLock, opener?.liveOpener(), onConnectionResult)
        live = conversation
        var error: String? = null
        try {
            error = conversation.run {
                call.connect { offer ->
                    when (val answer = audio.startVoiceLive(gateway, offer, conversation.history(), profile)) {
                        is ApiResult.Success -> answer.value.ifBlank { error(getString(Res.string.voice_error_live_no_answer)) }
                        else -> error(liveFailure(answer))
                    }
                }
            }
        } finally {
            // A chat started again on this screen meanwhile has its own call and panel; this one leaves them be.
            if (live === conversation) live = null
            val mine = currentCoroutineContext().job
            if (chatJob == null || chatJob === mine) _chat.value = VoiceChatState(error = error.takeUnless { stoppedByUser })
        }
        return true
    }

    /** Turns the microphone off or on in a live call, or in a chained voice chat. */
    fun toggleMute() {
        val conversation = live
        if (conversation != null) {
            val muted = !_chat.value.muted
            conversation.setMuted(muted)
            _chat.update { it.copy(muted = muted) }
        } else if (chained != null) {
            // Chained chat: every listen waits while it's set, and one in flight is cut off. Not while the chat still
            // checks for a live call, which would start unmuted.
            _chat.update { it.copy(muted = !it.muted) }
        }
    }

    /**
     * The earphones [chat] was talking through went away. Its sound has stopped already; the chat ends, saying
     * why, rather than going on from the phone's speaker. A Talk reply still to come is retired with it, never read.
     */
    private fun headsetLost(chat: Job?) {
        scope.launch {
            if (chat == null || chatJob !== chat) return@launch
            // The chat ends first, its audio closed, before anything suspends. Its own end looks the reason up and
            // ends with it, so no state without it is seen, and nothing is written later over a newer chat.
            headsetEnded = chat
            chat.cancel()
            chatJob = null
            chainedAudio?.let { chainedAudio = null; it() }
        }
    }

    fun stopChat() {
        stoppedByUser = true
        chatJob?.cancel()
        chatJob = null
        chainedAudio?.let { chainedAudio = null; it() }
    }

    /** Cuts the reply being read aloud and listens again. */
    fun skipSpeech() {
        speechJob?.cancel()
    }

    /**
     * Sends what's been said so far without waiting for the pause, where noise keeps the recording from
     * hearing one (a car, wind; #185). Only while the chained chat listens: a live call has no recording.
     */
    fun sendNow() {
        // As the button shows: once it has heard you, so the recording is under way and has something to send.
        // Talk's recording can be sent from its start, heard or not.
        if (!canSendNow(_chat.value) || chatJob?.isActive != true) return
        // A Send that lands before Talk's recording has started finishes it once it does (its first level).
        if (_chat.value.manual) talkSend = true
        recorder.finish()
    }

    fun dismissChatError() = _chat.update { it.copy(error = null) }

    /**
     * One turn of the conversation, and how it went. [cutIn] is what someone said over the last reply, which
     * this turn sends instead of listening first.
     */
    private suspend fun converseOnce(
        session: ChatSession,
        gateway: GatewayUrl,
        profile: String?,
        activity: VoiceActivity,
        cutIn: String?,
        manualReply: ChatSession.ManualReply? = null,
        mayOpenQuestion: Boolean = true,
    ): Turn {
        // Each turn listens over its reply afresh, a turn that starts on a question already asked included.
        echoHolds = 0
        // No earlier turn's watch route carries over, the early path for a question asked included.
        watchRoute = null
        // Hermes already waits on an answer (the chat opened from a call for one): that comes first, then the rest of
        // its turn, whose reply follows the last prompt.
        if (mayOpenQuestion && cutIn == null && session.state.value.inputRequests.any(VoiceAnswers::canAsk)) {
            val from = session.state.value.messages.indexOfLast { it is ChatMessage.User } + 1
            return finishTurn(session, from, gateway, profile, activity, streamed = false, manualReply = manualReply)
        }
        // What was said over the last reply was heard and written down already.
        val transcript = cutIn ?: when (val heard = hear(gateway, profile, activity)) {
            Heard.Broken -> return Turn.End
            Heard.Silence -> return Turn.Quiet
            Heard.Unclear -> return Turn.Failed
            is Heard.Words -> heard.text.also { if (isVoiceStopCommand(it)) return Turn.End }
        }

        _chat.update { it.copy(phase = VoicePhase.Thinking, caption = transcript.trim(), captionIsVoice = false) }
        val sentAt = session.state.value.messages.size
        voicedSoFar = ""
        voicedUntilAsked = false
        voiced = ""
        val cut = coroutineScope {
            // Stock opens the socket while the prompt goes out. Manual still uses the same turn-start and route gates.
            val opening = async { if (manualReply == null) openSpeech(gateway, profile) else null }
            val sent = try {
                // What was said over a reply replaces it: a turn still running stops first.
                when {
                    cutIn != null -> session.stopAndSubmit(transcript).outcome == SendOutcome.Sent
                    manualReply != null -> session.sendManual(transcript, manualReply)
                    else -> session.send(transcript)
                }
            } catch (e: Throwable) {
                closeUnused(opening)
                throw e
            }
            if (!sent) {
                _chat.update { it.copy(error = session.state.value.error ?: getString(Res.string.voice_error_send)) }
                closeUnused(opening)
                return@coroutineScope null
            }
            overVoice(session, gateway, profile, activity) { voiceAsWritten(session, sentAt, opening, waitForStart = manualReply == null) }
        } ?: return Turn.Failed
        val voiced = when (cut) {
            is Cut.Over -> return cut.turn
            is Cut.Done -> cut.value
        }
        // Skipped while the agent is still at work: listen again now rather than once it's done. Anything it then
        // waits on is asked at the start of the next turn.
        if (voiced == Voiced.Skipped) return Turn.Done
        return finishTurn(session, sentAt, gateway, profile, activity, streamed = voiced == Voiced.Yes, manualReply = manualReply)
    }

    /** The reply once the prompt has gone, voiced as it's written where the gateway can. */
    private suspend fun voiceAsWritten(
        session: ChatSession, sentAt: Int, opening: Deferred<SpeechStream?>, waitForStart: Boolean,
    ): Voiced {
        var handedOver = false
        try {
            // Manual submit has already published Running or observed its owned terminal before ACK.
            if (waitForStart) withTimeoutOrNull(TURN_START_MS) { session.state.first { it.running } }
            val stream = opening.await()
            handedOver = true
            // The watch reads it: nothing of it is voiced here as it's written.
            watchRoute = watchRouteNow()
            if (watchRoute != null) {
                withContext(NonCancellable) { runCatching { stream?.close() } }
                return Voiced.No
            }
            // Voiced while it's written where the gateway can; otherwise read out once it's done.
            return speakAsWritten(stream, session, sentAt)
        } finally {
            // Not voiced after all (the chat ended first, or someone cut in): the socket doesn't stay open.
            if (!handedOver) closeUnused(opening)
        }
    }

    /** A speech socket that was opening for a reply that won't be voiced through it. */
    private suspend fun closeUnused(opening: Deferred<SpeechStream?>) = withContext(NonCancellable) {
        opening.cancel()
        runCatching { opening.await()?.close() }
    }

    /**
     * Runs [work], the agent at work or its voice, with the microphone open over it for someone cutting in, where
     * the profile has it on. [Cut.Done] with what [work] came to; [Cut.Over] with how the turn went when someone
     * talked over it.
     */
    private suspend fun <T> overVoice(
        session: ChatSession,
        gateway: GatewayUrl,
        profile: String?,
        activity: VoiceActivity,
        /** [work] is the reply's voice, whose echo can trip the microphone; false for the agent at work, which is silent. */
        voice: Boolean = true,
        work: suspend () -> T,
    ): Cut<T> = coroutineScope {
        val done = async { work() }
        var cut: Cut<T>? = null
        while (cut == null) {
            // Past a few holds where nobody went on talking, it's a speaker turned right up, its echo over every bar,
            // not a knock: the rest of this reply plays through, without the microphone (#264). With no voice playing
            // there's no echo, so someone can still cut in while the agent works.
            if (voice && echoHolds >= MAX_ECHO_HOLDS) {
                cut = Cut.Done(done.await())
                continue
            }
            val tripped = CompletableDeferred<Unit>()
            val over = async { listenOver(activity, tripped) }
            val someone = select {
                done.onAwait {
                    // The microphone is free again before the next listen takes it.
                    over.cancelAndJoin()
                    false
                }
                tripped.onAwait { true }
                // A microphone that couldn't listen over the voice won't on the next try either.
                over.onAwait { heard -> heard != null }
            }
            // Null when it was its own voice, or a knock: the voice went on where it held; listen again.
            cut = if (someone) {
                echoHeld = false
                heardOver(session, gateway, profile, done, over)?.let { Cut.Over(it) }.also {
                    // Not counted for a chat that was stopped meanwhile: a new one may have started its own count.
                    if (it == null && echoHeld && isActive) echoHolds++
                }
            } else {
                Cut.Done(done.await())
            }
        }
        cut
    }

    /**
     * Listens over the reply for someone cutting in, where the profile has it on; [tripped] completes the moment
     * they do. What they said once they pause, or null when nobody can cut in this turn.
     */
    private suspend fun listenOver(activity: VoiceActivity, tripped: CompletableDeferred<Unit>): Recording? {
        val settings = bargeIn?.await() ?: return null
        if (!settings.enabled || cantListenOver) return null
        while (true) {
            // Muted: the microphone stays shut over the reply too, and listens again once unmuted.
            _chat.first { !it.muted }
            val detector = BargeIn(settings, activity.silenceMs, roomFloor)
            var cut = false
            val heard = try {
                unlessMuted({ cut = true; null }) {
                    recorder.listenOver(
                        detector,
                        playing = { playing.value },
                        // Offered once the microphone listens, not before.
                        onListening = { _chat.update { it.copy(bargeIn = true) } },
                        onTrip = { tripped.complete(Unit) },
                        onLevel = { level -> _chat.update { if (it.phase == VoicePhase.Listening) it.copy(level = level) else it } },
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            } finally {
                if (detector.roomFloor > 0f) roomFloor = detector.roomFloor
                // Not offered once the microphone is closed again, as while a question is asked aloud.
                _chat.update { it.copy(bargeIn = false) }
            }
            // Cut off by Mute: nobody cut in. A voice that held already goes on; otherwise it listens once unmuted.
            if (cut) {
                if (tripped.isCompleted) return null
                continue
            }
            // The microphone wouldn't listen over the voice: the reply goes on as without barge-in, and doesn't offer
            // it, this turn or the next.
            if (heard == null) cantListenOver = true
            return heard
        }
    }

    /**
     * Someone seemed to talk over the reply. The voice holds at once, and what they say is heard to its end and
     * written down. When nobody went on talking once it held, it was the phone hearing its own voice (a speaker
     * turned right up), or a knock: null, and the voice goes on where it held, nothing lost. Otherwise the reply
     * stops, and the agent too if it's still at work, since what it's writing answers what came before; what they
     * said is the next turn, or "stop" ends the chat.
     */
    private suspend fun heardOver(session: ChatSession, gateway: GatewayUrl, profile: String?, reply: Deferred<*>, over: Deferred<Recording?>): Turn? {
        val overVoice = voiced
        // Held even when nothing plays, so a voice due to start waits; but only a voice that was sounding has an echo
        // that stops with it. Over the agent at work, what they said tells it.
        val held = player.hold(true) && playing.value
        val phase = _chat.value.phase
        _chat.update { it.copy(phase = VoicePhase.Listening, level = 0f, hearing = true) }
        try {
            val heard = over.await()
            if (held && heard?.heardSpeech != true) {
                // Nobody went on once it held: its own echo, or a knock. It goes on at once. What was heard is still
                // written down meanwhile, since a quick "stop" can be over before the voice held. Only a listen heard
                // to its end counts as an echo, not one Mute cut off.
                echoHeld = heard != null
                val chat = chatJob
                if (heard != null) scope.launch {
                    val words = (audio.transcribe(gateway, heard.bytes, heard.mimeType, profile) as? ApiResult.Success)?.value.orEmpty()
                    if (isVoiceStopCommand(words) && chat != null && chatJob === chat) stopChat()
                }
                _chat.update { it.copy(phase = phase, level = 0f, hearing = false) }
                return null
            }
            val transcript = heard?.let {
                _chat.update { it.copy(phase = VoicePhase.Transcribing, level = 0f, hearing = false) }
                (audio.transcribe(gateway, it.bytes, it.mimeType, profile) as? ApiResult.Success)?.value?.trim()
            }.orEmpty()
            // Its own words heard back, compared with every stretch of the reply: off the main thread.
            suspend fun echo(words: String) = withContext(Dispatchers.Default) { isTtsEcho(words, overVoice) }
            // "Stop" said over the voice can come after some of its own words, and be over before it held.
            val stop = isVoiceStopCommand(transcript) ||
                isVoiceStopCommand(transcript.substringAfterLast(' ')) && echo(transcript.substringBeforeLast(' '))
            // A voice that held stops its echo with it, so someone went on talking; one that couldn't hold is told by
            // its words.
            val someone = !stop && transcript.isNotBlank() && (held || !echo(transcript))
            // Muted while it was written down: dropped, as in any other listen, and the voice goes on.
            if (!stop && !someone || _chat.value.muted) {
                _chat.update { it.copy(phase = phase, level = 0f, hearing = false) }
                return null
            }
            reply.cancelAndJoin()
            playing.value = false
            _chat.update { it.copy(working = null) }
            // A cut-in's prompt stops the turn itself (stopAndSubmit), in order: a second stop sent alongside could land
            // after it and stop the new turn, or drop the prompt where it was queued behind the old one.
            if (stop && session.state.value.running) appScope.launch { session.interrupt() }
            return if (stop) Turn.End else Turn.CutIn(transcript)
        } finally {
            // Ended mid-hold (the chat stopped): the voice stops first, so letting go of it doesn't play a moment more.
            if (!currentCoroutineContext().isActive) withContext(NonCancellable) { reply.cancelAndJoin() }
            player.hold(false)
        }
    }

    /**
     * Waits for the turn running in [session] to end, answering aloud what it asks on the way, then reads its reply
     * (from message [from] on). [streamed]: the reply was voiced as it was written, up to where the turn stopped to
     * ask, so only what came after is read.
     */
    private suspend fun finishTurn(
        session: ChatSession,
        from: Int,
        gateway: GatewayUrl,
        profile: String?,
        activity: VoiceActivity,
        streamed: Boolean,
        manualReply: ChatSession.ManualReply?,
    ): Turn {
        val pointedAt = mutableSetOf<String>()
        var stopped = false
        while (true) {
            // The microphone listens over the agent at work, but not while it asks: that takes the microphone itself. Nor
            // while the turn waits on something said to be answered elsewhere ("unlock the phone"): what's said then
            // is about that, and a cut-in would stop the turn that's waiting.
            val chat = if (voiceInputs(session, manualReply, session.state.value).isNotEmpty()) {
                nextStop(session, pointedAt, manualReply)
            } else {
                when (val cut = overVoice(session, gateway, profile, activity, voice = false) { nextStop(session, pointedAt, manualReply) }) {
                    is Cut.Over -> return cut.turn
                    is Cut.Done -> cut.value
                }
            }
            if (manualSettlementFailed(manualReply)) return Turn.Failed
            val inputs = voiceInputs(session, manualReply, chat)
            val request = askable(inputs)
            if (request != null) {
                stopped = true
                val done = duringManualPrompt(session, manualReply, request) { allowed ->
                    askAloud(session, request, gateway, profile, activity, manualReply, allowed)
                }
                if (!done) return Turn.End
                _chat.update { it.copy(phase = VoicePhase.Thinking) }
                continue
            }
            // A password or a code is never said aloud, nor an approval taken from a locked phone: the turn waits,
            // and the voice says so once.
            val typed = inputs.firstOrNull { it.id !in pointedAt }
            if (typed != null) {
                stopped = true
                pointedAt += typed.id
                duringManualPrompt(session, manualReply, typed) { allowed ->
                    val said = if (typed is InputRequest.Approval) {
                        getString(Res.string.voice_said_unlock_for_approval)
                    } else {
                        getString(Res.string.voice_said_type_in_chat)
                    }
                    if (allowed()) {
                        _chat.update { it.copy(phase = VoicePhase.Speaking, caption = said, captionIsVoice = true) }
                        speak(said, gateway, profile, allowed)
                    }
                    true
                }
                _chat.update { it.copy(phase = VoicePhase.Thinking) }
                continue
            }
            if (turnSettled(chat, manualReply) && inputs.none(VoiceAnswers::canAsk)) break
        }
        val messages = session.state.value.messages
        val text = when {
            // Manual speaks only the owned completion body, not the transcript's merged draft/terminal row.
            manualReply != null -> session.takeManualFinal(manualReply)?.let(::speakableText).orEmpty()
            // All of it was voiced as it was written.
            streamed && !stopped && !voicedUntilAsked -> ""
            // Voiced up to where it stopped to ask: the rest of it, which the one-shot voice reads as plain text.
            streamed -> speakableText(unsentSpeech(voicedSoFar, speakableSoFar(replyText(messages, from), complete = true)))
            else -> (messages.drop(from).lastOrNull { it is ChatMessage.Assistant } as? ChatMessage.Assistant)?.text?.let(::speakableText).orEmpty()
        }.trim()
        if (text.isEmpty()) return Turn.Done

        // An error left from asking (an unclear last try, answered elsewhere after) isn't this reading's.
        _chat.update { it.copy(phase = VoicePhase.Speaking, caption = text, captionIsVoice = true, error = null) }
        // Picked for the watch, checked again now. Picked for its earphones, which are gone since: read here only if
        // earphones are on the phone now, never on a speaker. Picked now if its voice came only now (Talk's owned final
        // is read once it's done).
        val picked = watchRoute ?: watchRouteNow()
        val route = picked?.let { watchRouteNow() }
        if (picked != null && route == null && !player.earphonesConnected()) return Turn.Done
        val cut = overVoice(session, gateway, profile, activity) { if (route != null) speakOnWatch(route, text, gateway, profile) else speak(text, gateway, profile) }
        if (cut is Cut.Over) return cut.turn
        // The voice couldn't be made or played (a provider's 429, say).
        return if (_chat.value.error == null) Turn.Done else Turn.Failed
    }

    /**
     * Waits until the turn running in [session] needs the voice: it asks something, waits on something not yet
     * [pointedAt], or ends. Looked at again now and then too: an approval held back while the phone was locked can
     * be asked once it isn't.
     */
    private suspend fun nextStop(session: ChatSession, pointedAt: Set<String>, manualReply: ChatSession.ManualReply?): ChatState {
        val changes = promptChanges(session, manualReply)
        fun waiting(chat: ChatState): Boolean {
            val inputs = voiceInputs(session, manualReply, chat)
            return askable(inputs) != null || inputs.any { it.id !in pointedAt }
        }
        while (true) {
            val chat = withTimeoutOrNull(LOCK_CHECK_MS) {
                changes.first { turnSettled(it, manualReply) || waiting(it) }
            } ?: session.state.value
            if (manualSettlementFailed(manualReply) || waiting(chat) ||
                turnSettled(chat, manualReply) && voiceInputs(session, manualReply, chat).none(VoiceAnswers::canAsk)) return chat
        }
    }

    private fun ownsSubmittedPrompts(reply: ChatSession.ManualReply?) =
        reply != null && reply.settlement.value != ChatSession.ManualReply.Settlement.Shared

    private fun voiceInputs(session: ChatSession, reply: ChatSession.ManualReply?, chat: ChatState): List<InputRequest> =
        if (!ownsSubmittedPrompts(reply)) chat.inputRequests else chat.inputRequests.filter { session.ownsManualPrompt(reply!!, it) }

    private fun promptChanges(session: ChatSession, reply: ChatSession.ManualReply?) =
        if (reply == null) session.state else combine(session.state, reply.settlement, reply.promptExecution) { _, _, _ -> session.state.value }

    /** Revocation ends only this owned prompt interaction, not the enclosing Manual turn. */
    private suspend fun duringManualPrompt(
        session: ChatSession, reply: ChatSession.ManualReply?, request: InputRequest, work: suspend (() -> Boolean) -> Boolean,
    ): Boolean = coroutineScope {
        if (!ownsSubmittedPrompts(reply)) return@coroutineScope work { true }
        val owner = checkNotNull(reply)
        val allowed = { session.ownsManualPrompt(owner, request) }
        if (!allowed()) return@coroutineScope true
        val retired = async { promptChanges(session, owner).first { !allowed() } }
        val action = async { if (allowed()) work(allowed) else true }
        select {
            action.onAwait { result -> retired.cancel(); result }
            retired.onAwait { action.cancelAndJoin(); true }
        }
    }

    private fun manualSettlementFailed(reply: ChatSession.ManualReply?): Boolean = when (reply?.settlement?.value) {
        ChatSession.ManualReply.Settlement.Uncertain, ChatSession.ManualReply.Settlement.Overflow -> true
        else -> false
    }

    // Canonical Talk's admission can be queued while a different turn sets the shared chat idle.
    private fun turnSettled(chat: ChatState, manualReply: ChatSession.ManualReply?): Boolean = when (manualReply?.settlement?.value) {
        null, ChatSession.ManualReply.Settlement.Shared -> !chat.running
        ChatSession.ManualReply.Settlement.Pending -> false
        else -> true
    }

    /** What's said next, as [Heard] tells. An error on show stays through silence, and goes once words come. */
    private suspend fun hear(gateway: GatewayUrl, profile: String?, activity: VoiceActivity, allowed: () -> Boolean = { true }): Heard {
        while (true) {
            // Talk records only on a press.
            awaitTalk()
            if (!allowed()) return Heard.Broken
            _chat.update { it.copy(phase = VoicePhase.Listening, level = 0f, hearing = false) }
            // Muted: the microphone stays shut until it's unmuted, between turns and for a question asked aloud alike.
            _chat.first { !it.muted }
            val recording = try {
                unlessMuted({ null }) {
                    if (!allowed()) return@unlessMuted null
                    recorder.record(
                        activity,
                        onLevel = { level ->
                            // Send asked for before the recorder started, which forgets it then.
                            if (talkSend) recorder.finish()
                            _chat.update { it.copy(level = level) }
                        },
                        onSpeech = { _chat.update { it.copy(hearing = true) } },
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _chat.update { it.copy(error = e.message ?: getString(Res.string.voice_error_microphone)) }
                return Heard.Broken
            }
            if (!allowed()) return Heard.Broken
            // Cut off by Mute: the sentence is dropped, and it listens afresh once unmuted.
            if (recording == null) continue
            if (!recording.heardSpeech) return talkSilence()
            _chat.update { it.copy(phase = VoicePhase.Transcribing, level = 0f, hearing = false) }
            val transcript = when (val result = audio.transcribe(gateway, recording.bytes, recording.mimeType, profile)) {
                is ApiResult.Success -> result.value
                else -> {
                    _chat.update { it.copy(error = result.errorMessage ?: getString(Res.string.voice_error_transcribe)) }
                    return Heard.Unclear
                }
            }
            // Muted while it was written down: dropped too, since nothing has gone yet.
            if (_chat.value.muted) continue
            // From here, an error on show is this turn's own.
            _chat.update { it.copy(error = null) }
            return if (transcript.isBlank()) talkSilence() else Heard.Words(transcript)
        }
    }

    /**
     * Runs [record], or gives [onMuted] the moment the chat is muted: Mute kills a recording in flight, so a sentence
     * abandoned midway is never written down.
     */
    private suspend fun <T> unlessMuted(onMuted: () -> T, record: suspend () -> T): T = coroutineScope {
        var muted = false
        val rec = async { record() }
        val watcher = launch {
            _chat.first { it.muted }
            muted = true
            rec.cancel()
        }
        try {
            rec.await()
        } catch (e: CancellationException) {
            // Only Mute's cancel is a dropped sentence; the chat ending, or the recorder's own, still goes up.
            if (!muted) throw e
            currentCoroutineContext().ensureActive()
            _chat.update { it.copy(level = 0f, hearing = false) }
            onMuted()
        } finally {
            watcher.cancel()
        }
    }

    /** The question or approval Hermes waits on in [chat] that can be answered aloud. */
    private fun askable(inputs: List<InputRequest>): InputRequest? = inputs.firstOrNull {
        VoiceAnswers.canAsk(it) && (it !is InputRequest.Approval || !deviceLock.locked())
    }

    /**
     * Reads [request] aloud and sends what's said back as its answer, asking again when it isn't clear. False
     * when the chat should end: "stop" said, no answer after a few tries (it stays on the screen), or it
     * couldn't be sent.
     */
    private suspend fun askAloud(
        session: ChatSession,
        request: InputRequest,
        gateway: GatewayUrl,
        profile: String?,
        activity: VoiceActivity,
        manualReply: ChatSession.ManualReply?,
        allowed: () -> Boolean,
    ): Boolean {
        if (!allowed()) return true
        val answer = when (request) {
            is InputRequest.Approval -> {
                val choice = askUntilClear(session, request, VoiceAnswers.approvalPrompt(request), gateway, profile, activity, allowed) {
                    VoiceAnswers.approval(request, it)
                } ?: return !allowed() || answeredElsewhere(session, request)
                InputAnswers.approval(choice)
            }
            is InputRequest.Clarify -> {
                val answers = request.questions.map { question ->
                    askUntilClear(session, request, VoiceAnswers.questionPrompt(question), gateway, profile, activity, allowed) {
                        VoiceAnswers.clarify(question, it).takeIf { picked -> picked.isNotEmpty() }
                    } ?: return !allowed() || answeredElsewhere(session, request)
                }
                InputAnswers.clarify(request, answers)
            }
            else -> return true
        }
        // Answered on the screen while it was being said: the gateway takes the first answer only.
        if (!allowed() || answeredElsewhere(session, request)) return true
        // The phone locked while it was asked: whoever is near it doesn't get to approve. It's asked again unlocked.
        if (request is InputRequest.Approval && deviceLock.locked()) return true
        if (!allowed()) return true
        if (!session.answer(request, answer, manualReply)) {
            _chat.update { it.copy(error = session.state.value.error ?: getString(Res.string.voice_error_send_answer)) }
            return false
        }
        return true
    }

    /** True once [request] no longer waits: answered on the screen or another device, or withdrawn. */
    private fun answeredElsewhere(session: ChatSession, request: InputRequest): Boolean =
        session.state.value.inputRequests.none { it.id == request.id }

    /**
     * Says [prompt] and listens until [heard] makes something of the answer; null after a few unclear answers or
     * failures, or "stop". Silence isn't an answer: it listens on, as someone thinking it over gets to.
     */
    private suspend fun <T : Any> askUntilClear(
        session: ChatSession,
        request: InputRequest,
        prompt: String,
        gateway: GatewayUrl,
        profile: String?,
        activity: VoiceActivity,
        allowed: () -> Boolean,
        heard: (String) -> T?,
    ): T? {
        var tries = 0
        var say = true
        while (tries < MAX_ASKS) {
            if (!allowed() || answeredElsewhere(session, request)) return null
            if (say) {
                val said = if (tries == 0) prompt else getString(Res.string.voice_said_again, prompt)
                _chat.update { it.copy(phase = VoicePhase.Speaking, caption = said, captionIsVoice = true) }
                speak(said, gateway, profile, allowed)
                if (!allowed() || answeredElsewhere(session, request)) return null
            }
            val transcript = when (val result = hear(gateway, profile, activity, allowed)) {
                Heard.Broken -> return null
                // Nothing said listens on; a recording that couldn't be written down counts as a try.
                Heard.Silence -> {
                    say = false
                    continue
                }
                Heard.Unclear -> {
                    say = false
                    tries++
                    continue
                }
                is Heard.Words -> result.text
            }
            if (isVoiceStopCommand(transcript)) return null
            _chat.update { it.copy(caption = transcript.trim(), captionIsVoice = false) }
            heard(transcript)?.let { return it }
            tries++
            say = true
        }
        if (!allowed()) return null
        // The chat ends here, so it says why, and where the question went.
        val said = getString(Res.string.voice_said_waiting_in_chat)
        _chat.update { it.copy(phase = VoicePhase.Speaking, caption = said, captionIsVoice = true) }
        speak(said, gateway, profile, allowed)
        return null
    }

    /**
     * Voices the reply while the agent is still writing it (`/api/audio/speak-stream`): its text goes to the
     * gateway as it streams in, and the audio plays as it comes back, so the first sentence is heard long
     * before the reply is finished. [Voiced.No] when the gateway can't (an older one), made no audio at all,
     * or the voice broke off (the socket dropped, the player failed), so the finished reply is read out instead.
     */
    private suspend fun speakAsWritten(stream: SpeechStream?, session: ChatSession, sentAt: Int): Voiced {
        stream ?: return Voiced.No
        var ended = false
        var playFailed = false
        var skipped = false
        try {
            coroutineScope {
                // A child of the conversation, so ending the chat stops the voice; skipping cancels only this.
                val job = launch {
                    coroutineScope {
                        val audio = Channel<ByteArray>(Channel.UNLIMITED)
                        val feeding = launch { feedReply(stream, session, sentAt) }
                        var format: SpeechStreamEvent.Start? = null
                        var playing = false
                        // A player that failed hears nothing more; the finished reply is read out instead.
                        stream.events
                            // A closed socket can end its events with a cancellation of its own (OkHttp's, #183):
                            // the voice broke off, which isn't a skip. A real skip or the chat's end isn't caught.
                            .catch { }
                            .takeWhile { !playFailed }
                            .collect { event ->
                            when (event) {
                                is SpeechStreamEvent.Start -> format = event
                                is SpeechStreamEvent.Audio -> {
                                    val start = format ?: return@collect
                                    // The player starts with the first sound, not before: a reply with nothing to say plays nothing.
                                    if (!playing) {
                                        playing = true
                                        launch {
                                            if (!playStreamed(start, audio)) {
                                                playFailed = true
                                                // Nothing will take the rest: it isn't kept.
                                                audio.cancel()
                                            }
                                        }
                                    }
                                    audio.trySend(event.pcm)
                                }
                                SpeechStreamEvent.End -> ended = true
                                SpeechStreamEvent.Fallback -> Unit
                            }
                        }
                        audio.close()
                        // The socket is done: nothing more will be voiced.
                        feeding.cancel()
                    }
                }
                speechJob = job
                job.join()
                skipped = job.isCancelled
            }
        } finally {
            speechJob = null
            // Closing a socket the gateway already closed can throw (OkHttp's own cancellation, #183); it would
            // otherwise end the whole chat, silently, right after the reply.
            withContext(NonCancellable) { runCatching { stream.close() } }
        }
        return when {
            skipped -> Voiced.Skipped
            ended && !playFailed -> Voiced.Yes
            else -> Voiced.No
        }
    }

    /** The speech socket for one reply, unless this gateway has already shown it has none. */
    private suspend fun openSpeech(gateway: GatewayUrl, profile: String?): SpeechStream? {
        val streams = speechStreams?.takeIf { gateway != noSpeechStream } ?: return null
        return streams.open(gateway, profile).also { if (it == null) noSpeechStream = gateway }
    }

    /** Plays the voice as it streams in; false when the player failed. */
    private suspend fun playStreamed(format: SpeechStreamEvent.Start, audio: Channel<ByteArray>): Boolean = try {
        player.playPcm(format.sampleRate, format.channels, audio, ::onSound)
        true
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        false
    }

    /**
     * Sends the reply's text to [stream] as it's written, and its end once the turn is over, or once it waits on
     * the user ([finishTurn] asks then, and reads what comes after); the captions follow it.
     */
    private suspend fun feedReply(stream: SpeechStream, session: ChatSession, sentAt: Int) {
        var sent = ""
        session.state
            .transformWhile {
                emit(it)
                // Answered elsewhere while the voice still plays, the turn goes on unseen: what follows is read after.
                if (it.inputRequests.isNotEmpty()) voicedUntilAsked = true
                it.running && it.inputRequests.isEmpty()
            }
            .map { replyText(it.messages, sentAt) to (!it.running || it.inputRequests.isNotEmpty()) }
            .distinctUntilChanged()
            // Behind a fast reply, only the latest of it matters.
            .conflate()
            .collect { (reply, complete) ->
                val now = speakableSoFar(reply, complete)
                val unsent = unsentSpeech(sent, now)
                if (unsent.isNotEmpty()) {
                    stream.append(unsent)
                    sent = now
                    voicedSoFar = now
                    voiced = now
                    _chat.update { it.copy(caption = speakableText(now), captionIsVoice = true) }
                }
            }
        stream.finish()
    }

    /** Sound coming out is Speaking; a pause in it, while the agent works between sentences, is Thinking again. */
    private fun onSound(sound: Boolean) {
        playing.value = sound
        _chat.update { if (it.phase == VoicePhase.Speaking || it.phase == VoicePhase.Thinking) it.copy(phase = if (sound) VoicePhase.Speaking else VoicePhase.Thinking) else it }
    }

    /** Reads [text] aloud in the voice chat; Skip cuts it. */
    private suspend fun speak(text: String, gateway: GatewayUrl, profile: String?, allowed: () -> Boolean = { true }) = coroutineScope {
        voiced = text
        // A child of the conversation, so ending the chat stops the voice; skipping cancels only this.
        val job = launch { voice(text, gateway, profile, allowed = allowed) { error -> _chat.update { it.copy(error = error) } } }
        speechJob = job
        try { job.join() } finally { if (speechJob === job) speechJob = null }
    }

    /**
     * Reads [text] aloud piece by piece, synthesizing the next piece while the current one plays. [onError] hears
     * what went wrong: a piece the gateway couldn't voice ends it, one the player couldn't play is passed over.
     * [keptAs]: the pieces already voiced under it in [readAloudVoices] play again as they are, and new ones are kept,
     * each by its own words.
     */
    private suspend fun voice(
        text: String,
        gateway: GatewayUrl,
        profile: String?,
        keptAs: String? = null,
        allowed: () -> Boolean = { true },
        onError: (String) -> Unit,
    ) = coroutineScope {
        val clips = Channel<SpokenAudio>(capacity = 1)
        launch {
            for (chunk in speechChunks(text)) {
                if (!allowed()) break
                val clip = keptAs?.let { readAloudVoices.piece(it, chunk) } ?: when (val result = audio.speak(gateway, chunk, profile)) {
                    is ApiResult.Success -> result.value.also { made -> keptAs?.let { readAloudVoices.keep(it, chunk, made) } }
                    else -> {
                        onError(result.errorMessage ?: getString(Res.string.voice_error_voice_reply))
                        break
                    }
                }
                clips.send(clip)
            }
            clips.close()
        }
        for (clip in clips) {
            if (!allowed()) continue
            try {
                playing.value = true
                player.play(clip)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                onError(e.message ?: getString(Res.string.voice_error_play_reply))
            } finally {
                playing.value = false
            }
        }
    }

    /**
     * Reads reply [key] aloud with the gateway's voice, the way the voice chat reads a finished reply: [reply]
     * without its code, links, pictures and files. A reply already being read stops first. Not while a voice chat
     * or dictation runs: they have the speaker and the microphone.
     */
    fun readAloud(key: String, reply: String, gateway: GatewayUrl, profile: String?) {
        // A chat on another screen listens too: its open microphone would take the reading for the person talking.
        if (chatJob?.isActive == true || dictationJob?.isActive == true || VoiceChats.on) return
        stopReading()
        val text = readAloudText(reply)
        if (text.isEmpty()) return
        // Another screen's or window's reading stops: the player and its Pause are one for all, and so is the hold.
        Readings.current?.takeIf { it !== this }?.stopReading()
        Readings.current = this
        // Started from the screen, so Herald is in sight.
        away = false
        _reading.value = ReadAloudState(key)
        // Held now, on the tap: Android only lets a service start from the foreground.
        readingHeld = readAloudKeepAlive?.hold(
            controls = readAloudControls,
            onLost = {
                readingHeld = false
                // Refused after the app already went away: it can't go on from there.
                if (away) stopReading()
            },
        ) == true
        val keptAs = "$gateway\n${profile.orEmpty()}\n$text"
        // Started once it's [readingJob], so its end can tell whether a newer one took over.
        val job = scope.launch(start = CoroutineStart.LAZY) {
            var error: String? = null
            try {
                // The first thing that went wrong says why; what follows from it says less.
                voice(text, gateway, profile, keptAs) { if (error == null) error = it }
            } finally {
                // Stopped, or another reply started: that one keeps its own state.
                if (readingJob === coroutineContext.job) {
                    readingJob = null
                    letGoOfPause()
                    releaseReading()
                    _reading.value = ReadAloudState(error = error)
                }
            }
        }
        readingJob = job
        job.start()
    }

    /** Stops the reply being read aloud, and clears why the last one couldn't be. */
    fun stopReading() {
        readingJob?.cancel()
        readingJob = null
        letGoOfPause()
        releaseReading()
        _reading.value = ReadAloudState()
    }

    /** Holds the reply being read where it is, until [resumeReading]. */
    fun pauseReading() {
        val state = _reading.value
        if (state.key == null || state.paused || !player.hold(true)) return
        _reading.value = state.copy(paused = true)
        if (readingHeld) readAloudKeepAlive?.paused(true)
    }

    /** Goes on with the reply [pauseReading] held. */
    fun resumeReading() {
        val state = _reading.value
        if (!state.paused) return
        player.hold(false)
        _reading.value = state.copy(paused = false)
        if (readingHeld) readAloudKeepAlive?.paused(false)
    }

    /** The player holds across replies; a reading that ends paused must not leave the next one waiting. */
    private fun letGoOfPause() {
        if (_reading.value.paused) player.hold(false)
    }

    /** Lets the hold go if this controller took it: the keep-alive is the app's, and another screen's reading may hold it. */
    private fun releaseReading() {
        if (Readings.current === this) Readings.current = null
        if (!readingHeld) return
        readingHeld = false
        readAloudKeepAlive?.release()
    }

    fun dismissReadAloudError() = _reading.update { it.copy(error = null) }

    /**
     * Starts dictating; the transcript goes to [onText]. Call [finishDictation] to stop early. With
     * [DictationEngine.Device] and a recognizer on this device, the phone writes it down and [onPartial]
     * gets the words so far as they are said; otherwise the gateway transcribes the recording.
     * [onCancelled] runs when the dictation is cancelled rather than finished, so partial words can go.
     */
    fun startDictation(
        gateway: GatewayUrl,
        profile: String?,
        engine: DictationEngine = DictationEngine.Gateway,
        onPartial: (String) -> Unit = {},
        onCancelled: () -> Unit = {},
        onText: (String) -> Unit,
    ) {
        if (dictationJob?.isActive == true || chatJob?.isActive == true) return
        // Another screen's chat has the microphone. Why is shown once its words are looked up, unless something else
        // changed the dictation meanwhile.
        if (VoiceChats.on) {
            val before = _dictation.value
            scope.launch {
                val why = getString(Res.string.voice_error_call_on)
                _dictation.compareAndSet(before, DictationState(error = why))
            }
            return
        }
        // The microphone would hear it.
        stopReading()
        _dictation.value = DictationState(recording = true)
        val device = deviceDictation?.takeIf { engine == DictationEngine.Device && it.available() }
        dictating = device
        dictationFinished = false
        dictationJob = scope.launch {
            try {
                if (device != null) {
                    val text = try {
                        device.listen(
                            onPartial = onPartial,
                            onLevel = { level -> _dictation.update { it.copy(level = level) } },
                        ).trim()
                    } catch (_: DeviceDictationUnavailable) {
                        // No recognizer here could start (a missing language pack, say): the gateway writes it down.
                        dictating = null
                        null
                    }
                    if (text != null) {
                        _dictation.value = DictationState(error = if (text.isEmpty()) getString(Res.string.voice_error_nothing_heard) else null)
                        if (text.isNotEmpty()) onText(text)
                        return@launch
                    }
                }
                // Stopped before the microphone opened (or while the recognizers were tried): nothing to record.
                if (dictationFinished) {
                    _dictation.value = DictationState(error = getString(Res.string.voice_error_nothing_heard))
                    return@launch
                }
                // Pauses to think are fine here; a long quiet spell still ends it.
                val recording = recorder.record(
                    VoiceActivity(silenceMs = DICTATION_SILENCE_MS, idleMs = DICTATION_IDLE_MS, maxMs = DICTATION_MAX_MS),
                    onLevel = { level ->
                        // A recorder forgets a Finish that came while it started, so it's passed on once it listens.
                        if (dictationFinished) recorder.finish()
                        _dictation.update { it.copy(level = level) }
                    },
                )
                if (!recording.heardSpeech) {
                    _dictation.value = DictationState(error = getString(Res.string.voice_error_nothing_heard))
                    return@launch
                }
                _dictation.value = DictationState(transcribing = true)
                when (val result = audio.transcribe(gateway, recording.bytes, recording.mimeType, profile)) {
                    is ApiResult.Success -> {
                        _dictation.value = DictationState(error = if (result.value.isBlank()) getString(Res.string.voice_error_nothing_heard) else null)
                        if (result.value.isNotBlank()) onText(result.value)
                    }
                    else -> _dictation.value = DictationState(error = result.errorMessage ?: getString(Res.string.voice_error_transcribe))
                }
            } catch (e: CancellationException) {
                _dictation.value = DictationState()
                onCancelled()
                throw e
            } catch (e: Exception) {
                _dictation.value = DictationState(error = e.message ?: getString(Res.string.voice_error_microphone))
            }
        }
    }

    fun finishDictation() {
        if (!_dictation.value.recording) return
        dictationFinished = true
        dictating?.finish() ?: recorder.finish()
    }

    fun cancelDictation() {
        dictationJob?.cancel()
        dictationJob = null
    }

    fun dismissDictationError() = _dictation.update { it.copy(error = null) }

    /** Everything off: the screen moved to another chat or the app went to the background. */
    fun stopAll() {
        stopChat()
        cancelDictation()
        stopReading()
    }

    private companion object {
        /** The words where the catalogue can't be read (host tests); the app says them in its language. */
        const val NOTHING_HEARD = "Didn't catch anything."
        const val LIVE_UNAVAILABLE = "Live voice isn't set up for this profile on your gateway. Turn Phone Live off to record requests instead."
        /** A reply read on the watch goes in short pieces, each made and sent while the one before plays. */
        const val WATCH_CLIP_CHARS = 400
        const val HEADSET_LOST = "Your earphones disconnected, so the voice chat stopped instead of playing on the phone's speaker."
        const val HEADSET_MIC_UNAVAILABLE = "Your earphones' microphone can't be used here, so the phone's microphone is listening."

        const val MAX_FAILURES = 3
        /**
         * How long a new chat waits for earlier ones to let their route go. Past it, it goes on regardless: the
         * microphone lets go within a frame of the cancel, so what's still slow then is a socket closing.
         */
        const val WIND_DOWN_MS = 2_000L
        /** Holds nobody talked through before the rest of a reply plays without listening over it. */
        const val MAX_ECHO_HOLDS = 2
        /** Times a question is asked before it's left for the screen. */
        const val MAX_ASKS = 3
        /** How often a waiting turn is looked at again, for an approval held back while the phone was locked. */
        const val LOCK_CHECK_MS = 1_000L
        const val RETRY_PAUSE_MS = 1_000L
        const val TURN_START_MS = 15_000L
        const val DICTATION_SILENCE_MS = 3_000L
        const val DICTATION_IDLE_MS = 15_000L
        const val DICTATION_MAX_MS = 120_000L
    }
}

/**
 * The reply being read aloud in the app, by the controller reading it. One at a time: the player is one for all, so a
 * reading paused on one screen or window would hold another's silent, and the platform's hold has one owner. All on
 * the main thread, as Read aloud is.
 */
private object Readings {
    var current: VoiceController? = null
}

/**
 * The voice chats running or winding down, on every screen: each screen has its own controller, but the microphone,
 * the speaker's call routing and the call service are one for all. Each is kept by its job, so one ending doesn't
 * speak for another. All on the main thread, as the voice chat is.
 */
internal object VoiceChats {
    private class Chat(val job: Job, val owner: Any, val stop: () -> Unit)

    private val running = MutableStateFlow(emptyList<Chat>())

    fun started(job: Job, owner: Any, stop: () -> Unit) = running.update { it + Chat(job, owner, stop) }

    fun ended(job: Job) = running.update { chats -> chats.filterNot { it.job === job } }

    /** Chats that didn't let go in time: stuck, so no later chat waits on them. */
    fun forget(jobs: List<Job>) = running.update { chats -> chats.filterNot { chat -> !chat.job.isCompleted && jobs.any { it === chat.job } } }

    private class Quiet(val owner: Any, val quiet: () -> Unit)

    private val quieting = MutableStateFlow(emptyList<Quiet>())

    /**
     * [quiet] stops [owner]'s other uses of the microphone and the speaker (dictation, Read aloud), when a chat starts on
     * another screen. Hands back what stops it being told.
     */
    fun quietWith(owner: Any, quiet: () -> Unit): () -> Unit {
        val entry = Quiet(owner, quiet)
        quieting.update { it + entry }
        return { quieting.update { all -> all.filterNot { it === entry } } }
    }

    /**
     * A chat is on somewhere, starting or running. One winding down isn't, so one slow or stuck in ending holds nothing
     * up for good.
     */
    val on: Boolean get() = running.value.any { !it.job.isCancelled && !it.job.isCompleted }

    /**
     * Ends every chat [owner] doesn't run ([stop]) and quiets the other screens' dictation and Read aloud ([quietWith]),
     * and hands back the jobs of all chats still running or winding down,
     * [owner]'s own earlier one too, but not its new [chat], for that one to wait out before it routes.
     */
    fun endOthers(owner: Any, chat: Job): List<Job> {
        val now = running.value.filter { it.job !== chat }
        now.filter { it.owner !== owner }.forEach { it.stop() }
        quieting.value.filter { it.owner !== owner }.forEach { it.quiet() }
        return now.map { it.job }
    }
}

/** Whether a reply was voiced as it was written. */
private enum class Voiced { Yes, No, Skipped }

/** What one listen heard. */
private sealed interface Heard {
    data class Words(val text: String) : Heard

    /** Nobody spoke, or nothing that could be written down. */
    data object Silence : Heard

    /** It couldn't be written down; the error on show says why. */
    data object Unclear : Heard

    /** The microphone can't be used: the chat can't go on. */
    data object Broken : Heard
}

/**
 * How a turn of the chained voice chat went. Only [Failed] turns count towards giving up: a listen that heard
 * nobody leaves the count as it was, so one error and then a quiet room doesn't end the chat (#184).
 */
private sealed interface Turn {
    /** Said, sent and answered. */
    data object Done : Turn
    /** Nobody spoke, or nothing that could be written down. */
    data object Quiet : Turn
    /** Transcribing, sending or voicing the reply failed. */
    data object Failed : Turn
    /** The chat ends: "stop" was said, or the microphone can't be used. */
    data object End : Turn
    /** Someone talked over the reply; what they said, [transcript], is the next turn. */
    class CutIn(val transcript: String) : Turn
}

/** How a stretch with the microphone open over it went: it came to [Done.value], or someone talked [Over] it. */
private sealed interface Cut<out T> {
    class Done<T>(val value: T) : Cut<T>
    class Over(val turn: Turn) : Cut<Nothing>
}

/**
 * Everything the agent has written since the prompt at [sentAt], its messages a paragraph apart. Empty ones
 * add nothing, so one that comes or goes (a turn with no words) doesn't shift what's after it.
 */
internal fun replyText(messages: List<ChatMessage>, sentAt: Int): String =
    messages.drop(sentAt).filterIsInstance<ChatMessage.Assistant>().filter { it.text.isNotBlank() }.joinToString("\n\n") { it.text }

/**
 * What of the speakable reply [now] hasn't been sent yet, after [sent]: what was added to it. Where the reply
 * was rewritten under what was sent (the transcript read again), the words from where the two part; what was
 * already said can't be taken back.
 */
internal fun unsentSpeech(sent: String, now: String): String {
    if (now.startsWith(sent)) return now.substring(sent.length)
    if (now.length <= sent.length) return ""
    val common = now.commonPrefixWith(sent)
    return now.substring(common.indexOfLast { it.isWhitespace() } + 1)
}

/**
 * Why a live call couldn't start, in a line: the vendor's own message when the gateway passed one on (no
 * credits, a bad key), rather than the raw JSON under "Can't reach the gateway".
 */
internal suspend fun liveFailure(result: ApiResult<*>): String {
    val raw = when (result) {
        is ApiResult.Unavailable -> result.message
        is ApiResult.Failed -> result.message
        else -> null
    }
    val vendor = raw?.let { VENDOR_MESSAGE.find(it)?.groupValues?.get(1) }
    return when {
        vendor != null -> getString(Res.string.voice_error_live_vendor, vendor)
        else -> result.errorMessage ?: getString(Res.string.voice_error_live_start)
    }
}

private val VENDOR_MESSAGE = Regex(""""message"\s*:\s*"((?:[^"\\]|\\.)*)"""")

/**
 * A voice error as a banner shows it: its first line that says something, without the provider's request URL
 * or any address's query, fragment or sign-in. A speech provider's failure can come through whole,
 * `url='wss://…?TrustedClientToken=…'` and all, which fills the screen and puts tokens on it.
 */
internal fun briefError(message: String): String {
    val brief = message.lineSequence().map { briefLine(it.take(LINE_MAX)) }.firstOrNull { it.isNotEmpty() }
        ?: return VOICE_FAILED
    if (brief.length <= BRIEF_MAX) return brief
    // Not between the halves of an emoji.
    val cut = if (brief[BRIEF_MAX - 2].isHighSurrogate()) BRIEF_MAX - 2 else BRIEF_MAX - 1
    return brief.take(cut).trimEnd() + "…"
}

private fun briefLine(line: String): String = line.replace(URL_ARGUMENT, "")
    .replace(WORD) { bareAddress(it.value) }
    .replace(SPACES, " ").trim().trimEnd(',', ';', ':').trimEnd()

/**
 * [word] with each address in it cut to the scheme, host and path: the query, fragment and sign-in are where
 * keys and tokens ride, and a query takes the rest of the word with it. Without an address ahead of it, as in
 * `GET /v1/speech?key=…`, a query goes when it sets something; a plain question mark stays. The punctuation that
 * closes a sentence or a bracket stays too.
 */
private fun bareAddress(word: String): String {
    val body = word.trimEnd { it in CLOSERS }
    val tail = word.substring(body.length)
    val schemes = SCHEME.findAll(body).toList()
    val lead = body.take(schemes.firstOrNull()?.range?.first ?: body.length)
    val leadQuery = lead.indexOfFirst(::opensQuery)
    if (leadQuery >= 0) {
        val after = body.substring(leadQuery)
        return if ('=' in after || "://" in after) lead.take(leadQuery) + tail else word
    }
    val brief = StringBuilder(lead)
    for ((i, scheme) in schemes.withIndex()) {
        brief.append(scheme.value)
        val address = signedOut(body.substring(scheme.range.last + 1, schemes.getOrNull(i + 1)?.range?.first ?: body.length))
        val query = address.indexOfFirst(::opensQuery)
        if (query >= 0) return brief.append(address, 0, query).append(tail).toString()
        brief.append(address)
    }
    return brief.append(tail).toString()
}

/**
 * [address] (what follows its scheme) without its sign-in. A password can hold `/`, `@`, `?` or `#`, so with a
 * `user:` in front everything up to the last `@` goes; better a wrong host than a password. Digits after the
 * `:` are a port instead when the only `@`s are in the query, as in `host:8080/x?email=a@b`.
 */
private fun signedOut(address: String): String {
    val authority = address.substringBefore('/')
    val query = address.indexOfFirst(::opensQuery).let { if (it < 0) address.length else it }
    // A port follows a host (a name with a dot, an IP, localhost), not a user: `user:12/34?x@host` is a password.
    val host = authority.substringBeforeLast(':')
    val port = authority.substringAfterLast(':', "").let { it.isNotEmpty() && it.all(Char::isDigit) } &&
        ('.' in host || host.startsWith('[') || host.equals("localhost", ignoreCase = true))
    return when {
        ':' in authority && '@' in address && !(port && address.indexOf('@') > query) -> address.substringAfterLast('@')
        '@' in authority -> address.substring(authority.lastIndexOf('@') + 1)
        else -> address
    }
}

private fun opensQuery(c: Char) = c == '?' || c == '#'

/**
 * Python's `url='…'`, `url=URL('…')` or `url=…` (also `base_url=` and the like), as aiohttp, yarl and httpx put
 * it in their errors; not "url = " in prose. A quoted one runs on past a quote inside it, to the last before a
 * space; an unquoted one runs to the next space.
 */
private val URL_ARGUMENT = Regex(
    """[,;]?\s*\b(?:\w+_)?url\s*=\s*(?:URL\()?(?:'[^']*'(?:[^\s']*')*|"[^"]*"(?:[^\s"]*")*)\)?""" +
        """|[,;]?\s*\b(?:\w+_)?url=\S+""",
    RegexOption.IGNORE_CASE,
)
private val WORD = Regex("""\S+""")
/** No word boundary: a scheme glued on, as in `x_https://`, is still one. */
private val SCHEME = Regex("""[a-z][a-z0-9+.-]*://""", RegexOption.IGNORE_CASE)
private const val CLOSERS = ").,;:'\"]>}"
private val SPACES = Regex("""\s{2,}""")
/** Past this, a line is long enough to cut before it's searched. */
private const val LINE_MAX = 2_000
private const val BRIEF_MAX = 200
private const val VOICE_FAILED = "The voice service failed."
