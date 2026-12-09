package dev.hermeskotlin.ui.voice

import dev.hermeskotlin.core.auth.AuthApi
import dev.hermeskotlin.core.chat.Attachment
import dev.hermeskotlin.core.chat.ChatHost
import dev.hermeskotlin.core.chat.ChatSession
import dev.hermeskotlin.core.connection.ConnectionState
import dev.hermeskotlin.core.connection.GatewayConnection
import dev.hermeskotlin.core.gateway.GatewayRepository
import dev.hermeskotlin.core.settings.SettingsStore
import dev.hermeskotlin.core.settings.VoicePause
import dev.hermeskotlin.core.voice.AudioApi
import dev.hermeskotlin.core.voice.DeviceLock
import dev.hermeskotlin.core.voice.LiveCalls
import dev.hermeskotlin.core.voice.SpeechPlayer
import dev.hermeskotlin.core.voice.SpeechStreams
import dev.hermeskotlin.core.voice.VoiceKeepAlive
import dev.hermeskotlin.core.voice.VoiceRecorder
import dev.hermeskotlin.ui.hasSpeechPlayback
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/**
 * Forces hidden capture to have *actual* foreground microphone authority. A queued voice-service promotion is
 * not authority; until it succeeds, the existing wake FGS holds the capture. An asynchronous promotion refusal
 * simply leaves that original authority in place. Revocation is handled at the owning turn's submit boundary.
 *
 * Admission of the voice service is only a microphone/runtime hold. It never stands for the person accepting an
 * automatically triggered capture: standby Stop, opt-out and screen-off still revoke a capture that hasn't been sent.
 * The hold matters only once the wake turn has been accepted (a dispatched prompt or a started Live call).
 */
class BackgroundWakeVoiceKeepAlive(
    private val voiceKeepAlive: VoiceKeepAlive?,
    private val standbyArmed: StateFlow<Boolean>,
    private val voiceServiceAdmitted: () -> Boolean = { false },
    private val retainLive: (String, () -> Unit, () -> Unit) -> Boolean = { _, _, _ -> false },
    private val releaseLive: (String) -> Unit = {},
) : VoiceKeepAlive {
    private var voiceQueued = false
    private var liveId: String? = null
    private var end: (() -> Unit)? = null
    private var nextLiveId = 0L
    private var liveAccepted = false

    /** The voice service holds the microphone for this capture. A runtime hold, not standby or capture authority. */
    val isPromotedToUserVoice: Boolean get() = voiceQueued && voiceServiceAdmitted()

    /** The held Live call has genuinely started, so the voice service may carry it past standby loss. */
    fun liveStarted() {
        liveAccepted = true
    }

    override fun hold(onEnd: () -> Unit, onLost: () -> Unit): Boolean {
        if (!standbyArmed.value) return false
        end = onEnd
        voiceQueued = voiceKeepAlive?.hold(onEnd = onEnd, onLost = { voiceQueued = false }) == true
        return standbyArmed.value
    }

    /** Reserve the current standby service before Live opens native audio; don't start another hidden FGS. */
    fun holdLive(): Boolean {
        val endCall = end ?: return false
        val id = "phone-wake-${++nextLiveId}"
        // Standby loss ends a call that hasn't started; a started one goes on only where the voice service holds it.
        if (retainLive(id, endCall) { if (!liveAccepted || !isPromotedToUserVoice) endCall() }) liveId = id
        return standbyArmed.value
    }

    override fun release() {
        val hadVoice = voiceQueued
        voiceQueued = false
        end = null
        liveAccepted = false
        liveId?.let(releaseLive)
        liveId = null
        if (hadVoice) voiceKeepAlive?.release()
    }
}

/**
 * App/service-scoped owner for a phone wake phrase detected while no Activity or screen ViewModel is open.
 *
 * Binds [VoiceController] to a child scope of [appScope] on [dispatcher] (`Dispatchers.Main.immediate` in production)
 * so microphone, state, and keep-alive effects stay on the main thread while inheriting [appScope]'s job lifetime.
 * Reuses only a verified existing [ChatHost.session] whose account/profile lifetime ([ChatHost.ownerVersion]),
 * current gateway ([GatewayRepository]), and stored credentials ([AuthApi]) match and are not expired.
 */
class PhoneBackgroundVoiceOwner(
    private val host: ChatHost,
    private val gateways: GatewayRepository,
    private val auth: AuthApi,
    private val connection: GatewayConnection,
    private val settings: SettingsStore,
    audio: AudioApi,
    recorder: VoiceRecorder,
    player: SpeechPlayer,
    appScope: CoroutineScope,
    private val keepAlive: BackgroundWakeVoiceKeepAlive,
    speechStreams: SpeechStreams? = null,
    private val deviceLock: DeviceLock = DeviceLock.None,
    liveCalls: LiveCalls? = null,
    private val canRecord: () -> Boolean = { true },
    private val standbyArmed: StateFlow<Boolean> = MutableStateFlow(false),
    private val canPlaySpeech: () -> Boolean = { hasSpeechPlayback },
    private val dispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
    /** The phone is plugged in, for Always listen while charging. */
    private val charging: () -> Boolean = { false },
) {
    private val voiceScope = CoroutineScope(appScope.coroutineContext + SupervisorJob(appScope.coroutineContext[Job]) + dispatcher)

    private var committed = false
    private var liveStarted = false
    /** Set by standby Stop/opt-out/screen-off for the current unsent capture; checked again at the dispatch edge. */
    private var captureRevoked = false
    private var captureAllowed: (() -> Boolean)? = null

    val voice = VoiceController(
        audio = audio,
        recorder = recorder,
        player = player,
        scope = voiceScope,
        appScope = appScope,
        keepAlive = keepAlive,
        speechStreams = speechStreams,
        deviceLock = deviceLock,
        liveCalls = liveCalls,
        ownsKeepAlive = true,
        beforeWakeCapture = { captureAllowed?.invoke() == true },
        beforeWakePrompt = { captureAllowed?.invoke() == true },
        onWakePromptSent = { committed = true },
        beforeWakeLive = { captureAllowed?.invoke() == true && keepAlive.holdLive() },
        onWakeLiveStarted = {
            liveStarted = true
            keepAlive.liveStarted()
        },
    )

    val chat: StateFlow<VoiceChatState> = voice.chat

    private var pendingLaunchJob: Job? = null
    private var watchJob: Job? = null
    /** The wake now launching or capturing was started by Always listen (or while charging). */
    private var sustainedCapture = false

    /** Always listen on, or Always listen while charging on and the phone plugged in: what a sustained wake needs. */
    private fun sustainedModeNow(): Boolean {
        val s = settings.settings.value ?: return false
        return s.phoneWakeAlways || s.phoneWakeCharging && charging()
    }

    /**
     * Dispatches a background wake detection to the verified existing chat session's voice: a live call where the
     * profile has one, one recorded request otherwise.
     * Returns false immediately if synchronous preconditions fail (no verified chat, stale owner, locked, busy,
     * no mic/privacy/standby/playback).
     */
    /**
     * Whether [startWake] would take a wake phrase now: a verified chat, free to start. Asked before the claim.
     * [sustained]: heard in Always listen (or while charging), which listens with the phone locked.
     */
    fun canStartWake(sustained: Boolean = false): Boolean {
        if (pendingLaunchJob?.isActive == true) return false
        val session = host.session.value ?: return false
        return passesSyncGates(session, host.ownerVersion.value, sustained)
    }

    /** A start [startWake] made is still on its way: its voice isn't up yet, and it hasn't come to nothing. */
    fun wakeStarting(): Boolean = pendingLaunchJob?.isActive == true

    /** [sustained]: heard in Always listen (or while charging); its capture goes on with the screen off and the phone locked. */
    fun startWake(endMs: Int, sustained: Boolean = false): Boolean {
        if (pendingLaunchJob?.isActive == true) return false
        val session = host.session.value ?: return false
        val expectedOwner = host.ownerVersion.value
        if (!passesSyncGates(session, expectedOwner, sustained)) return false
        // Known from here, so a screen-off before the capture starts doesn't take a sustained one for a screen-on one.
        sustainedCapture = sustained
        // The option it was heard under: its capture goes on only while that one holds.
        val underAlways = settings.settings.value?.phoneWakeAlways == true
        val launch = voiceScope.launch(start = CoroutineStart.LAZY) {
            try {
                val currentGateway = gateways.current()?.gatewayUrl
                if (currentGateway != session.gateway) return@launch
                if (!auth.hasStoredSession(session.gateway)) return@launch
                if (!passesSyncGates(session, expectedOwner, sustained)) return@launch
                if (connection.state.value is ConnectionState.Idle) {
                    connection.start(session.gateway)
                }
                committed = false
                liveStarted = false
                captureRevoked = false
                // The voice service's hold is not authority for a capture nobody accepted: armed, opted-in standby is.
                // One from Always listen (or while charging) needs the option it was heard under still in effect (the
                // charging one plugged in), and may go on locked.
                captureAllowed = {
                    val current = settings.settings.value
                    !captureRevoked && sessionStillBound(session, expectedOwner) && canRecord() &&
                        (if (!sustained) !deviceLock.locked() else if (underAlways) current?.phoneWakeAlways == true else current?.phoneWakeCharging == true && charging()) &&
                        standbyArmed.value && current?.phoneWake == true && current.phoneWakeBackground &&
                        current.wakePhrases.isNotBlank()
                }
                val prefs = settings.settings.value
                val pauseMs = (prefs?.voicePause ?: VoicePause.Normal).millis
                voice.startChat(
                    session = session,
                    gateway = session.gateway,
                    profile = session.profile,
                    pauseMs = pauseMs,
                    wakeEndMs = endMs,
                )
                // Out of sight: an unheld chat stops at once, and a held one is over with its single request.
                voice.onBackground()
                watchSessionIntegrity(session, expectedOwner)
            } finally {
                if (pendingLaunchJob === coroutineContext[Job]) pendingLaunchJob = null
            }
        }
        pendingLaunchJob = launch
        return launch.start()
    }

    /**
     * Called on standby Stop, opt-out, screen-off, permission/privacy/lock loss, or standby destroy.
     * Cancels a pending unstarted launch or a still-unsent wake capture, whether or not the voice service has
     * admitted its microphone hold, so no later transcribe/send callback can dispatch it. A prompt already
     * dispatched or a Live call already started goes on under its own hold.
     */
    fun onStandbyStopped() {
        pendingLaunchJob?.cancel()
        pendingLaunchJob = null
        if (isUnsent()) {
            captureRevoked = true
            voice.stopChat()
        }
    }

    /**
     * The screen went off: a capture a screen-on window started goes, as on Stop; one Always listen (or while
     * charging) started was made to go on with the screen off.
     */
    fun onScreenOff() {
        if (sustainedCapture) return
        onStandbyStopped()
    }

    private fun isUnsent(): Boolean = voice.chat.value.phase != VoicePhase.Off && !committed && !liveStarted

    private fun sessionStillBound(session: ChatSession, expectedOwner: Long): Boolean {
        if (host.session.value !== session) return false
        if (session.ownerVersion != expectedOwner || host.ownerVersion.value != expectedOwner) return false
        if (session.state.value.storedSessionId.isNullOrBlank()) return false
        // A chat the gateway has no row for yet (its first prompt never went in) would be made again on attach.
        if (!session.resumable) return false
        // One the gateway turned down as it was opened (deleted elsewhere, say) isn't the chat to wake.
        if (session.state.value.attachment is Attachment.Failed) return false
        val connState = connection.state.value
        if (connState is ConnectionState.SessionExpired) return false
        val connectedGateway = (connState as? ConnectionState.Connected)?.gateway
        return connectedGateway == null || connectedGateway == session.gateway
    }

    private fun passesSyncGates(session: ChatSession, expectedOwner: Long, sustained: Boolean = false): Boolean =
        sessionStillBound(session, expectedOwner) && (if (sustained) sustainedModeNow() else !deviceLock.locked()) && canRecord() && standbyArmed.value &&
            canPlaySpeech() && !VoiceMedia.busyNow() && !VoiceChats.on && voice.chat.value.phase == VoicePhase.Off

    private fun watchSessionIntegrity(session: ChatSession, expectedOwner: Long) {
        watchJob?.cancel()
        watchJob = voiceScope.launch {
            while (isUnsent()) {
                if (captureAllowed?.invoke() != true || gateways.current()?.gatewayUrl != session.gateway ||
                    !sessionStillBound(session, expectedOwner)) {
                    if (isUnsent()) voice.stopChat()
                    break
                }
                // Poll only while capture can still be cancelled. Permission/keyguard are not both observable flows.
                delay(250)
            }
        }
    }
}
