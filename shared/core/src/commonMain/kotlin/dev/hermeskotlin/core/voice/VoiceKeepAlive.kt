package dev.hermeskotlin.core.voice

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

    /**
     * Holds the voice chat up and invokes [onAdmitted] once the platform foreground service has actually entered
     * foreground mode. Defaults to immediate admission for implementations without asynchronous service startup.
     */
    fun holdWithAdmission(
        onEnd: () -> Unit,
        onLost: () -> Unit = {},
        onAdmitted: () -> Unit = {},
    ): Boolean = hold(onEnd, onLost).also { queued -> if (queued) onAdmitted() }

    fun release()
}
