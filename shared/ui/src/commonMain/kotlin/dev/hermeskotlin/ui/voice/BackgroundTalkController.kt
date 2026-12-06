package dev.hermeskotlin.ui.voice

import dev.hermeskotlin.core.chat.ChatHost
import dev.hermeskotlin.core.chat.ChatSession
import dev.hermeskotlin.core.connection.ConnectionState
import dev.hermeskotlin.core.connection.GatewayConnection
import dev.hermeskotlin.core.gateway.GatewayRepository
import dev.hermeskotlin.core.gateway.GatewayUrl
import dev.hermeskotlin.core.settings.SettingsStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch

/**
 * Platform permission, competing-audio, and transient focus gate for hidden Talk.
 * Never requests audio focus during standby; fails closed when capture or focus is disallowed.
 */
interface BackgroundTalkAudioGate {
    /** True when microphone capture permission is currently granted. */
    fun hasMicrophonePermission(): Boolean

    /** True when competing active media playback or a telecom/VoIP call has audio precedence. */
    fun competingAudioActive(): Boolean

    /**
     * Requests transient audio focus for an active hidden Talk turn. [onFocusLost] runs if another app or call takes
     * permanent audio focus while Talk runs. Returns false if focus is refused.
     */
    fun acquireFocus(onFocusLost: () -> Unit): Boolean

    /** Releases any transient audio focus held by hidden Talk. */
    fun releaseFocus()
}

/**
 * A verified chat target eligible for hidden Talk: bound to the currently signed-in gateway, the live [ChatHost]
 * account/profile lifetime ([ownerVersion]), and an already-existing stored session ([storedSessionId]).
 */
data class VerifiedTalkTarget(
    val session: ChatSession,
    val gateway: GatewayUrl,
    val profile: String?,
    val storedSessionId: String,
    val ownerVersion: Long,
)

/**
 * App-scoped Talk command for headset presses delivered while Kyllene's UI is hidden or the screen is locked.
 *
 * Runs without any Activity or screen ViewModel, reuses [ChatHost] to prove the signed-in gateway/account/profile and
 * existing stored chat, never creates a new chat or opens the microphone in standby, and preserves precedence for
 * Phone Live, foreground/live/chained/Watch calls, Read aloud, dictation, and competing active playback.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class BackgroundTalkController(
    private val host: ChatHost,
    private val gateways: GatewayRepository,
    private val connection: GatewayConnection,
    private val settings: SettingsStore,
    val voice: VoiceController,
    private val audioGate: BackgroundTalkAudioGate,
    private val scope: CoroutineScope,
    private val isAuthorized: suspend (GatewayUrl) -> Boolean,
    private val isForegroundVisible: () -> Boolean = { false },
    private val isWatchCallActive: () -> Boolean = { false },
    private val isReadAloudActive: () -> Boolean = { false },
    private val isDictationActive: () -> Boolean = { false },
    private val isProfileAllowed: (ChatSession) -> Boolean = { true },
    private val extraSignals: List<Flow<*>> = emptyList(),
) {
    /** Notified whenever eligibility, Talk phase, or precedence changes so platform session state stays synced. */
    var onStateChanged: (() -> Unit)? = null

    private var watchJobs: List<Job> = emptyList()
    private var verifiedAuth: Pair<Long, GatewayUrl>? = null
    private var activeTarget: VerifiedTalkTarget? = null
    private var turnGeneration = 0L
    private var focusHeld = false

    private val _active = MutableStateFlow(false)

    /** True while this controller currently owns an active hidden Talk turn. */
    val active: StateFlow<Boolean> = _active.asStateFlow()

    /** Begins observing [ChatHost], connection, settings, voice activity, and platform signals. */
    fun start() {
        if (watchJobs.isNotEmpty()) return
        val sessionIdFlow = host.session
            .flatMapLatest { session -> session?.state?.map { it.storedSessionId } ?: flowOf(null) }
            .distinctUntilChanged()
        val scopeFlow = combine(
            host.session,
            host.ownerVersion,
            gateways.list,
            connection.state,
            settings.settings,
        ) { _, _, _, _, _ -> Unit }
        val signals: List<Flow<Any?>> = listOf(
            scopeFlow,
            sessionIdFlow,
            VoiceChats.changes,
            voice.chat.map { it.phase to it.manual }.distinctUntilChanged(),
        ) + extraSignals

        watchJobs = listOf(
            scope.launch {
                merge(*signals.toTypedArray()).collect {
                    reconcile()
                }
            },
        )
    }

    /** Stops observing and releases any active hidden Talk turn and audio focus. */
    fun stop() {
        watchJobs.forEach { it.cancel() }
        watchJobs = emptyList()
        stopHiddenTalk()
        verifiedAuth = null
        onStateChanged?.invoke()
    }

    /** Re-evaluates authorization for the current candidate target and tears down invalid hidden Talk turns. */
    suspend fun refreshAuthorization() {
        reconcile()
    }

    /**
     * Whether Android's Talk `MediaSession` should currently be active (with honest non-playing standby state when idle).
     * Yields immediately whenever Read aloud, Phone Live, dictation, or a non-manual call has precedence, or when no
     * eligible signed-in target is armed.
     */
    val sessionShouldBeActive: Boolean
        get() {
            if (isReadAloudActive() || VoiceChats.reading || isDictationActive() || VoiceChats.dictating || isWatchCallActive()) {
                return false
            }
            if (activeManualTalk() != null) return true
            if (VoiceChats.on) return false
            val prefs = settings.settings.value ?: return false
            if (prefs.phoneLive) return false
            if (!audioGate.hasMicrophonePermission()) return false
            return verifiedTarget() != null
        }

    /**
     * Handles one headset Talk press event delivered from the platform media-button entry.
     * Shares `(device, downTime)` deduplication with foreground [VoiceButton] without suppressing later presses.
     */
    fun onPress(down: Boolean, repeat: Int, downTime: Long, device: Int): Boolean {
        VoiceButton.dedupCheck(down, repeat, downTime, device)?.let { return it }
        if (isReadAloudActive() || VoiceChats.reading || isDictationActive() || VoiceChats.dictating || isWatchCallActive()) {
            return false
        }
        val active = activeManualTalk()
        if (active != null) {
            val action = voicePress(active.chat.value, canStart = false)
            if (action == VoicePress.None) return false
            VoiceButton.rememberActed(downTime, device)
            when (action) {
                VoicePress.Send -> active.sendNow()
                VoicePress.Record -> active.talk()
                VoicePress.Wait -> Unit
                VoicePress.Start, VoicePress.None -> Unit
            }
            onStateChanged?.invoke()
            return true
        }
        // Another voice chat (live call or chained chat) owns audio.
        if (VoiceChats.on) return false
        // Foreground UI owns starts through HeraldActivity -> VoiceButton when visible.
        if (isForegroundVisible()) return false
        val prefs = settings.settings.value ?: return false
        if (prefs.phoneLive) return false
        if (!audioGate.hasMicrophonePermission() || audioGate.competingAudioActive()) return false
        val target = verifiedTarget() ?: return false
        releaseFocusIfHeld()
        if (connection.state.value is ConnectionState.Reconnecting) connection.retry()
        val generation = ++turnGeneration
        activeTarget = target
        val started = voice.startBackgroundTalk(
            session = target.session,
            gateway = target.gateway,
            profile = target.profile,
            pauseMs = prefs.voicePause.millis,
            prepareCapture = {
                prepareAdmittedCapture(target, generation)
            },
        )
        if (!started) {
            if (turnGeneration == generation) {
                activeTarget = null
            }
            onStateChanged?.invoke()
            return false
        }
        _active.value = true
        VoiceButton.rememberActed(downTime, device)
        onStateChanged?.invoke()
        return true
    }

    /** Explicit End (e.g., MediaSession stop or notification action): discards an in-flight Talk turn cleanly. */
    fun end() {
        val active = activeManualTalk()
        if (active === voice && voice.chat.value.phase == VoicePhase.Connecting) {
            stopHiddenTalk()
        } else if (active != null) {
            active.end()
        } else if (voice.chat.value.phase != VoicePhase.Off) {
            stopHiddenTalk()
        }
        if (voice.chat.value.phase == VoicePhase.Off) {
            turnGeneration++
            activeTarget = null
            releaseFocusIfHeld()
            _active.value = false
        }
        onStateChanged?.invoke()
    }

    /** Returns the currently active manual Talk controller anywhere in the app (foreground or background), or null. */
    private fun activeManualTalk(): VoiceController? {
        if (voice.chat.value.manual && voice.chat.value.phase != VoicePhase.Off) return voice
        return VoiceChats.activeManual
    }

    /** Candidate target proven synchronously from [ChatHost], [GatewayRepository], and [GatewayConnection]. */
    private fun candidateTarget(): VerifiedTalkTarget? {
        val session = host.session.value ?: return null
        val ownerVersion = host.ownerVersion.value
        if (session.ownerVersion != ownerVersion) return null
        val storedId = session.state.value.storedSessionId?.takeIf { it.isNotBlank() } ?: return null
        val currentGateway = gateways.list.value.current?.gatewayUrl ?: return null
        if (session.gateway != currentGateway) return null
        val conn = connection.state.value
        if (conn is ConnectionState.SessionExpired || conn is ConnectionState.Failed) return null
        if (conn is ConnectionState.Connected && conn.gateway != session.gateway) return null
        if (!isProfileAllowed(session)) return null
        return VerifiedTalkTarget(session, session.gateway, session.profile, storedId, ownerVersion)
    }

    /** Target that also passed fresh authorization verification for its `(ownerVersion, gateway)`. */
    fun verifiedTarget(): VerifiedTalkTarget? {
        val candidate = candidateTarget() ?: return null
        return candidate.takeIf { verifiedAuth == (it.ownerVersion to it.gateway) }
    }

    /**
     * Runs only after the microphone foreground service has positively acknowledged foreground admission.
     * Re-validates generation, scope, fresh authorization, permissions, and competing audio before requesting
     * transient audio focus and allowing microphone capture.
     */
    private suspend fun prepareAdmittedCapture(target: VerifiedTalkTarget, generation: Long): Boolean {
        if (turnGeneration != generation || activeTarget !== target) return false
        if (!isTurnStillEligible(target)) return false
        if (!audioGate.hasMicrophonePermission() || audioGate.competingAudioActive()) return false
        val authorizedNow = isAuthorized(target.gateway)
        if (!authorizedNow) {
            verifiedAuth = null
            return false
        }
        if (turnGeneration != generation || activeTarget !== target || !isTurnStillEligible(target)) return false
        if (!audioGate.hasMicrophonePermission() || audioGate.competingAudioActive()) return false
        val focused = audioGate.acquireFocus(onFocusLost = {
            if (turnGeneration == generation) {
                onFocusLost()
            }
        })
        if (!focused) return false
        focusHeld = true
        return true
    }

    private fun isTurnStillEligible(target: VerifiedTalkTarget): Boolean =
        host.session.value === target.session &&
            host.ownerVersion.value == target.ownerVersion &&
            target.session.state.value.storedSessionId == target.storedSessionId &&
            gateways.list.value.current?.gatewayUrl == target.gateway &&
            connection.state.value !is ConnectionState.SessionExpired &&
            connection.state.value !is ConnectionState.Failed &&
            (connection.state.value as? ConnectionState.Connected)?.let { it.gateway == target.gateway } != false &&
            settings.settings.value?.phoneLive == false &&
            !isWatchCallActive() &&
            !isReadAloudActive() &&
            !VoiceChats.reading &&
            !isDictationActive() &&
            !VoiceChats.dictating &&
            isProfileAllowed(target.session)

    private suspend fun reconcile() {
        val ownRunning = voice.chat.value.phase != VoicePhase.Off
        if (!ownRunning) {
            activeTarget = null
            releaseFocusIfHeld()
            _active.value = false
        } else {
            val runningTarget = activeTarget
            val stillValid = runningTarget != null && isTurnStillEligible(runningTarget)
            if (!stillValid) {
                stopHiddenTalk()
            }
        }

        val candidate = candidateTarget()
        if (candidate == null) {
            verifiedAuth = null
        } else {
            val authKey = candidate.ownerVersion to candidate.gateway
            if (verifiedAuth != authKey) {
                verifiedAuth = null
                val ok = isAuthorized(candidate.gateway)
                val now = candidateTarget()
                if (ok && now != null && (now.ownerVersion to now.gateway) == authKey) {
                    verifiedAuth = authKey
                }
            }
        }
        onStateChanged?.invoke()
    }

    private fun onFocusLost() {
        stopHiddenTalk()
        onStateChanged?.invoke()
    }

    private fun stopHiddenTalk() {
        turnGeneration++
        activeTarget = null
        releaseFocusIfHeld()
        _active.value = false
        if (voice.chat.value.phase != VoicePhase.Off) {
            voice.stopChat()
        }
    }

    private fun releaseFocusIfHeld() {
        if (!focusHeld) return
        focusHeld = false
        audioGate.releaseFocus()
    }
}
