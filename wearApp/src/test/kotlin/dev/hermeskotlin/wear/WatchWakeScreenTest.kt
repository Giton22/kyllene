package dev.hermeskotlin.wear

import android.content.Intent
import android.content.pm.ResolveInfo
import android.content.pm.ServiceInfo
import android.os.Bundle
import android.os.Looper
import android.os.PowerManager
import android.speech.RecognitionService
import dev.hermeskotlin.wearlink.WatchWakeSettings
import java.time.Duration
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSpeechRecognizer
import kotlin.test.assertFalse
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = HeraldWatch::class)
class WatchWakeScreenTest {
    private val app = RuntimeEnvironment.getApplication() as HeraldWatch
    private val wake get() = app.wake
    private val looper get() = shadowOf(Looper.getMainLooper())
    private val recognizer get() = ShadowSpeechRecognizer.getLatestSpeechRecognizer()

    @Before
    fun allowWake() {
        shadowOf(app).grantPermissions(android.Manifest.permission.RECORD_AUDIO)
        val info = ResolveInfo().apply {
            serviceInfo = ServiceInfo().apply { packageName = "com.example.speech"; name = "Recognizer" }
        }
        shadowOf(app.packageManager).addResolveInfoForIntent(Intent(RecognitionService.SERVICE_INTERFACE), info)
        app.store.setWake(WatchWakeSettings(enabled = true, phrases = "헤르메스"))
        advance(6_000)
        assertTrue(wake.allowed())
        assertNull(recognizer)
    }

    private fun advance(ms: Long) = looper.idleFor(Duration.ofMillis(ms))

    private fun screen(on: Boolean) {
        shadowOf(app.getSystemService(PowerManager::class.java)!!).setIsInteractive(on)
        app.sendBroadcast(Intent(if (on) Intent.ACTION_SCREEN_ON else Intent.ACTION_SCREEN_OFF))
        looper.idle()
    }

    private fun ready() {
        shadowOf(checkNotNull(recognizer) { "expected a recognizer for the real screen edge" }).triggerOnReadyForSpeech(Bundle())
        looper.idle()
        assertTrue(wake.listening.value)
    }

    @Test
    fun openingAndResumingAnAlreadyInteractiveWatchDoNotArm() {
        wake.appShown()
        looper.idle()
        wake.appHidden()
        wake.appShown()
        advance(10_000)
        assertNull(recognizer, "activity visibility alone must not start recognition")
    }

    @Test
    fun aVisibleWatchListensOncePerInteractiveEdgeAndStopsAtFiveSeconds() {
        wake.appShown()
        looper.idle()
        screen(false)
        screen(true)
        ready()
        val first = recognizer
        advance(4_000)
        screen(true) // duplicate notification is not a new interactive edge
        assertSame(first, recognizer)
        advance(999)
        assertTrue(wake.listening.value)
        advance(1)
        assertFalse(wake.listening.value)
        screen(false)
        screen(true)
        ready()
        assertNotSame(first, recognizer, "a second genuine edge must work without reopening the app")
        screen(false)
        assertFalse(wake.listening.value, "return to ambient cuts the bounded window short")
    }

    @Test
    fun resumeAfterTheBroadcastUsesOnlyTheRemainingTime() {
        wake.appShown()
        wake.appHidden() // activity pauses while the watch is noninteractive
        screen(false)
        screen(true)
        advance(3_000)
        wake.appShown()
        looper.idle()
        ready()
        advance(1_999)
        assertTrue(wake.listening.value)
        advance(1)
        assertFalse(wake.listening.value, "activity resume must not reset the screen-edge deadline")
    }

    @Test
    fun hiddenTheAppNeverListensAndTurnedOffOnThePhoneItStopsAtOnce() {
        // Hidden: a screen edge opens nothing outside the app.
        screen(false)
        screen(true)
        advance(6_000)
        assertNull(recognizer, "nothing listens outside the app")
        // Shown, the next edge listens; the phone turning it off stops that window at once.
        wake.appShown()
        screen(false)
        screen(true)
        ready()
        app.store.setWake(WatchWakeSettings(enabled = false))
        looper.idle()
        assertFalse(wake.listening.value)
        screen(false)
        screen(true)
        advance(6_000)
        assertFalse(wake.listening.value)
    }

    @Test
    fun withoutTheMicrophoneAllowedItNeverListensOrAsks() {
        shadowOf(app).denyPermissions(android.Manifest.permission.RECORD_AUDIO)
        wake.appShown()
        screen(false)
        screen(true)
        advance(6_000)
        assertNull(recognizer)
        assertFalse(wake.listening.value)
    }

    @Test
    fun withNoPhraseSetItNeverListens() {
        app.store.setWake(WatchWakeSettings(enabled = true, phrases = ""))
        wake.appShown()
        looper.idle()
        screen(false)
        screen(true)
        advance(1_000)
        assertNull(recognizer, "with no phrase set, the recognizer never opens")
        assertFalse(wake.listening.value)
    }
}
