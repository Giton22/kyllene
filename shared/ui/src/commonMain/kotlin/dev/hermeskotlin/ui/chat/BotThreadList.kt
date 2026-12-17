package dev.hermeskotlin.ui.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import com.composeunstyled.Text
import com.composeunstyled.theme.Theme
import dev.hermeskotlin.core.chat.ChatMessage
import dev.hermeskotlin.core.chat.ChatState
import dev.hermeskotlin.core.chat.replyThreadRoot
import dev.hermeskotlin.core.chat.replyThreadCount
import dev.hermeskotlin.core.chat.replyThreadRowId
import dev.hermeskotlin.designsystem.accent
import dev.hermeskotlin.designsystem.background
import dev.hermeskotlin.designsystem.bodySmall
import dev.hermeskotlin.designsystem.colors
import dev.hermeskotlin.designsystem.components.Button
import dev.hermeskotlin.designsystem.components.ButtonVariant
import dev.hermeskotlin.designsystem.components.handCursor
import dev.hermeskotlin.designsystem.textSecondary
import dev.hermeskotlin.designsystem.typography
import dev.hermeskotlin.ui.DialogStatusBarAppearance
import dev.hermeskotlin.ui.components.relativeTime
import dev.hermeskotlin.ui.fullScreenDialogProperties
import dev.hermeskotlin.ui.isDesktop
import dev.hermeskotlin.ui.resources.*
import org.jetbrains.compose.resources.stringResource

@Composable
internal fun ThreadSurface(docked: Boolean, onDismiss: () -> Unit, content: @Composable () -> Unit) {
    if (docked) return content()
    val color = Theme[colors][background]
    Dialog(onDismissRequest = onDismiss, properties = fullScreenDialogProperties()) {
        DialogStatusBarAppearance(lightBackground = color.luminance() > 0.5f)
        Box(Modifier.fillMaxSize().background(color).windowInsetsPadding(WindowInsets.safeDrawing)) { content() }
    }
}

@Composable
internal fun ThreadDot(modifier: Modifier = Modifier) {
    val unread = stringResource(Res.string.bots_unread)
    Box(modifier.size(8.dp).background(Theme[colors][accent], CircleShape).semantics { contentDescription = unread })
}

private fun ChatMessage?.preview() = when (this) {
    is ChatMessage.User -> if (hidden) "" else text
    is ChatMessage.Assistant -> text
    else -> ""
}.take(180).replace('\n', ' ').trim()

@Composable
internal fun BotThreadList(state: ChatState, onOpen: (Long) -> Unit, onClose: () -> Unit, onOlder: () -> Unit) {
    val links = state.replyThreads
    // Scope profile links to this conversation. A retired Bot Chat can share the same profile.
    val latest = remember(state.messages, links) {
        state.messages.asReversed().mapNotNull { message ->
            message.replyThreadRoot(links)?.let { it to message }
        }.distinctBy { it.first }
    }
    val originals = remember(state.messages, links) { state.messages.associateBy { it.replyThreadRowId(links) } }
    ThreadSurface(isDesktop, onClose) {
        Column(Modifier.fillMaxSize().background(Theme[colors][background]).padding(horizontal = 20.dp, vertical = 16.dp)) {
            ThreadHeader(stringResource(Res.string.sessions_section_threads), isDesktop, onClose)
            LazyColumn(Modifier.fillMaxWidth(), contentPadding = PaddingValues(vertical = 8.dp)) {
                if (latest.isEmpty() && !state.loadingOlder && !state.olderMessages) item {
                    Text(stringResource(Res.string.chat_threads_empty), Modifier.padding(vertical = 16.dp))
                }
                items(latest, key = { it.first }) { (root, last) ->
                    Row(
                        Modifier.fillMaxWidth().handCursor().clickable { onOpen(root) }.padding(vertical = 12.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (links?.unreadAnswer(root) != null) ThreadDot()
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(originals[root].preview().ifEmpty { stringResource(Res.string.chat_reply_thread) },
                                maxLines = 1, overflow = TextOverflow.Ellipsis)
                            val preview = last.preview()
                            if (preview.isNotBlank()) Text(preview, style = Theme[typography][bodySmall],
                                color = Theme[colors][textSecondary], maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(stringResource(Res.string.chat_view_reply_thread, state.replyThreadCount(root)),
                                style = Theme[typography][bodySmall])
                        }
                        val time = when (last) {
                            is ChatMessage.User -> last.timestamp
                            is ChatMessage.Assistant -> last.timestamp
                            else -> null
                        }
                        Text(relativeTime(time), Modifier.padding(start = 8.dp), style = Theme[typography][bodySmall],
                            color = Theme[colors][textSecondary], maxLines = 1)
                    }
                }
                if (state.olderMessages) item {
                    Button(stringResource(if (state.loadingOlder) Res.string.chat_loading_older else Res.string.chat_threads_older),
                        onClick = onOlder, enabled = !state.loadingOlder, variant = ButtonVariant.Secondary)
                }
            }
        }
    }
}
