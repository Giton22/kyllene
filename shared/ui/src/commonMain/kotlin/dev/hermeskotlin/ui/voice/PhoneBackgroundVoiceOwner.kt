package dev.hermeskotlin.ui.voice

import dev.hermeskotlin.core.auth.AuthApi
import dev.hermeskotlin.core.chat.ChatHost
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * Keep-alive bridge for voice turns started from background wake standby.
 *
 * First attempts to promote the active Talk/Live turn onto the user-owned [voiceKeepAlive] (e.g. `VoiceCallService`).
 * If promoted, the turn becomes user-owned and is not cancelled when the user taps Stop on the wake-standby
 * notification. If the platform refuses starting a second foreground service while wake standby is already admitted
 * ([standbyArmed]), falls back to the admitted standby service; in that unpromoted state, [onStandbyStopped] cancels
 * the feature-owned capture promptly.
 */
class BackgroundWakeVoiceKeepAlive(
    private val voiceKeepAlive: VoiceKeepAlive?,
    private val standbyArmed: () -> Boolean,
) : VoiceKeepAlive {
    private var promoted = false
    private var standbyHeld = false
    private var onStandbyEnd: (() -> Unit)? = null

    /** True while the active turn is held by the user-owned voice call service rather than wake standby. */
    val isPromotedToUserVoice: Boolean get() = promoted

    override fun hold(onEnd: () -> Unit, onLost: () -> Unit): Boolean {
        promoted = false
        standbyHeld = false
        onStandbyEnd = null
        val userOwned = voiceKeepAlive?.hold(
            onEnd = onEnd,
            onLost = {
                promoted = false
                if (!standbyArmed()) onLost()
            },
        ) == true
        if (userOwned) {
            promoted = true
            return true
        }
        if (standbyArmed()) {
            standbyHeld = true
            onStandbyEnd = onEnd
            return true
        }
        return false
    }

    override fun release() {
        val wasPromoted = promoted
        promoted = false
        standbyHeld = false
        onStandbyEnd = null
        if (wasPromoted) voiceKeepAlive?.release()
    }

    /** Cancels an unpromoted feature-owned capture without stopping an already user-owned Talk/Live turn. */
    fun onStandbyStopped() {
        if (standbyHeld && !promoted) {
            val end = onStandbyEnd
            standbyHeld = false
            onStandbyEnd = null
            end?.invoke()
        }
    }
}

/**
 * App/service-scoped owner for a phone wake phrase detected while no Activity or screen ViewModel is open.
 *
 * Reuses only a verified existing [ChatHost.session] whose account/profile lifetime ([ChatHost.ownerVersion]),
 * current gateway ([GatewayRepository]), and stored credentials ([AuthApi]) match and are not expired. Never invents
 * a new chat, never silently redirects on unknown/stale provenance, and never forces visible UI open.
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
    private val appScope: CoroutineScope,
    private val keepAlive: BackgroundWakeVoiceKeepAlive,
    speechStreams: SpeechStreams? = null,
    private val deviceLock: DeviceLock = DeviceLock.None,
    liveCalls: LiveCalls? = null,
    private val canRecord: () -> Boolean = { true },
    private val standbyArmed: () -> Boolean = { true },
    private val canPlaySpeech: () -> Boolean = { hasSpeechPlayback },
    private val dispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
) {
    val voice = VoiceController(
        audio = audio,
        recorder = recorder,
        player = player,
        scope = appScope,
        appScope = appScope,
        keepAlive = keepAlive,
        speechStreams = speechStreams,
        deviceLock = deviceLock,
        liveCalls = liveCalls,
    )

    val chat: StateFlow<VoiceChatState> = voice.chat

    private var pendingLaunchJob: Job? = null
    private var watchJob: Job? = null

    /**
     * Dispatches a background wake detection to Talk or Live on the verified existing chat session.
     * Returns false immediately if synchronous preconditions fail (no verified chat, stale owner, locked, busy,
     * no mic/privacy/standby/playback).
     */
    fun startWake(endMs: Int): Boolean {
        if (pendingLaunchJob?.isActive == true) return false
        val session = host.session.value ?: return false
        val expectedOwner = host.ownerVersion.value
        if (!passesSyncGates(session, expectedOwner)) return false
        pendingLaunchJob = appScope.launch(dispatcher) {
            try {
                val currentGateway = gateways.current()?.gatewayUrl
                if (currentGateway != session.gateway) return@launch
                if (!auth.hasStoredSession(session.gateway)) return@launch
                if (!passesSyncGates(session, expectedOwner)) return@launch
                if (connection.state.value is ConnectionState.Idle) {
                    connection.start(session.gateway)
                }
                val prefs = settings.settings.value
                val pauseMs = (prefs?.voicePause ?: VoicePause.Normal).millis
                val mode = phoneVoiceMode(prefs?.phoneLive == true)
                voice.startChat(
                    session = session,
                    gateway = session.gateway,
                    profile = session.profile,
                    pauseMs = pauseMs,
                    mode = mode,
                    wakeEndMs = endMs,
                )
                // Out of sight: Talk ends cleanly at Ready after its single request, and an unheld chat stops at once.
                voice.onBackground()
                watchSessionIntegrity(session, expectedOwner)
            } finally {
                if (pendingLaunchJob === coroutineContext[Job]) pendingLaunchJob = null
            }
        }
        return true
    }

    /**
     * Called when the user taps Stop on the wake-standby notification or revokes standby.
     * Cancels any pending unstarted launch and any unpromoted feature-owned capture, while leaving an already
     * user-owned Talk/Live session undisturbed.
     */
    fun onStandbyStopped() {
        pendingLaunchJob?.cancel()
        pendingLaunchJob = null
        keepAlive.onStandbyStopped()
    }

    private fun passesSyncGates(session: dev.hermeskotlin.core.chat.ChatSession, expectedOwner: Long): Boolean {
        if (host.session.value !== session) return false
        if (session.ownerVersion != expectedOwner || host.ownerVersion.value != expectedOwner) return false
        if (session.state.value.storedSessionId.isNullOrBlank()) return false
        val connState = connection.state.value
        if (connState is ConnectionState.SessionExpired) return false
        val connectedGateway = (connState as? ConnectionState.Connected)?.gateway
        if (connectedGateway != null && connectedGateway != session.gateway) return false
        if (deviceLock.locked()) return false
        if (!canRecord() || !standbyArmed() || !canPlaySpeech()) return false
        if (VoiceMedia.busyNow() || VoiceChats.on) return false
        if (voice.chat.value.phase != VoicePhase.Off) return false
        return true
    }

    private fun watchSessionIntegrity(session: dev.hermeskotlin.core.chat.ChatSession, expectedOwner: Long) {
        watchJob?.cancel()
        watchJob = appScope.launch(dispatcher) {
            combine(host.session, host.ownerVersion, connection.state, voice.chat) { curSession, curOwner, connState, chatState ->
                val ended = chatState.phase == VoicePhase.Off
                val revoked = curSession !== session ||
                    curOwner != expectedOwner ||
                    connState is ConnectionState.SessionExpired ||
                    (connState as? ConnectionState.Connected)?.gateway?.let { it != session.gateway } == true
                ended to revoked
            }.first { (ended, revoked) ->
                if (revoked && !ended) voice.stopChat()
                ended || revoked
            }
        }
    }
}
