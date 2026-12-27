package dev.hermeskotlin.wear

import android.app.Application
import android.os.Looper
import android.speech.tts.TextToSpeech
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowTextToSpeech
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class SpeechOutTest {
    @Test
    fun stopRemainsAvailableUntilTheLastPieceFinishes() {
        val speech = SpeechOut(RuntimeEnvironment.getApplication())
        speech.say("ask", "x".repeat(3_001))
        val engine = shadowOf(ShadowTextToSpeech.getLastTextToSpeechInstance())
        engine.onInitListener.onInit(TextToSpeech.SUCCESS)
        assertEquals(2, engine.spokenTextList.size)

        val main = shadowOf(Looper.getMainLooper())
        repeat(3) { main.runOneTask() } // Both starts and the first completion.
        assertTrue(speech.speaking.value)
        main.idle()
        assertFalse(speech.speaking.value)
        speech.release()
    }
}
