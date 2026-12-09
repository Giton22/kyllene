package dev.hermeskotlin.core.voice

import kotlinx.coroutines.flow.StateFlow

/**
 * Keeps a voice chat going while Herald is out of sight (the screen off, another app in front), the way a
 * phone call does. On Android, a microphone foreground service with an ongoing notification.
 */
interface VoiceKeepAlive {
    /**
     * Holds the voice chat up until [release]. [onEnd] runs when the person ends it from outside the app (the
     * notification's End). False when the platform refused at once, and [onLost] runs when it refuses later;
     * either way the chat should end when the app goes away.
     */
    fun hold(onEnd: () -> Unit, onLost: () -> Unit = {}): Boolean

    suspend fun registerLiveCall(name: String, onMute: (Boolean) -> Unit, onEnd: () -> Unit): LiveSystemCall? = null

    /** ID of the currently registered incoming call, while it can be accepted or attached. */
    val incomingLiveCall: StateFlow<String?>? get() = null

    suspend fun attachIncomingLiveCall(id: String, onMute: (Boolean) -> Unit, onEnd: () -> Unit): LiveSystemCall? = null

    /** Ends the matching answered system call so it can continue in-app. False if the call is gone. */
    suspend fun handOffIncomingCallToApp(id: String): Boolean = false

    /** Why the matching incoming call ended before voice was ready. A hang-up needs no error. */
    fun incomingCallFailure(id: String): IncomingSystemCallFailure? = null

    /** Whether this device can register calls with Android Telecom. */
    fun supportsAndroidCallControls(): Boolean = false

    fun release()
}

enum class IncomingSystemCallFailure { ActivationRejected, PickupTimedOut }

interface LiveSystemCall {
    val audioOutput: LiveAudioOutput? get() = null

    /** Makes the registered call active. Throws if the platform rejects activation. */
    suspend fun activate()
    fun close()
}
