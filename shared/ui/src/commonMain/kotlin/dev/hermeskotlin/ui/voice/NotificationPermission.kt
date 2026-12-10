package dev.hermeskotlin.ui.voice

import androidx.compose.runtime.Composable

/** Asks for notification permission before background wake standby is enabled. */
fun interface NotificationPermission {
    /** Runs [onGranted] once the app may post notifications, asking first if needed; [onDenied] otherwise. */
    fun withNotifications(onDenied: () -> Unit, onGranted: () -> Unit)
}

@Composable
expect fun rememberNotificationPermission(): NotificationPermission
