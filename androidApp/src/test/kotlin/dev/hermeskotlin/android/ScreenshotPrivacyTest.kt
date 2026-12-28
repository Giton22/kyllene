package dev.hermeskotlin.android

import android.app.Application
import android.os.Looper
import android.view.WindowManager.LayoutParams.FLAG_SECURE
import androidx.activity.ComponentActivity
import dev.hermeskotlin.core.settings.AppSettings
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [30, 35])
class ScreenshotPrivacyTest {
    @Test
    fun captureFollowsThePreferenceWhileAppLockProtectsRecents() {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val activity = controller.get()
        val settings = MutableStateFlow<AppSettings?>(null)
        activity.followScreenshotSetting(activity.window, settings)
        controller.windowFocusChanged(true)
        fun secure(): Boolean {
            shadowOf(Looper.getMainLooper()).idle()
            return activity.window.attributes.flags and FLAG_SECURE != 0
        }

        assertTrue(secure())
        settings.value = AppSettings()
        assertFalse(secure())
        settings.value = AppSettings(appLock = true)
        assertFalse(secure())
        // Recents can take focus while the activity remains resumed.
        controller.windowFocusChanged(false)
        assertTrue(secure())
        controller.windowFocusChanged(true)
        assertFalse(secure())
        controller.pause()
        assertTrue(secure())
        controller.resume()
        assertFalse(secure())

        settings.value = AppSettings(allowScreenshots = false)
        assertTrue(secure())
        settings.value = AppSettings(appLock = true, allowScreenshots = false)
        controller.pause().resume()
        assertTrue(secure())
        settings.value = AppSettings(appLock = true, allowScreenshots = true)
        assertFalse(secure())
        controller.pause().stop().destroy()
    }
}
