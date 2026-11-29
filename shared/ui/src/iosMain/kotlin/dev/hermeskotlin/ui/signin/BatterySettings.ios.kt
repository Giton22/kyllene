package dev.hermeskotlin.ui.signin

import androidx.compose.runtime.Composable

// iOS has no per-app battery setting to open.
@Composable
internal actual fun rememberBatterySettingsOpener(): (() -> Unit)? = null
