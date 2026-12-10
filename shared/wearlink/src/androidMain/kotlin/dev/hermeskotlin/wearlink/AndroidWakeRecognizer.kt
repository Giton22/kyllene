package dev.hermeskotlin.wearlink

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import android.speech.RecognitionListener
import android.speech.RecognitionService
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume

/**
 * One session of the device's own [SpeechRecognizer] for [WakeLoop], on the main thread as it must be.
 *
 * The on-device recognizer where Android says it has one (Android 12 and later,
 * [SpeechRecognizer.isOnDeviceRecognitionAvailable]); only that one is known to stay on the device. Otherwise the
 * device's installed recognition service, asked to prefer offline: that is a request, and where the service sends the
 * audio is up to it. Never this app's own assistant stub (Android can pick it as the default, but it recognizes
 * nothing). Partial results are asked for, so a phrase is caught as it's said; [korean] asks for Korean. A
 * session cancelled or replaced passes nothing on afterwards, and always lets go of the microphone. A session the
 * recognizer has made no progress in for [stallMs] (not ready, no start or end of speech, no words; sound levels don't
 * count) is over: quietly once it had listened, as a failure if it never did, so a recognizer that hangs is replaced
 * rather than left to seem to listen. While words keep coming, it is never cut short.
 */
class AndroidWakeRecognizer(
    private val context: Context,
    /** Whether Android has an on-device recognizer here; the platform's answer unless a test says otherwise. */
    private val onDeviceAvailable: (Context) -> Boolean = ::platformOnDevice,
    /** When true (background wake), only an on-device recognizer is allowed; never falls back to off-device services. */
    private val onDeviceOnly: Boolean = false,
    /** Creates the on-device recognizer; Android 12+ platform API unless overridden in tests. */
    private val createOnDevice: (Context) -> SpeechRecognizer = ::platformCreateOnDevice,
    private val stallMs: Long = SESSION_STALL_MS,
    private val clock: () -> Long = SystemClock::elapsedRealtime,
    private val korean: () -> Boolean,
) : WakeRecognizer {

    /** Whether this device can run it at all; null if it can, else why not. */
    fun unavailable(): String? = when {
        onDevice() -> null
        onDeviceOnly -> NO_ON_DEVICE_RECOGNIZER
        component() == null -> NO_RECOGNIZER
        else -> null
    }

    private fun onDevice(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && onDeviceAvailable(context)

    override suspend fun session(onReady: () -> Unit, onText: (String) -> Unit): WakeSessionEnd = withContext(Dispatchers.Main) {
        val local = onDevice()
        if (!local && onDeviceOnly) return@withContext WakeSessionEnd.Unavailable(NO_ON_DEVICE_RECOGNIZER)
        val selected = if (local) null else component() ?: return@withContext WakeSessionEnd.Unavailable(NO_RECOGNIZER)
        val recognizer = try {
            if (local) createOnDevice(context)
            // The exact component found, never null (which would ask Android to choose its default again).
            else SpeechRecognizer.createSpeechRecognizer(context, checkNotNull(selected))
        } catch (e: RuntimeException) {
            return@withContext WakeSessionEnd.Unavailable(e.message ?: if (local) NO_ON_DEVICE_RECOGNIZER else NO_RECOGNIZER)
        }
        var lastEvent = clock()
        var listened = false
        var stop: ((WakeSessionEnd) -> Unit)? = null
        // Nothing heard from the recognizer for [stallMs]: it has hung, and the session is over.
        val watchdog = launch {
            while (true) {
                delay(STALL_CHECK_MS)
                if (clock() - lastEvent >= stallMs) {
                    stop?.invoke(if (listened) WakeSessionEnd.Quiet else WakeSessionEnd.Failed(ERROR_STALLED))
                    break
                }
            }
        }
        try {
            suspendCancellableCoroutine<WakeSessionEnd> { continuation ->
                // This session's: once it's over, whatever the recognizer still says goes nowhere.
                var over = false
                fun finish(end: WakeSessionEnd) {
                    if (over) return
                    over = true
                    if (continuation.isActive) continuation.resume(end)
                }
                stop = ::finish
                fun alive() { lastEvent = clock() }
                val heardSoFar = HashSet<String>()
                fun texts(bundle: Bundle?) {
                    if (over) return
                    bundle?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.forEach(onText)
                }
                recognizer.setRecognitionListener(object : RecognitionListener {
                    override fun onReadyForSpeech(params: Bundle?) {
                        alive()
                        listened = true
                        if (!over) onReady()
                    }
                    override fun onBeginningOfSpeech() = alive()
                    // Sound levels and raw audio aren't progress: a recognizer can keep sending them while it has hung.
                    override fun onRmsChanged(rmsdB: Float) = Unit
                    override fun onBufferReceived(buffer: ByteArray?) = Unit
                    override fun onEndOfSpeech() = alive()
                    // Only the final hypothesis counts, which comes once the utterance has ended: matched on a
                    // partial one, the request's recording could open while the same utterance goes on, and what
                    // was said after the phrase in one breath would be taken as the request.
                    // A hypothesis not heard before in this session is progress (any of them, not just the first); empty
                    // ones, ones already heard (in any order or number), or a vendor event, aren't (a recognizer can keep
                    // sending those while it has hung).
                    override fun onPartialResults(partialResults: Bundle?) {
                        val words = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                            ?.map { it.trim() }?.filter { it.isNotEmpty() }.orEmpty()
                        if (words.count { heardSoFar.add(it) } > 0) alive()
                    }
                    override fun onEvent(eventType: Int, params: Bundle?) = Unit
                    override fun onResults(results: Bundle?) {
                        texts(results)
                        finish(WakeSessionEnd.Quiet)
                    }
                    override fun onError(error: Int) = finish(
                        when (error) {
                            SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> WakeSessionEnd.Quiet
                            SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> WakeSessionEnd.Unavailable(NO_PERMISSION)
                            ERROR_LANGUAGE_NOT_SUPPORTED, ERROR_LANGUAGE_UNAVAILABLE -> WakeSessionEnd.Unavailable(NO_LANGUAGE)
                            else -> WakeSessionEnd.Failed(error)
                        },
                    )
                })
                continuation.invokeOnCancellation { over = true }
                recognizer.startListening(intent())
            }
        } finally {
            watchdog.cancel()
            // Always let go of the microphone, before anything the wake phrase starts takes it: cancelled, replaced or done.
            runCatching { recognizer.cancel() }
            runCatching { recognizer.destroy() }
        }
    }

    private fun intent(): Intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
        .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
        .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
        .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
        .putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, context.packageName)
        .putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
        .apply { if (korean()) putExtra(RecognizerIntent.EXTRA_LANGUAGE, KOREAN) }

    /** The configured or another installed recognizer, never this app's own. */
    private fun component(): ComponentName? {
        val own = context.packageName
        fun eligible(candidate: ComponentName): Boolean = candidate.packageName != own && candidate !in WATCH_ASSISTANT_STUBS
        // The system's choice is kept under a key the SDK doesn't list: a platform that won't let it be read just means
        // the installed services are looked at instead.
        val chosen = runCatching { Settings.Secure.getString(context.contentResolver, VOICE_RECOGNITION_SERVICE) }.getOrNull()
            ?.let(ComponentName::unflattenFromString)?.takeIf(::eligible)
        if (chosen != null) return chosen
        return context.packageManager.queryIntentServices(Intent(RecognitionService.SERVICE_INTERFACE), 0)
            .map { ComponentName(it.serviceInfo.packageName, it.serviceInfo.name) }
            .filter(::eligible)
            .sortedByDescending { it.packageName == GOOGLE }
            .firstOrNull()
    }

    companion object {
        /** Android 12 and later: whether an on-device recognizer is available here. */
        fun platformOnDevice(context: Context): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            runCatching { SpeechRecognizer.isOnDeviceRecognitionAvailable(context) }.getOrDefault(false)

        private fun platformCreateOnDevice(context: Context): SpeechRecognizer {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                return SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
            }
            throw IllegalStateException(NO_ON_DEVICE_RECOGNIZER)
        }

        const val NO_RECOGNIZER = "no_recognizer"
        const val NO_ON_DEVICE_RECOGNIZER = "no_on_device_recognizer"
        const val NO_PERMISSION = "no_microphone_permission"
        const val NO_LANGUAGE = "language_not_supported"
        /** A session the recognizer says nothing of for this long has hung. */
        const val SESSION_STALL_MS = 30_000L
        private const val STALL_CHECK_MS = 1_000L
        /** The failure code of a session that hung before it ever listened (not one of [SpeechRecognizer]'s). */
        const val ERROR_STALLED = -2
        private const val KOREAN = "ko-KR"
        private const val VOICE_RECOGNITION_SERVICE = "voice_recognition_service"
        private const val GOOGLE = "com.google.android.googlequicksearchbox"
        // The watch app's assistant declares a non-recognizing service under the phone's package id.
        private const val WATCH_ASSISTANT_STUB = "dev.hermeskotlin.wear.assist.HeraldWearRecognitionService"
        private val WATCH_ASSISTANT_STUBS = setOf(
            ComponentName("dev.herald.android", WATCH_ASSISTANT_STUB),
            ComponentName("dev.herald.android.dev", WATCH_ASSISTANT_STUB),
        )
        // SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED and _UNAVAILABLE, API 31; the same numbers before.
        private const val ERROR_LANGUAGE_NOT_SUPPORTED = 12
        private const val ERROR_LANGUAGE_UNAVAILABLE = 13
    }
}
