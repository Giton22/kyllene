package dev.hermeskotlin.ui.assistant

import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import dev.hermeskotlin.core.auth.AuthApi
import dev.hermeskotlin.core.bots.BotsApi
import dev.hermeskotlin.core.bots.showsPicture
import dev.hermeskotlin.core.chat.ChatMessage
import dev.hermeskotlin.core.chat.ChatSession
import dev.hermeskotlin.core.chat.InputRequest
import dev.hermeskotlin.core.connection.ConnectionState
import dev.hermeskotlin.core.connection.GatewayConnection
import dev.hermeskotlin.core.gateway.GatewayRepository
import dev.hermeskotlin.core.gateway.SavedGateway
import dev.hermeskotlin.core.network.ApiResult
import dev.hermeskotlin.core.profiles.ProfileStore
import dev.hermeskotlin.core.profiles.ProfilesApi
import dev.hermeskotlin.core.sessions.SessionsApi
import dev.hermeskotlin.core.settings.AppSettings
import dev.hermeskotlin.core.settings.DictationEngine
import dev.hermeskotlin.core.settings.SettingsStore
import dev.hermeskotlin.core.settings.startInstruction
import dev.hermeskotlin.core.voice.AudioApi
import dev.hermeskotlin.core.voice.DeviceDictation
import dev.hermeskotlin.core.voice.ReadAloudKeepAlive
import dev.hermeskotlin.core.voice.SpeechPlayer
import dev.hermeskotlin.core.voice.VoiceRecorder
import dev.hermeskotlin.ui.bots.BotFaces
import dev.hermeskotlin.ui.chat.ReplySpeaker
import dev.hermeskotlin.ui.chat.withoutEmptyListItem
import dev.hermeskotlin.ui.chat.replySpeaker
import dev.hermeskotlin.ui.voice.VoiceController
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.serialization.json.JsonObject

/** Where the panel stands before there is anything to ask: still reading the saved gateway, or nobody signed in. */
enum class AssistantPhase { Loading, SignedOut, Ready }

/**
 * The screen as the panel holds it while the platform hands it over in parts: the text first, the
 * screenshot a moment later. [pending] counts the parts still on their way; [callUp] is which call-up
 * they belong to, so a part read for an earlier one and arriving late is turned away.
 */
data class ScreenCapture(
    val app: String? = null,
    val items: List<ScreenItem> = emptyList(),
    val screenshot: ByteArray? = null,
    val pending: Int = 0,
    val callUp: Int = 0,
    /** The display's size in pixels, which [items] and circled regions are measured in; 0 when unknown. */
    val displayWidth: Int = 0,
    val displayHeight: Int = 0,
    /**
     * The platform said the screen was coming and none of it came. That is what Android does when
     * the screen switches ("Use text from screen", "Use screenshot") are off in the digital assistant settings.
     */
    val missed: Boolean = false,
) {
    val context: ScreenContext get() = ScreenContext(app, items.map { it.text }, screenshot)

    fun withText(callUp: Int, app: String?, items: List<ScreenItem>): ScreenCapture =
        if (callUp != this.callUp) this else copy(app = app ?: this.app, items = items, pending = (pending - 1).coerceAtLeast(0), missed = false)

    fun withScreenshot(callUp: Int, jpeg: ByteArray?, displayWidth: Int, displayHeight: Int): ScreenCapture =
        if (callUp != this.callUp) {
            this
        } else {
            copy(screenshot = jpeg, displayWidth = displayWidth, displayHeight = displayHeight, pending = (pending - 1).coerceAtLeast(0), missed = false)
        }

    /** Stops waiting for parts of [callUp] that never came; a part that still turns up later is taken. */
    fun givenUp(callUp: Int): ScreenCapture =
        if (callUp != this.callUp || pending == 0) this else copy(pending = 0, missed = context.isEmpty)
}

/**
 * Cuts [region] (display pixels) out of the screenshot the platform handed over, at full resolution,
 * as a JPEG; null when there's no screenshot to cut from.
 */
fun interface ScreenCropper {
    suspend fun crop(region: ScreenRegion): ByteArray?
}

/**
 * The assistant panel shown over another app: a new chat with the gateway Kyllene is signed in to, whose
 * first prompt carries what was on the screen. The chat is its own, not the app's open one, so calling
 * the assistant up never takes the user away from a chat running in Kyllene; "Open in Kyllene" hands it over.
 *
 * Lives as long as one panel; [close] when the platform tears it down.
 */
class AssistantPanelModel(
    private val gateways: GatewayRepository,
    private val auth: AuthApi,
    private val profiles: ProfileStore,
    private val connection: GatewayConnection,
    private val sessions: SessionsApi,
    audio: AudioApi,
    recorder: VoiceRecorder,
    player: SpeechPlayer,
    appScope: CoroutineScope,
    /** Where the dictation engine is picked; without it the gateway transcribes. */
    private val settings: SettingsStore? = null,
    deviceDictation: DeviceDictation? = null,
    /** The gateway's bots, to name the one answering above its replies; without them the panel says "Hermes". */
    private val bots: BotsApi? = null,
    private val profileRoster: ProfilesApi? = null,
    /** Holds a reading on (a media service with the speaker's focus), as the chat's Read aloud does. */
    readAloudKeepAlive: ReadAloudKeepAlive? = null,
    /**
     * Where the spoken answers are handled: the main thread on a phone, as Read aloud expects of its controller. The
     * rest of the panel runs on [appScope]'s dispatcher.
     */
    private val ui: CoroutineContext = EmptyCoroutineContext,
    private val cropper: ScreenCropper = ScreenCropper { null },
) {
    private val scope = CoroutineScope(appScope.coroutineContext + SupervisorJob(appScope.coroutineContext[Job]))

    private val _phase = MutableStateFlow(AssistantPhase.Loading)
    val phase: StateFlow<AssistantPhase> = _phase.asStateFlow()

    private val _session = MutableStateFlow<ChatSession?>(null)
    val session: StateFlow<ChatSession?> = _session.asStateFlow()

    private val _screen = MutableStateFlow(ScreenCapture())
    val screen: StateFlow<ScreenCapture> = _screen.asStateFlow()

    /**
     * Whether the next prompt takes the screen along. Off until the user asks for it: most questions
     * aren't about the screen, and what's on it can be private.
     */
    private val _includeScreen = MutableStateFlow(false)
    val includeScreen: StateFlow<Boolean> = _includeScreen.asStateFlow()

    /** Whether the user is circling part of the frozen screen to ask about it. */
    private val _circling = MutableStateFlow(false)
    val circling: StateFlow<Boolean> = _circling.asStateFlow()

    /** The part the user circled, waiting to go with the next question. */
    private val _circledPart = MutableStateFlow<ScreenContext?>(null)
    val circledPart: StateFlow<ScreenContext?> = _circledPart.asStateFlow()

    private val _sending = MutableStateFlow(0)

    /**
     * How many questions are on their way: from the send until the gateway takes the prompt, through the wait for a
     * circled part's cut or the screenshot. Nothing else says the panel is busy then, after dictation and before the turn.
     */
    val sending: StateFlow<Int> = _sending.asStateFlow()

    /** Counts call-ups, so what happens on each one (listening) happens again on the next. */
    private val _shows = MutableStateFlow(0)
    val shows: StateFlow<Int> = _shows.asStateFlow()

    private val _speaker = MutableStateFlow<ReplySpeaker?>(null)

    /** The bot answering in the panel's chat (its profile's), named above its replies; null keeps "Hermes". */
    internal val speaker: StateFlow<ReplySpeaker?> = _speaker.asStateFlow()

    val composer = TextFieldState()
    // On [ui], as the chat screen's controller is on the main thread: its reading and dictation keep their state there.
    val voice = VoiceController(
        audio, recorder, player, CoroutineScope(scope.coroutineContext + ui), appScope,
        deviceDictation = deviceDictation, readAloudKeepAlive = readAloudKeepAlive,
    )

    /**
     * Counts the spoken questions given up on (the panel closed, a new call-up, asking again). A send or a wait begun
     * before the count moved finds it moved and leaves the answer unread. All of it on [ui].
     */
    private var speakGeneration = 0
    private var answerJob: Job? = null
    private val _answerPending = MutableStateFlow(false)

    /** A spoken question's answer is on its way to being read aloud; the screen stays on until it is. */
    val answerPending: StateFlow<Boolean> = _answerPending.asStateFlow()

    val connectionState get() = connection.state

    private var gateway: SavedGateway? = null
    private var profile: String? = null
    private var sessionScope: CoroutineScope? = null

    // Above init: bind() may run before the constructor gets past it, and a later initializer would undo it.
    private var speakerJob: Job? = null

    /** Whether [speaker] is all the gateway can tell: false while it's unknown or its picture failed to load. */
    private var speakerSettled = false

    /** Counts binds; a read of the speaker writes only if no bind came since it began. Guarded by [speakerLock]. */
    private var speakerReads = 0
    private val speakerLock = Mutex()

    init {
        scope.launch { bind() }
    }

    /** Takes up the gateway Kyllene is on, its picked profile and a new chat there. */
    private suspend fun bind() {
        // The last gateway's bot doesn't answer here, signed in or not. Under the lock, so a read that's just
        // finishing (cancelling is only a request) can't put it back.
        speakerJob?.cancel()
        speakerLock.withLock {
            speakerReads++
            _speaker.value = null
            speakerSettled = false
        }
        val saved = gateways.current()
        if (saved == null || !auth.hasStoredSession(saved.gatewayUrl)) {
            gateway = null
            _phase.value = AssistantPhase.SignedOut
            return
        }
        gateway = saved
        profile = profiles.get(saved.gatewayUrl)
        // Already running when Kyllene is open; otherwise the panel brings the socket up while the user speaks.
        connection.start(saved.gatewayUrl)
        newChat()
        _phase.value = AssistantPhase.Ready
        readSpeaker(saved, profile)
    }

    /**
     * Which bot answers on [saved] as [profile] (null: the gateway's launch profile), once the socket is up. Left
     * to "Hermes" when it can't be had (offline, or the roster failed), or drawn as its shape when its picture can't;
     * the next call-up asks again.
     */
    private fun readSpeaker(saved: SavedGateway, profile: String?) {
        val bots = bots ?: return
        speakerJob?.cancel()
        speakerJob = scope.launch {
            val read = speakerLock.withLock { speakerReads }
            withTimeoutOrNull(SPEAKER_WAIT_MS) { connection.state.first { it is ConnectionState.Connected } } ?: return@launch
            val roster = try {
                bots.roster()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                return@launch
            }
            // Only a launch profile the gateway named: a guessed `default` could name the wrong bot.
            val launch = (profileRoster?.roster(saved.gatewayUrl) as? ApiResult.Success)?.value?.takeIf { it.launchKnown }?.launch
            val speaker = replySpeaker(BotFaces(roster.bots), null, profile, launch) ?: return@launch
            val bot = speaker.face
            var pictureMissed = false
            val picture = if (!bot.hasAvatar) null else try {
                bots.avatar(bot.name)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                pictureMissed = true
                null
            }
            speakerLock.withLock {
                // Another gateway (or profile) taken up meanwhile has its own bot.
                if (speakerReads != read) return@launch
                _speaker.value = ReplySpeaker(speaker.name, bot, picture?.takeIf { showsPicture(bot, it) })
                speakerSettled = !pictureMissed
            }
        }
    }

    /**
     * A fresh start for another call-up: a new chat, and the screen to come. [expectText] and
     * [expectScreenshot] say which parts the platform will send, so a quick question waits for them.
     */
    fun begin(expectText: Boolean, expectScreenshot: Boolean) {
        voice.cancelDictation()
        stopSpeaking()
        composer.clearText()
        _includeScreen.value = false
        _circling.value = false
        _circledPart.value = null
        circledFull = null
        val callUp = _screen.value.callUp + 1
        _screen.value = ScreenCapture(pending = listOf(expectText, expectScreenshot).count { it }, callUp = callUp)
        // With the assistant's screen settings off, Android still says the screen is coming and never sends it.
        scope.launch {
            delay(SCREEN_GIVE_UP_MS)
            _screen.update { it.givenUp(callUp) }
            // "Add" on a screen that never came would send nothing with the question.
            if (_screen.value.let { it.callUp == callUp && it.missed }) _includeScreen.value = false
        }
        // The panel outlives a call-up, and Kyllene may have switched gateways since: the socket is shared, so
        // the chat must move along with it.
        val current = gateways.list.value.current
        if (_phase.value != AssistantPhase.Loading && current?.url != gateway?.url) scope.launch { bind() }
        else {
            // The last call-up's chat goes on in the sessions list; an unused one is simply kept.
            if (_session.value?.state?.value?.hasConversation == true) newChat()
            // Couldn't tell last time which bot answers, or get its picture (offline, say): ask again now.
            gateway?.takeIf { !speakerSettled && speakerJob?.isActive != true }?.let { readSpeaker(it, profile) }
        }
        _shows.update { it + 1 }
    }

    /** Back after stepping aside (for Android's microphone prompt): the same chat and screen, listening again. */
    fun resume() = _shows.update { it + 1 }

    private var listenedOn = -1

    /**
     * True once per call-up: whether to start listening now. The panel's content comes and goes within one
     * (circling replaces it), and coming back from circling must not start listening, which sends.
     */
    fun claimListening(show: Int): Boolean {
        if (show == listenedOn) return false
        listenedOn = show
        return true
    }

    /** The call-up the screen now arriving belongs to; take it when the platform hands a part over. */
    val callUp: Int get() = _screen.value.callUp

    fun onScreenText(callUp: Int, app: String?, items: List<ScreenItem>) = _screen.update { it.withText(callUp, app, items) }

    /**
     * [jpeg] null: the platform had no screenshot to give (a secure window, or the setting is off).
     * [displayWidth] × [displayHeight]: the full screenshot's size, the display's.
     */
    fun onScreenshot(callUp: Int, jpeg: ByteArray?, displayWidth: Int = 0, displayHeight: Int = 0) =
        _screen.update { it.withScreenshot(callUp, jpeg, displayWidth, displayHeight) }

    fun setIncludeScreen(include: Boolean) {
        _includeScreen.value = include
    }

    /**
     * Sends what was typed with what the user chose to show: a circled part, else (on the first
     * question) the whole screen if they added it.
     */
    fun send() = send(spoken = false)

    /** [spoken]: a question said aloud, sent on [ui], whose answer is read aloud too; a typed one is answered in writing. */
    private fun send(spoken: Boolean) {
        val gen = speakGeneration
        val text = withoutEmptyListItem(composer.text).trim()
        val session = _session.value ?: return run { if (spoken) settle(gen) }
        val first = !session.state.value.hasConversation
        val circled = _circledPart.value
        val wholeScreen = circled == null && first && _includeScreen.value
        if (text.isEmpty() && circled == null && !wholeScreen) return run { if (spoken) settle(gen) }
        composer.clearText()
        // Asking moved on from whatever the microphone last missed.
        voice.dismissDictationError()
        // A typed question asks again too: the last spoken answer stops, and one still on its way isn't read (a
        // correction typed mid-turn makes the turn the typed one's).
        if (!spoken) stopSpeaking()
        // Sent before its picture was cut: the question waits for the cut rather than going without it.
        val cutting = circledFull?.takeIf { it.first === circled }?.second
        _sending.update { it + 1 }
        // The count drops on completion rather than in the finally: a launch cancelled before it starts runs none.
        scope.launch {
            var handedOn = false
            try {
                val part = cutting?.await() ?: circled
                val attachments = when {
                    part != null -> part.toAttachments()
                    wholeScreen -> awaitScreen().toAttachments()
                    else -> emptyList()
                }
                // What was shown alone still asks something.
                val prompt = text.ifEmpty { if (circled != null) CIRCLED_PROMPT else if (attachments.isNotEmpty()) SCREEN_ONLY_PROMPT else return@launch }
                val usersBefore = session.state.value.messages.count { it is ChatMessage.User }
                val sent = session.send(prompt, attachments)
                // Still the question being waited on, in the panel's chat: its answer is read once it's done.
                if (spoken && sent) withContext(ui) {
                    if (gen == speakGeneration && _session.value === session) {
                        speakAnswer(session, usersBefore)
                        handedOn = true
                    }
                }
                // Not sent: the words go back where they were typed, and what was shown stays for the retry.
                if (!sent && composer.text.isEmpty()) composer.setTextAndPlaceCursorAtEnd(text)
                if (sent) {
                    _includeScreen.value = false
                    if (_circledPart.value.let { it === circled || it === part }) _circledPart.value = null
                }
            } finally {
                // Not sent, given up on, or failed on the way: nothing keeps the screen on for it.
                if (spoken && !handedOn) withContext(NonCancellable + ui) { settle(gen) }
            }
        }.invokeOnCompletion { _sending.update { it - 1 } }
    }

    /** The spoken question counted as [gen] has nothing more coming, if it's still the one waited on. */
    private fun settle(gen: Int) {
        if (gen == speakGeneration) _answerPending.value = false
    }

    /** Freezes the screen for circling; only with a screenshot, since that is what gets circled. */
    fun startCircling() {
        if (_screen.value.screenshot == null) return
        voice.cancelDictation()
        _circling.value = true
    }

    fun cancelCircling() {
        _circling.value = false
    }

    /**
     * Holds what the user circled for the next question: the part cut from the full screenshot and the
     * text inside it. Nothing goes out until they send; it takes the whole screen's place.
     */
    fun circled(region: ScreenRegion) {
        _circling.value = false
        _includeScreen.value = false
        val capture = _screen.value
        val lines = capture.items.inside(region).map { it.text }
        // Held at once with its text; the picture follows when cut, unless the user moved on meanwhile.
        val held = ScreenContext(capture.app, lines, null, circled = true)
        _circledPart.value = held
        val full = scope.async {
            // A failed cut still leaves the text: the question then goes without a picture, not at all.
            val crop = try {
                cropper.crop(region)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
            val part = ScreenContext(capture.app, lines, crop, circled = true)
            _circledPart.update { if (it === held) part else it }
            part
        }
        circledFull = held to full
    }

    fun dropCircled() {
        _circledPart.value = null
        circledFull = null
    }

    /** The circled part held without its picture yet, and the part once the picture is cut. */
    private var circledFull: Pair<ScreenContext, Deferred<ScreenContext>>? = null

    /** Dictates into the composer and sends what was said, as an assistant does; its answer is read aloud. */
    fun toggleDictation() {
        val saved = gateway ?: return
        if (voice.dictation.value.recording) return voice.finishDictation()
        // Asking again: the answer still being read, or still awaited, gives way.
        stopSpeaking()
        val gen = speakGeneration
        val engine = settings?.let { (it.settings.value ?: AppSettings()).dictationEngine } ?: DictationEngine.Gateway
        val typed = composer.text.toString()
        // The words so far show in the composer as they're said, unless the person edits it meanwhile.
        var shown = typed
        fun withSpoken(base: String, spoken: String) = listOf(base.trim(), spoken.trim()).filter { it.isNotEmpty() }.joinToString(" ")
        voice.startDictation(
            saved.gatewayUrl,
            profile,
            engine,
            onPartial = { partial ->
                if (composer.text.toString() == shown) {
                    shown = withSpoken(typed, partial)
                    composer.setTextAndPlaceCursorAtEnd(shown)
                }
            },
            onCancelled = { if (shown != typed && composer.text.toString() == shown) composer.setTextAndPlaceCursorAtEnd(typed) },
        ) { spoken ->
            val current = composer.text.toString()
            composer.setTextAndPlaceCursorAtEnd(withSpoken(if (current == shown) typed else current, spoken))
            scope.launch(ui) {
                // Given up on while it was being made out (the panel closed): not sent as a spoken question.
                if (gen != speakGeneration) return@launch
                _answerPending.value = true
                send(spoken = true)
            }
        }
    }

    /**
     * Reads [session]'s answer to the question asked after [usersBefore] prompts aloud, once its turn is done, in the
     * chat's own gateway and profile. On [ui]. A turn still going after [ANSWER_WAIT_MS] (the gateway gone quiet, say)
     * isn't waited for any longer: its answer stays in writing.
     */
    private fun speakAnswer(session: ChatSession, usersBefore: Int) {
        val gen = speakGeneration
        answerJob?.cancel()
        _answerPending.value = true
        answerJob = scope.launch(ui) {
            try {
                val answer = withTimeoutOrNull(ANSWER_WAIT_MS) { spokenAnswer(session.state, usersBefore) }
                if (answer != null && gen == speakGeneration) voice.readAloud(answer.key, answer.text, session.gateway, session.profile)
            } finally {
                // The reading, if any, has its own state from here; a newer question keeps its own wait.
                settle(gen)
            }
        }
    }

    /** On [ui]. The panel closed or the person asked again: no answer is read aloud, or waited on to be. */
    fun stopSpeaking() {
        speakGeneration++
        answerJob?.cancel()
        answerJob = null
        _answerPending.value = false
        voice.stopReading()
    }

    fun stop() {
        val session = _session.value ?: return
        scope.launch { session.interrupt() }
    }

    fun answer(request: InputRequest, result: JsonObject) {
        val session = _session.value ?: return
        scope.launch { session.answer(request, result) }
    }

    /** The chat's id once it exists on the gateway, for opening it in Kyllene. */
    fun storedSessionId(): String? = _session.value?.state?.value?.storedSessionId?.takeIf { _session.value?.state?.value?.hasConversation == true }

    fun close() {
        voice.cancelDictation()
        stopSpeaking()
        _session.value?.stop()
        scope.cancel()
    }

    private fun newChat() {
        val saved = gateway ?: return
        _session.value?.stop()
        sessionScope?.cancel()
        val childScope = CoroutineScope(scope.coroutineContext + SupervisorJob(scope.coroutineContext[Job]))
        sessionScope = childScope
        _session.value = ChatSession(
            saved.gatewayUrl, null, null, connection, sessions, childScope, profile,
            startInstruction = { settings?.startInstruction() },
        ).also { it.start() }
    }

    /** The screen once the platform has handed it all over, or as much as came within a moment. */
    private suspend fun awaitScreen(): ScreenContext {
        withTimeoutOrNull(SCREEN_WAIT_MS) { _screen.first { it.pending == 0 } }
        return _screen.value.context
    }

    companion object {
        const val SCREEN_ONLY_PROMPT = "What's on my screen?"
        const val CIRCLED_PROMPT = "What's this?"
        private const val SCREEN_WAIT_MS = 2_000L

        /** How long a spoken question's answer is waited for before it's left in writing (and the screen let go). */
        private const val ANSWER_WAIT_MS = 5 * 60_000L

        /** Long past a slow app's text and screenshot, which take well under a second. */
        private const val SCREEN_GIVE_UP_MS = 4_000L

        /** How long the panel waits for the socket before it leaves the replies to "Hermes". */
        private const val SPEAKER_WAIT_MS = 15_000L
    }
}
