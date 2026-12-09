package dev.hermeskotlin.wear

import android.app.Application
import android.content.ComponentName
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.ResolveInfo
import android.content.pm.ServiceInfo
import android.os.Bundle
import android.os.Looper
import android.provider.Settings
import android.speech.RecognitionService
import android.speech.SpeechRecognizer
import dev.hermeskotlin.wearlink.AndroidWakeRecognizer
import dev.hermeskotlin.wearlink.WakeSessionEnd
import dev.hermeskotlin.wearlink.WatchWakeSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSpeechRecognizer
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The watch's wake phrase seams on Robolectric: the real [AndroidWakeRecognizer] over Android's SpeechRecognizer
 * (its shadow plays the recognition service), the recognizer chosen where there's no on-device one (never this app's
 * own assistant stub), and the settings kept between launches.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class WatchWakeTest {
    private val context = RuntimeEnvironment.getApplication()

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun recognitionService(pkg: String, name: String) {
        val info = ResolveInfo().apply { serviceInfo = ServiceInfo().apply { packageName = pkg; this.name = name } }
        shadowOf(context.packageManager).addResolveInfoForIntent(Intent(RecognitionService.SERVICE_INTERFACE), info)
    }

    @Test
    fun withOnlyThisAppsOwnRecognizerItSaysThereIsNone() {
        recognitionService(context.packageName, "dev.hermeskotlin.wear.assist.HeraldWearRecognitionService")
        Settings.Secure.putString(context.contentResolver, "voice_recognition_service", ComponentName(context.packageName, "Own").flattenToString())
        assertEquals(AndroidWakeRecognizer.NO_RECOGNIZER, AndroidWakeRecognizer(context, { false }) { false }.unavailable())
        recognitionService("com.example.speech", "com.example.speech.Recognizer")
        assertNull(AndroidWakeRecognizer(context, { false }) { false }.unavailable())
    }

    // Exact product components from the retained Wear query-services census (038-watch-rec-svc3).
    private val productRecognizers = listOf("dev.herald.android", "dev.herald.android.dev").map {
        ComponentName(it, "dev.hermeskotlin.wear.assist.HeraldWearRecognitionService")
    }

    private fun addCensus() = productRecognizers.forEach { recognitionService(it.packageName, it.className) }

    private fun configured(component: ComponentName?) {
        Settings.Secure.putString(context.contentResolver, "voice_recognition_service", component?.flattenToString())
    }

    @Test
    fun neitherStockNorDevCanDiscoverTheSiblingAssistantStubFromTheCensus() {
        addCensus()
        configured(null)
        val result = productRecognizers.map { role ->
            val app = object : ContextWrapper(context) { override fun getPackageName() = role.packageName }
            AndroidWakeRecognizer(app, { false }) { false }.unavailable()
        }
        assertEquals(List(2) { AndroidWakeRecognizer.NO_RECOGNIZER }, result)
    }

    @Test
    fun configuringEitherSiblingStubStillRefusesBeforeCreatingARecognizer() {
        val result = productRecognizers.zip(productRecognizers.reversed()).map { (role, sibling) ->
            configured(sibling)
            val app = object : ContextWrapper(context) { override fun getPackageName() = role.packageName }
            AndroidWakeRecognizer(app, { false }) { false }.unavailable()
        }
        assertEquals(List(2) { AndroidWakeRecognizer.NO_RECOGNIZER }, result)
        var end: WakeSessionEnd? = null
        CoroutineScope(Dispatchers.Main).launch {
            end = AndroidWakeRecognizer(context, { false }) { false }.session({}, {})
        }
        idle()
        assertEquals(WakeSessionEnd.Unavailable(AndroidWakeRecognizer.NO_RECOGNIZER), end)
        assertNull(ShadowSpeechRecognizer.getLatestSpeechRecognizer())
    }

    @Test
    fun anOrdinaryConfiguredRecognizerIsNotRejectedByASimilarPackagePrefixOrClassName() {
        // First configured-only (independent of enumeration), then installed fallback when the setting names a stub.
        val general = ComponentName("dev.herald.android.partner", productRecognizers[0].className)
        configured(general)
        assertNull(AndroidWakeRecognizer(context, { false }) { false }.unavailable())
        addCensus()
        recognitionService(general.packageName, general.className)
        configured(productRecognizers[1])
        assertNull(AndroidWakeRecognizer(context, { false }) { false }.unavailable())
    }

    @Test
    fun aSessionPassesOnReadyAndWordsAndNothingAfterItEnds() {
        recognitionService("com.example.speech", "com.example.speech.Recognizer")
        val recognizer = AndroidWakeRecognizer(context, { false }) { true }
        var ready = 0
        val heard = mutableListOf<String>()
        var end: WakeSessionEnd? = null
        CoroutineScope(Dispatchers.Main).launch { end = recognizer.session({ ready++ }, { heard += it }) }
        idle()
        val shadow = shadowOf(ShadowSpeechRecognizer.getLatestSpeechRecognizer())
        // Korean was asked for, with partial results.
        val asked = shadow.lastRecognizerIntent
        assertEquals("ko-KR", asked.getStringExtra(android.speech.RecognizerIntent.EXTRA_LANGUAGE))
        assertTrue(asked.getBooleanExtra(android.speech.RecognizerIntent.EXTRA_PARTIAL_RESULTS, false))
        assertEquals(0, ready, "not ready before the recognizer says so")
        shadow.triggerOnReadyForSpeech(Bundle())
        // A partial hypothesis isn't passed on: the utterance may still be going on.
        shadow.triggerOnPartialResults(Bundle().apply { putStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION, arrayListOf("헤르메스")) })
        idle()
        assertTrue(heard.isEmpty())
        assertEquals(null, end)
        // The final one is, once the utterance has ended, and the session is over with it.
        shadow.triggerOnResults(Bundle().apply { putStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION, arrayListOf("헤르메스 지금 몇 시야")) })
        idle()
        assertEquals(WakeSessionEnd.Quiet, end)
        assertEquals(1, ready)
        assertEquals(listOf("헤르메스 지금 몇 시야"), heard)
        // A late callback from the ended session goes nowhere.
        shadow.triggerOnResults(Bundle().apply { putStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION, arrayListOf("late")) })
        idle()
        assertEquals(listOf("헤르메스 지금 몇 시야"), heard)
    }

    @Test
    fun aRecognizerThatFailsOrLacksPermissionSaysWhich() {
        recognitionService("com.example.speech", "com.example.speech.Recognizer")
        val recognizer = AndroidWakeRecognizer(context, { false }) { false }
        var end: WakeSessionEnd? = null
        CoroutineScope(Dispatchers.Main).launch { end = recognizer.session({}, {}) }
        idle()
        shadowOf(ShadowSpeechRecognizer.getLatestSpeechRecognizer()).triggerOnError(SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS)
        idle()
        assertEquals(WakeSessionEnd.Unavailable(AndroidWakeRecognizer.NO_PERMISSION), end)
        CoroutineScope(Dispatchers.Main).launch { end = recognizer.session({}, {}) }
        idle()
        shadowOf(ShadowSpeechRecognizer.getLatestSpeechRecognizer()).triggerOnError(SpeechRecognizer.ERROR_RECOGNIZER_BUSY)
        idle()
        assertEquals(WakeSessionEnd.Failed(SpeechRecognizer.ERROR_RECOGNIZER_BUSY), end)
    }

    @Test
    fun anOnDeviceRecognizerIsUsedEvenWhereOnlyThisAppsStubIsInstalled() {
        recognitionService(context.packageName, "dev.hermeskotlin.wear.assist.HeraldWearRecognitionService")
        configured(ComponentName(context.packageName, "Own"))
        assertNull(AndroidWakeRecognizer(context, { true }) { false }.unavailable())
        assertEquals(AndroidWakeRecognizer.NO_RECOGNIZER, AndroidWakeRecognizer(context, { false }) { false }.unavailable())
    }

    @Test
    fun theWatchKeepsThePhonesSettingsBetweenLaunchesAndStartsOff() {
        assertEquals(WatchWakeSettings(), WatchStore(context).wake.value)
        val on = WatchWakeSettings(enabled = true, phrases = "hermes", endSilenceMs = 4_500)
        WatchStore(context).setWake(on)
        assertEquals(on, WatchStore(context).wake.value)
    }
}
