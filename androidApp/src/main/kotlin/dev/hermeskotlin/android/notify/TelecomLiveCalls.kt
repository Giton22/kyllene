package dev.hermeskotlin.android.notify

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.telecom.DisconnectCause
import android.telecom.PhoneAccountHandle
import android.telecom.TelecomManager
import android.util.Log
import androidx.core.net.toUri
import androidx.core.telecom.CallAttributesCompat
import androidx.core.telecom.CallControlResult
import androidx.core.telecom.CallControlScope
import androidx.core.telecom.CallEndpointCompat
import androidx.core.telecom.CallsManager
import dev.hermeskotlin.core.settings.SettingsStore
import dev.hermeskotlin.core.settings.canUseAndroidSystemCalling
import dev.hermeskotlin.core.voice.IncomingSystemCallFailure
import dev.hermeskotlin.core.voice.LiveAudioOutput
import dev.hermeskotlin.core.voice.LiveAudioRoute
import dev.hermeskotlin.core.voice.LiveAudioRouteKind
import dev.hermeskotlin.core.voice.LiveAudioRoutes
import dev.hermeskotlin.core.voice.LiveSystemCall
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** Reports live voice to Telecom while Kyllene continues to own the phone UI. */
internal class TelecomLiveCalls(private val context: Context, private val settings: SettingsStore) {
    private val calls by lazy { CallsManager(context) }
    private val manager = context.getSystemService(TelecomManager::class.java)
    @Suppress("DEPRECATION") // FEATURE_CONNECTION_SERVICE is the platform feature before Android 13.
    val supported = manager != null && context.packageManager.hasSystemFeature(
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) PackageManager.FEATURE_TELECOM
        else PackageManager.FEATURE_CONNECTION_SERVICE,
    )
    private val scope = CoroutineScope(Dispatchers.Main.immediate)
    private var accountReady = false
    private var pending: Registration? = null
    private val _name = MutableStateFlow<String?>(null)
    val name = _name.asStateFlow()
    private val _incoming = MutableStateFlow<String?>(null)
    val incoming = _incoming.asStateFlow()
    private var failedIncoming: Pair<String, IncomingSystemCallFailure>? = null

    fun incomingFailure(id: String): IncomingSystemCallFailure? = failedIncoming?.takeIf { it.first == id }?.second

    private fun prepareAccount(): Boolean {
        if (accountReady) return true
        return runCatching {
            calls.registerAppWithTelecom(CallsManager.CAPABILITY_BASELINE)
            accountReady = true
            // Retire the previous system-managed account for this installation after registration succeeds.
            val legacy = PhoneAccountHandle(ComponentName(context, LEGACY_SERVICE), "live-voice")
            runCatching { manager?.unregisterPhoneAccount(legacy) }
                .onFailure { Log.w(TAG, "Couldn't remove the previous Kyllene calling account", it) }
        }.onFailure { Log.w(TAG, "Couldn't register Kyllene with Telecom", it) }.isSuccess
    }

    private fun enabled(): Boolean =
        settings.settings.value?.canUseAndroidSystemCalling(supported) == true && prepareAccount()

    suspend fun register(name: String, onMute: (Boolean) -> Unit, onEnd: () -> Unit): LiveSystemCall? {
        if (pending != null || !enabled()) return null
        val call = Registration(name).apply { attach(onMute, onEnd) }
        start(call)
        var registered = false
        try {
            registered = withTimeoutOrNull(5_000) { call.created.await() } == true
            return call.takeIf { registered }
        } finally {
            if (!registered) call.close()
        }
    }

    fun ring(id: String, name: String, onAnswer: () -> Unit, onReject: () -> Unit) {
        if (pending != null || !enabled()) return
        start(Registration(name, id, onAnswer, onReject))
    }

    private fun start(call: Registration) {
        pending = call
        call.job = scope.launch {
            try {
                calls.addCall(
                    call.attributes,
                    onAnswer = { call.answerFromTelecom() },
                    onDisconnect = { call.endedByTelecom() },
                    onSetActive = {},
                    onSetInactive = { error("Hold is unavailable") },
                ) {
                    call.control = this
                    if (pending !== call) return@addCall
                    if (call.incomingId != null) _incoming.value = call.incomingId
                    call.publishAttachment()
                    call.observeEndpoints(this)
                    call.created.complete(true)
                    launch { isMuted.collect(call::updateMute) }
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                Log.w(TAG, "Couldn't register the Kyllene voice session with Telecom", error)
            } finally {
                call.created.complete(false)
                if (pending === call) call.registrationEnded()
            }
        }
    }

    /** A tap on Kyllene's incoming notification uses the same pending call as Android Auto. */
    fun answerFromPhone(id: String): Boolean {
        val call = pending?.takeIf { it.incomingId == id && it.control != null } ?: return false
        call.claimFromPhone()
        return true
    }

    suspend fun attachIncoming(id: String, onMute: (Boolean) -> Unit, onEnd: () -> Unit): LiveSystemCall? {
        val call = answeredIncoming(id) ?: return null
        if (!call.awaitAnswer() || pending !== call) return null
        return call.apply { attach(onMute, onEnd) }
    }

    suspend fun handOffIncomingCallToApp(id: String): Boolean {
        val call = answeredIncoming(id) ?: return false
        val answered = call.awaitAnswer()
        call.close()
        return answered
    }

    private fun answeredIncoming(id: String): Registration? =
        pending?.takeIf { it.incomingId == id && it.accepted }

    fun stopRinging(id: String) {
        pending?.takeIf { it.incomingId == id && !it.accepted }?.close()
    }

    fun finishIncoming(id: String) {
        pending?.takeIf { it.incomingId == id }?.close()
    }

    fun abortIncoming(id: String) {
        pending?.takeIf { it.incomingId == id }?.abort()
    }

    private inner class Registration(
        name: String,
        val incomingId: String? = null,
        private val answer: () -> Unit = {},
        private val rejection: () -> Unit = {},
    ) : LiveSystemCall {
        val attributes = kylleneCallAttributes(name, incomingId != null)
        val created = CompletableDeferred<Boolean>()
        var job: Job? = null
        var control: CallControlScope? = null
        val accepted get() = pickup.accepted
        private var answeredByTelecom = false
        private var closed = false
        private var activated = false
        private var muted = false
        private var mute: (Boolean) -> Unit = {}
        private var end: (() -> Unit)? = null
        private var phoneAnswer: Deferred<Boolean>? = null
        private val currentEndpoint = MutableStateFlow<CallEndpointCompat?>(null)
        private val endpoints = MutableStateFlow<List<CallEndpointCompat>>(emptyList())
        private val routeIds = mutableMapOf<String, Int>()
        private val audioRoutes = MutableStateFlow(LiveAudioRoutes())
        override val audioOutput: LiveAudioOutput = object : LiveAudioOutput {
            override val state = audioRoutes.asStateFlow()

            override suspend fun select(id: Int): Boolean {
                val call = control ?: return false
                if (closed || !activated) return false
                val endpoint = endpoints.value.firstOrNull { routeIds[it.identifier.toString()] == id } ?: return false
                return call.requestEndpointChange(endpoint) is CallControlResult.Success
            }
        }
        private val pickup = TelecomPickup(scope) { failPickup(IncomingSystemCallFailure.PickupTimedOut) }

        private fun failPickup(failure: IncomingSystemCallFailure) {
            if (closed) return
            incomingId?.let { failedIncoming = it to failure }
            close()
            rejection()
        }

        fun attach(onMute: (Boolean) -> Unit, onEnd: () -> Unit) {
            pickup.finish()
            mute = onMute
            end = onEnd
            mute(muted)
            publishAttachment()
        }

        fun publishAttachment() {
            if (end == null || pending !== this || control == null) return
            _name.value = attributes.displayName.toString()
        }

        fun observeEndpoints(call: CallControlScope) {
            call.launch { call.currentCallEndpoint.collect { currentEndpoint.value = it } }
            call.launch { call.availableEndpoints.collect { endpoints.value = it } }
            call.launch {
                combine(currentEndpoint, endpoints) { current, available ->
                    val routes = available.map { endpoint ->
                        val id = routeIds.getOrPut(endpoint.identifier.toString()) { routeIds.size }
                        val kind = when (endpoint.type) {
                            CallEndpointCompat.TYPE_EARPIECE -> LiveAudioRouteKind.Earpiece
                            CallEndpointCompat.TYPE_SPEAKER -> LiveAudioRouteKind.Speaker
                            CallEndpointCompat.TYPE_BLUETOOTH -> LiveAudioRouteKind.Bluetooth
                            CallEndpointCompat.TYPE_WIRED_HEADSET -> LiveAudioRouteKind.Headset
                            else -> LiveAudioRouteKind.Other
                        }
                        LiveAudioRoute(id, kind, endpoint.name.toString())
                    }
                    LiveAudioRoutes(routes, current?.let { routeIds[it.identifier.toString()] })
                }.collect { routes ->
                    if (!closed) audioRoutes.value = routes
                }
            }
        }

        fun abort() {
            close()
            end?.invoke()
        }

        fun updateMute(value: Boolean) {
            muted = value
            if (!closed) mute(value)
        }

        fun claimFromPhone() {
            val call = control ?: return
            if (!pickup.claimFromPhone()) return
            phoneAnswer = scope.async {
                val result = try {
                    withTimeoutOrNull(5_000) { call.answer(CallAttributesCompat.CALL_TYPE_AUDIO_CALL) }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "Couldn't answer the Kyllene call in Telecom", e)
                    null
                }
                val answered = result is CallControlResult.Success || answeredByTelecom
                if (!answered) failPickup(IncomingSystemCallFailure.ActivationRejected)
                answered
            }
        }

        fun answerFromTelecom() {
            check(incomingId != null && !closed)
            answeredByTelecom = true
            if (pickup.acceptFromSystem()) answer()
        }

        suspend fun awaitAnswer(): Boolean = (phoneAnswer?.await() ?: answeredByTelecom) && !closed

        override suspend fun activate() {
            val call = checkNotNull(control)
            check(!closed) { "The system call has ended" }
            if (activated) return
            val active = if (incomingId != null) awaitAnswer() else call.setActive() is CallControlResult.Success
            check(active && !closed) { "Android rejected call activation" }
            activated = true
            call.launch { call.preferInitialSpeaker(currentEndpoint, endpoints) }
        }

        override fun close() {
            if (closed) return
            clear()
            val call = control
            if (call == null) job?.cancel()
            else scope.launch {
                try {
                    withTimeoutOrNull(5_500) { call.disconnect(DisconnectCause(DisconnectCause.LOCAL)) }
                } finally {
                    job?.cancel()
                }
            }
        }

        fun endedByTelecom() {
            if (closed) return
            clear()
            end?.invoke() ?: rejection()
        }

        fun registrationEnded() {
            val wasRegistered = control != null
            clear()
            // If Telecom refused registration, Kyllene's ordinary voice or ringing UI can carry on.
            if (wasRegistered) end?.invoke() ?: rejection()
        }

        private fun clear() {
            closed = true
            audioRoutes.value = LiveAudioRoutes()
            pickup.finish()
            if (pending === this) {
                pending = null
                _name.value = null
                _incoming.value = null
            }
        }
    }

    private companion object {
        const val TAG = "KylleneTelecom"
        const val LEGACY_SERVICE = "dev.hermeskotlin.android.notify.ManagedCallService"
    }
}

/** A remote answer has to reach the phone UI. A claimed call gets time for unlock, permissions and lookup. */
internal class TelecomPickup(private val scope: CoroutineScope, private val onTimeout: () -> Unit) {
    private var watchdog: Job? = null
    private var claimed = false
    var accepted = false
        private set

    fun acceptFromSystem(): Boolean {
        if (accepted) return false
        accepted = true
        watch(20_000)
        return true
    }

    /** True when the phone must ask Telecom to answer. A system answer already did that. */
    fun claimFromPhone(): Boolean {
        if (claimed) return false
        claimed = true
        val needsAnswer = !accepted
        accepted = true
        watch(60_000)
        return needsAnswer
    }

    fun finish() {
        watchdog?.cancel()
        watchdog = null
    }

    private fun watch(timeoutMs: Long) {
        finish()
        watchdog = scope.launch {
            delay(timeoutMs)
            onTimeout()
        }
    }
}

private suspend fun CallControlScope.preferInitialSpeaker(
    currentEndpoint: StateFlow<CallEndpointCompat?>,
    endpoints: StateFlow<List<CallEndpointCompat>>,
) {
    try {
        withTimeoutOrNull(1_500) {
            combine(currentEndpoint, endpoints) { current, available ->
                current != null && current.type != CallEndpointCompat.TYPE_UNKNOWN && available.isNotEmpty()
            }.first { it }
            currentEndpoint.value?.let { initialTelecomSpeaker(it, endpoints.value) }?.let { requestEndpointChange(it) }
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w("KylleneTelecom", "Couldn't prefer the speaker for the call", e)
    }
}

internal fun initialTelecomSpeaker(current: CallEndpointCompat, available: List<CallEndpointCompat>): CallEndpointCompat? {
    if (current.type != CallEndpointCompat.TYPE_EARPIECE) return null
    if (available.any {
            it.type == CallEndpointCompat.TYPE_BLUETOOTH || it.type == CallEndpointCompat.TYPE_WIRED_HEADSET ||
                it.type == CallEndpointCompat.TYPE_STREAMING
        }) return null
    return available.firstOrNull { it.type == CallEndpointCompat.TYPE_SPEAKER }
}

internal fun kylleneCallAttributes(name: String, incoming: Boolean): CallAttributesCompat {
    val label = name.ifBlank { "Kyllene" }
    return CallAttributesCompat(
        displayName = label,
        // Some surfaces show the address while dialing. Telecom assigns the actual call a separate ID.
        address = "sip:${Uri.encode(label)}@kyllene.invalid".toUri(),
        direction = if (incoming) CallAttributesCompat.DIRECTION_INCOMING else CallAttributesCompat.DIRECTION_OUTGOING,
        callCapabilities = 0,
        isLogExcluded = true,
    )
}
