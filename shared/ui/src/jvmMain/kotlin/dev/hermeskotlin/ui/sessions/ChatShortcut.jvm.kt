package dev.hermeskotlin.ui.sessions

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember

/** A desktop has no home screen to pin a chat to. */
@Composable
internal actual fun rememberChatShortcut(): ChatShortcut =
    remember { ChatShortcut(available = false, add = { false }) }
