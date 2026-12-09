package dev.hermeskotlin.ui.voice

import androidx.compose.runtime.Composable

@Composable
actual fun rememberNotificationPermission(): NotificationPermission = NotificationPermission { _, onGranted -> onGranted() }
