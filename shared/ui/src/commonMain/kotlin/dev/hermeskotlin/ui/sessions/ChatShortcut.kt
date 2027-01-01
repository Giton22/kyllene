package dev.hermeskotlin.ui.sessions

import androidx.compose.runtime.Composable
import dev.hermeskotlin.core.sessions.SessionSummary

/**
 * Pinning a chat to the phone's home screen. [available] is false where the platform has no home screen
 * shortcut (the desktop); [add] asks the launcher to place the shortcut, returning false when it refused.
 */
internal class ChatShortcut(val available: Boolean, val add: (SessionSummary) -> Boolean)

/** The platform's way to add a chat to the home screen. */
@Composable
internal expect fun rememberChatShortcut(): ChatShortcut
