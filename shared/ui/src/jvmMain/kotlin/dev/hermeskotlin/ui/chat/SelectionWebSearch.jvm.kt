package dev.hermeskotlin.ui.chat

import androidx.compose.foundation.text.contextmenu.data.TextContextMenuComponent
import androidx.compose.runtime.Composable

/** A desktop's text menu is the app's own and offers no Web search item; none is added here. */
@Composable
internal actual fun rememberWebSearch(): ((String) -> Unit)? = null

/** Compose puts no PROCESS_TEXT handlers in a desktop's menu; there is nothing to move. */
internal actual fun isProcessTextHandler(component: TextContextMenuComponent): Boolean = false

@Composable
internal actual fun rememberProcessTextHandlers(): List<ProcessTextHandler> = emptyList()
