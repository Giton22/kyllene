package dev.hermeskotlin.ui.chat

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.composables.icons.lucide.Lucide
import com.composables.icons.lucide.MessageSquare
import com.composables.icons.lucide.MessageSquarePlus
import dev.hermeskotlin.core.sessions.SessionSummary
import dev.hermeskotlin.designsystem.components.BottomSheet
import dev.hermeskotlin.designsystem.components.SheetAction
import dev.hermeskotlin.designsystem.components.SheetHeader
import dev.hermeskotlin.designsystem.components.Spinner
import dev.hermeskotlin.designsystem.components.verticalScrollWithBar
import dev.hermeskotlin.ui.resources.*
import org.jetbrains.compose.resources.stringResource

/**
 * Where something shared from another app goes: into a chat that is already open, or into a new one. Nothing is
 * sent from here. The share lands in the chosen chat's composer, unsent, as it did in a new chat before, so it can
 * be looked over with the rest of the message first. [loading] covers the chat list still arriving.
 */
@Composable
fun ShareTargetSheet(
    visible: Boolean,
    chats: List<SessionSummary>,
    loading: Boolean,
    onPick: (SessionSummary) -> Unit,
    onNewChat: () -> Unit,
    onDismiss: () -> Unit,
) {
    BottomSheet(visible, onDismiss, onEscape = onDismiss) {
        SheetHeader(stringResource(Res.string.chat_share_title))
        Column(Modifier.fillMaxWidth().heightIn(max = MAX_SHEET_HEIGHT).verticalScrollWithBar()) {
            SheetAction(stringResource(Res.string.chat_new_chat), Lucide.MessageSquarePlus, onClick = onNewChat)
            chats.take(MAX_CHATS).forEach { chat ->
                SheetAction(chat.displayTitle, Lucide.MessageSquare, onClick = { onPick(chat) }, maxLines = 1)
            }
            if (loading && chats.isEmpty()) {
                Column(
                    Modifier.fillMaxWidth().padding(vertical = 20.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) { Spinner() }
            }
        }
    }
}

/** The chats on offer: the ones in use, not the whole history. */
private const val MAX_CHATS = 12

private val MAX_SHEET_HEIGHT = 440.dp
