package dev.hermeskotlin.core.voice

import android.content.Context
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Read aloud with the phone's own [TextToSpeech] engine. The reply is synthesized into a clip in
 * Herald's cache and then played by [SpeechPlayer], so the background service, media session and
 * pause/resume work as they do for the gateway's voice, with no request sent to the gateway.
 */
@Suppress("DEPRECATION")
class AndroidDeviceSpeech(private val context: Context) : DeviceSpeech {
    /** TextToSpeech is bound once and reused; syntheses run one at a time. */
    private val mutex = Mutex()
    private var engine: TextToSpeech? = null

    override suspend fun speak(text: String): SpokenAudio = mutex.withLock {
        val file = withContext(Dispatchers.IO) {
            File.createTempFile("hermes-device-speech-", ".wav", context.cacheDir)
        }
        try {
            withContext(Dispatchers.Main) { synthesize(text, file) }
            withContext(Dispatchers.IO) { SpokenAudio(file.readBytes(), "audio/wav") }
        } finally {
            withContext(NonCancellable + Dispatchers.IO) { file.delete() }
        }
    }

    private suspend fun synthesize(text: String, file: File) {
        val tts = engine ?: connect().also { engine = it }
        val utteranceId = "read-aloud-${UUID.randomUUID()}"
        suspendCancellableCoroutine { continuation ->
            tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(id: String?) = Unit

                override fun onDone(id: String?) {
                    if (id == utteranceId && continuation.isActive) continuation.resume(Unit)
                }

                override fun onError(id: String?) {
                    if (id == utteranceId && continuation.isActive) {
                        continuation.resumeWithException(IllegalStateException("The phone’s text-to-speech couldn’t read the reply."))
                    }
                }

                override fun onError(id: String?, errorCode: Int) {
                    if (id == utteranceId && continuation.isActive) {
                        continuation.resumeWithException(IllegalStateException("The phone’s text-to-speech couldn’t read the reply ($errorCode)."))
                    }
                }

                override fun onStop(id: String?, interrupted: Boolean) {
                    if (id == utteranceId && continuation.isActive) {
                        continuation.resumeWithException(CancellationException("Read aloud stopped."))
                    }
                }
            })
            val queued = try {
                tts.synthesizeToFile(text, null, file, utteranceId)
            } catch (e: RuntimeException) {
                -1
            }
            if (queued != TextToSpeech.SUCCESS && continuation.isActive) {
                continuation.resumeWithException(IllegalStateException("The phone’s text-to-speech couldn’t read the reply."))
            }
            continuation.invokeOnCancellation { runCatching { tts.stop() } }
        }
    }

    /** Binds the default text-to-speech engine, waiting for Android to say it is ready. */
    private suspend fun connect(): TextToSpeech = suspendCancellableCoroutine { continuation ->
        var created: TextToSpeech? = null
        var status: Int? = null
        fun deliver(tts: TextToSpeech, state: Int) {
            if (!continuation.isActive) return
            if (state == TextToSpeech.SUCCESS) {
                continuation.resume(tts)
            } else {
                runCatching { tts.shutdown() }
                continuation.resumeWithException(DeviceSpeechUnavailable())
            }
        }
        val listener = TextToSpeech.OnInitListener { state ->
            if (!continuation.isActive) return@OnInitListener
            val tts = created
            if (tts == null) {
                // Android can call back before the constructor returns.
                status = state
            } else {
                deliver(tts, state)
            }
        }
        try {
            created = TextToSpeech(context.applicationContext, listener)
        } catch (e: RuntimeException) {
            if (continuation.isActive) continuation.resumeWithException(DeviceSpeechUnavailable())
            return@suspendCancellableCoroutine
        }
        status?.let { state -> created?.let { tts -> deliver(tts, state) } }
        continuation.invokeOnCancellation { runCatching { created?.shutdown() } }
    }
}
