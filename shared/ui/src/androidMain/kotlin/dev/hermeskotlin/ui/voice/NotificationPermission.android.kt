package dev.hermeskotlin.ui.voice

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat

@Composable
actual fun rememberNotificationPermission(): NotificationPermission {
    val context = LocalContext.current
    val pending = remember { arrayOfNulls<Pair<() -> Unit, () -> Unit>>(1) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val (onDenied, onGranted) = pending[0] ?: return@rememberLauncherForActivityResult
        pending[0] = null
        if (granted && NotificationManagerCompat.from(context).areNotificationsEnabled()) onGranted() else onDenied()
    }
    return remember(launcher) {
        NotificationPermission { onDenied, onGranted ->
            val enabled = NotificationManagerCompat.from(context).areNotificationsEnabled()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                if (ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) {
                    if (enabled) onGranted() else onDenied()
                } else {
                    pending[0] = onDenied to onGranted
                    launcher.launch(Manifest.permission.POST_NOTIFICATIONS)
                }
            } else {
                if (enabled) onGranted() else onDenied()
            }
        }
    }
}
