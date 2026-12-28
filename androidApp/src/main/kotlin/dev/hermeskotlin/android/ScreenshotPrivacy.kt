package dev.hermeskotlin.android

import android.app.Activity
import android.os.Build
import android.view.Window
import android.view.WindowManager.LayoutParams.FLAG_SECURE
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import dev.hermeskotlin.core.settings.AppSettings
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

internal fun LifecycleOwner.followScreenshotSetting(window: Window, settings: StateFlow<AppSettings?>) {
    // Protect the first frame until the stored preference is available.
    window.addFlags(FLAG_SECURE)
    lifecycleScope.launch {
        combine(settings, lifecycle.currentStateFlow) { prefs, state ->
            val allow = prefs?.allowScreenshots == true
            val hideRecents = !allow || prefs?.appLock == true
            val secure = !allow || (hideRecents && state != Lifecycle.State.RESUMED)
            secure to hideRecents
        }.distinctUntilChanged().collect { (secure, hideRecents) ->
            if (Build.VERSION.SDK_INT >= 33 && this@followScreenshotSetting is Activity) {
                setRecentsScreenshotEnabled(!hideRecents)
            }
            if (secure) window.addFlags(FLAG_SECURE) else window.clearFlags(FLAG_SECURE)
        }
    }
}
