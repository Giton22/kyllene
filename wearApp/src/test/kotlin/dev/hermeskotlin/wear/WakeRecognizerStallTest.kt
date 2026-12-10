package dev.hermeskotlin.wear

import android.os.Bundle
import android.os.Looper
import android.speech.SpeechRecognizer
import dev.hermeskotlin.wearlink.AndroidWakeRecognizer
import dev.hermeskotlin.wearlink.WakeSessionEnd
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSpeechRecognizer
import java.time.Duration
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * [AndroidWakeRecognizer]'s watchdog, on Android's recognizer (Robolectric's): a session the recognizer says nothing of
 * for 30 s is over, as a failure if it never listened and quietly if it had; one hearing speech is never cut short.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class WakeRecognizerStallTest {
    private val app = RuntimeEnvironment.getApplication()

    private fun idle(ms: Long) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))

    private fun words(vararg texts: String) = Bundle().apply { putStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION, arrayListOf(*texts)) }

    @Test
    fun aHungSessionIsOverButOneHearingSpeechIsNeverCutShort() {
        val recognizer = AndroidWakeRecognizer(
            context = app,
            onDeviceAvailable = { true },
            onDeviceOnly = true,
            createOnDevice = { SpeechRecognizer.createSpeechRecognizer(it) },
            korean = { false },
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        try {
            // Not a word from the recognizer, never ready: after 30 s the session is over, as a failure.
            var end: WakeSessionEnd? = null
            scope.launch { end = recognizer.session(onReady = {}, onText = {}) }
            idle(29_000)
            assertNull(end, "not before 30 s")
            idle(2_000)
            assertEquals(WakeSessionEnd.Failed(AndroidWakeRecognizer.ERROR_STALLED), end)

            // Listening and hearing speech (words coming as it's said), for a minute: never cut short.
            end = null
            scope.launch { end = recognizer.session(onReady = {}, onText = {}) }
            idle(100)
            val live = assertNotNull(ShadowSpeechRecognizer.getLatestSpeechRecognizer())
            shadowOf(live).triggerOnReadyForSpeech(Bundle())
            val said = "nova what's the weather like on the weekend".split(" ")
            for (n in 1..6) {
                idle(10_000)
                shadowOf(live).triggerOnPartialResults(words(said.take(n).joinToString(" ")))
            }
            assertNull(end, "a recognizer hearing speech is never cut short")
            // Then nothing more from it for 30 s: over, quietly, as one that had listened.
            idle(31_000)
            assertEquals(WakeSessionEnd.Quiet, end)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun onlyHypothesesNotHeardBeforeKeepASessionGoing() {
        val recognizer = AndroidWakeRecognizer(
            context = app,
            onDeviceAvailable = { true },
            onDeviceOnly = true,
            createOnDevice = { SpeechRecognizer.createSpeechRecognizer(it) },
            korean = { false },
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        try {
            var end: WakeSessionEnd? = null
            scope.launch { end = recognizer.session(onReady = {}, onText = {}) }
            idle(100)
            val live = assertNotNull(ShadowSpeechRecognizer.getLatestSpeechRecognizer())
            shadowOf(live).triggerOnReadyForSpeech(Bundle())
            // The first hypothesis stays the same while another goes on: that's progress.
            idle(5_000)
            shadowOf(live).triggerOnPartialResults(words("nova", "nova what"))
            idle(20_000)
            shadowOf(live).triggerOnPartialResults(words("nova", "nova what's"))
            idle(20_000)
            assertNull(end, "new words in any hypothesis keep it going")
            // From here only hypotheses already heard (back and forth, reordered, fewer of them) or empty ones: no
            // progress, so 30 s after the last new words it's over, as one that had listened.
            shadowOf(live).triggerOnPartialResults(words("nova", "nova what"))
            idle(3_000)
            shadowOf(live).triggerOnPartialResults(words("nova what's", "nova"))
            idle(3_000)
            shadowOf(live).triggerOnPartialResults(words("nova what", "nova what's", "nova"))
            idle(2_000)
            shadowOf(live).triggerOnPartialResults(words(""))
            idle(1_000)
            shadowOf(live).triggerOnPartialResults(words("nova what's"))
            idle(3_000)
            assertEquals(WakeSessionEnd.Quiet, end)
        } finally {
            scope.cancel()
        }
    }
}
