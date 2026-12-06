package dev.hermeskotlin.wear

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.content.pm.ServiceInfo
import android.os.Looper
import android.os.PowerManager
import android.speech.RecognitionService
import dev.hermeskotlin.wearlink.AndroidWakeRecognizer
import dev.hermeskotlin.wearlink.WAKE_PLAYBACK_COOLDOWN_MS
import dev.hermeskotlin.wearlink.WAKE_SCREEN_WINDOW_MS
import dev.hermeskotlin.wearlink.WatchWakeSettings
import kotlinx.coroutines.flow.StateFlow
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSpeechRecognizer
import java.lang.reflect.Method
import java.time.Duration
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * #661 Phase 1 RED + guardrail tests at the real Wear OS Watch entry boundary:
 * - Merged manifest FGS permissions and dedicated non-exported microphone FGS declaration (and no boot start).
 * - Watch-local background-wake opt-in on [WatchStore] (default OFF, independent of phone-synced [WatchWakeSettings]).
 * - [WatchWake] receiver/recognizer boundary across visible->hidden and screen OFF->ON transitions,
 *   no off-device recognizer fallback from hidden mode, duplicate ON / resume budget denial, and negative controls.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = HeraldWatch::class)
class WatchBackgroundWakeRedTest {

    private val app: HeraldWatch = RuntimeEnvironment.getApplication() as HeraldWatch
    private val powerManager: PowerManager = app.getSystemService(PowerManager::class.java)

    @After
    fun tearDown() {
        app.store.setWake(WatchWakeSettings())
        app.wake.appHidden()
        app.wake.inApp = null
        app.wake.appRecording.value = false
        idle()
    }

    private fun idle(ms: Long = 0L) {
        val looper = shadowOf(Looper.getMainLooper())
        if (ms > 0L) looper.idleFor(Duration.ofMillis(ms)) else looper.idle()
    }

    private fun recognitionService(pkg: String, name: String) {
        val info = ResolveInfo().apply {
            serviceInfo = ServiceInfo().apply {
                packageName = pkg
                this.name = name
            }
        }
        shadowOf(app.packageManager).addResolveInfoForIntent(Intent(RecognitionService.SERVICE_INTERFACE), info)
    }

    private fun screenOffThenOn() {
        shadowOf(powerManager).setIsInteractive(false)
        app.sendBroadcast(Intent(Intent.ACTION_SCREEN_OFF))
        idle(200)
        shadowOf(powerManager).setIsInteractive(true)
        app.sendBroadcast(Intent(Intent.ACTION_SCREEN_ON))
        idle(500)
    }

    private fun watchBackgroundWakeGetter(): Method? =
        WatchStore::class.java.declaredMethods.firstOrNull { method ->
            method.parameterCount == 0 &&
                StateFlow::class.java.isAssignableFrom(method.returnType) &&
                method.name != "getWake" &&
                (method.name.contains("wake", ignoreCase = true) || method.name.contains("background", ignoreCase = true))
        }

    private fun watchBackgroundWakeSetter(): Method? =
        WatchStore::class.java.declaredMethods.firstOrNull { method ->
            method.parameterCount == 1 &&
                method.parameterTypes[0] == Boolean::class.javaPrimitiveType &&
                (method.name.contains("wake", ignoreCase = true) || method.name.contains("background", ignoreCase = true))
        }

    @Suppress("DEPRECATION")
    @Test
    fun watchManifestDeclaresMicrophoneFgsPermissionsAndDedicatedNonExportedServiceWithoutBootStart() {
        val pkgInfo = app.packageManager.getPackageInfo(
            app.packageName,
            PackageManager.GET_SERVICES or PackageManager.GET_PERMISSIONS,
        )
        val permissions = pkgInfo.requestedPermissions.orEmpty().toSet()
        assertTrue(
            Manifest.permission.FOREGROUND_SERVICE in permissions,
            "#661: wearApp manifest must declare FOREGROUND_SERVICE permission for Background wake standby",
        )
        assertTrue(
            Manifest.permission.FOREGROUND_SERVICE_MICROPHONE in permissions,
            "#661: wearApp manifest must declare FOREGROUND_SERVICE_MICROPHONE permission for Background wake standby",
        )

        val micFgsServices = pkgInfo.services.orEmpty().filter { info ->
            !info.exported && (info.foregroundServiceType and ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE) != 0
        }
        assertTrue(
            micFgsServices.isNotEmpty(),
            "#661: wearApp manifest must declare a dedicated non-exported foregroundServiceType=\"microphone\" service",
        )

        val bootReceivers = app.packageManager.queryBroadcastReceivers(
            Intent(Intent.ACTION_BOOT_COMPLETED).setPackage(app.packageName),
            0,
        )
        assertTrue(bootReceivers.isEmpty(), "#661: wearApp must not auto-start background wake on BOOT_COMPLETED")
    }

    @Test
    fun watchStoreExposesLocalBackgroundWakeOptInDefaultOffSeparateFromPhoneSyncedWakeSettings() {
        assertEquals(WatchWakeSettings(), app.store.wake.value)

        val getter = assertNotNull(
            watchBackgroundWakeGetter(),
            "#661: WatchStore must expose a Watch-local background-wake StateFlow<Boolean> separate from phone-synced wake",
        )
        val state = getter.invoke(app.store) as StateFlow<*>
        assertEquals(false, state.value, "#661: Watch background-wake opt-in must default to false")
    }

    @Test
    fun watchVisibleToHiddenScreenOffToOnWithExplicitOptInArmsMicrophoneFgsWithoutRunningActivityAndAvoidsOffDeviceFallback() {
        shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO)
        shadowOf(powerManager).setIsInteractive(true)
        recognitionService("com.example.speech", "com.example.speech.Recognizer")

        app.store.setWake(WatchWakeSettings(enabled = true, phrases = "nova", endSilenceMs = 2_500))
        app.wake.appShown()
        idle()

        val setter = assertNotNull(
            watchBackgroundWakeSetter(),
            "#661: WatchStore must expose an explicit Watch-local background-wake opt-in setter",
        )
        setter.invoke(app.store, true)
        idle(500)

        val startedFgs = shadowOf(app).nextStartedService
        assertNotNull(
            startedFgs,
            "#661: Explicit Watch background-wake opt-in while Watch activity is visible must start typed microphone FGS",
        )

        // Visible -> hidden with no running Activity (inApp = null), then actual screen OFF -> ON.
        app.wake.appHidden()
        app.wake.inApp = null
        idle(WAKE_PLAYBACK_COOLDOWN_MS + 1_000L)
        screenOffThenOn()

        // Hidden background wake must never fall back to an off-device RecognitionService.
        if (!AndroidWakeRecognizer.platformOnDevice(app)) {
            assertNull(
                ShadowSpeechRecognizer.getLatestSpeechRecognizer(),
                "#661: Watch hidden background wake must not fall back to off-device RecognitionService",
            )
        }
    }

    @Test
    fun watchForegroundScreenOnWindowWorksAndRejectsDuplicateScreenOnOrResumeBudget() {
        shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO)
        shadowOf(powerManager).setIsInteractive(true)
        recognitionService("com.example.speech", "com.example.speech.Recognizer")

        app.store.setWake(WatchWakeSettings(enabled = true, phrases = "nova", endSilenceMs = 2_500))
        app.wake.appShown()
        idle(WAKE_PLAYBACK_COOLDOWN_MS + 1_000L)

        screenOffThenOn()
        val first = ShadowSpeechRecognizer.getLatestSpeechRecognizer()
        assertNotNull(first, "Existing Watch foreground screen-on wake window must be preserved")

        // Duplicate ACTION_SCREEN_ON while already interactive must not open a fresh window.
        app.sendBroadcast(Intent(Intent.ACTION_SCREEN_ON))
        idle(500)
        assertSame(first, ShadowSpeechRecognizer.getLatestSpeechRecognizer(), "Duplicate ACTION_SCREEN_ON must not mint a fresh budget")

        // Let the 5-second window expire and verify microphone is released.
        idle(WAKE_SCREEN_WINDOW_MS + 1_000L)
        assertFalse(app.wake.listening.value, "5-second screen-on window must release the recognizer when expired")

        // Hiding and resuming without an actual screen OFF->ON edge must not mint a fresh budget.
        app.wake.appHidden()
        idle(100)
        app.wake.appShown()
        idle(1_000L)
        assertSame(first, ShadowSpeechRecognizer.getLatestSpeechRecognizer(), "Resume without screen OFF->ON edge must not mint a fresh budget")
    }

    @Test
    fun watchDefaultOffHiddenScreenOnAndNegativeControlsNeverOpenRecognizer() {
        shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO)
        shadowOf(powerManager).setIsInteractive(true)
        recognitionService("com.example.speech", "com.example.speech.Recognizer")

        // Default OFF background wake: visible -> hidden -> screen OFF -> ON opens no recognizer.
        app.store.setWake(WatchWakeSettings(enabled = true, phrases = "nova"))
        app.wake.appShown()
        idle(100)
        app.wake.appHidden()
        app.wake.inApp = null
        idle(WAKE_PLAYBACK_COOLDOWN_MS + 1_000L)
        screenOffThenOn()
        assertNull(ShadowSpeechRecognizer.getLatestSpeechRecognizer(), "Default OFF Watch background wake must not listen while hidden")

        // Negative controls while visible: empty phrases, busy recording, and disabled wake setting.
        app.wake.appShown()
        app.store.setWake(WatchWakeSettings(enabled = true, phrases = ""))
        screenOffThenOn()
        assertNull(ShadowSpeechRecognizer.getLatestSpeechRecognizer(), "Empty wake phrases must not open recognizer")

        app.store.setWake(WatchWakeSettings(enabled = true, phrases = "nova"))
        app.wake.appRecording.value = true
        screenOffThenOn()
        assertNull(ShadowSpeechRecognizer.getLatestSpeechRecognizer(), "Active recording must prevent wake window")

        app.wake.appRecording.value = false
        app.store.setWake(WatchWakeSettings(enabled = false, phrases = "nova"))
        idle(WAKE_PLAYBACK_COOLDOWN_MS + 1_000L)
        screenOffThenOn()
        assertNull(ShadowSpeechRecognizer.getLatestSpeechRecognizer(), "Disabled watch wake must not open recognizer")
    }
}
