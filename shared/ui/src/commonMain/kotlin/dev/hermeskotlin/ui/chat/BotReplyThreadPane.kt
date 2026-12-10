package dev.hermeskotlin.ui.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import com.composables.icons.lucide.ArrowLeft
import com.composables.icons.lucide.ArrowUp
import com.composables.icons.lucide.Lucide
import com.composables.icons.lucide.Square
import com.composables.icons.lucide.X
import com.composeunstyled.Text
import com.composeunstyled.theme.Theme
import dev.hermeskotlin.core.chat.ChatMessage
import dev.hermeskotlin.core.chat.ChatState
import dev.hermeskotlin.core.chat.SendOutcome
import dev.hermeskotlin.core.chat.replyThreadMessages
import dev.hermeskotlin.core.chat.runningReplyThread
import dev.hermeskotlin.designsystem.background
import dev.hermeskotlin.designsystem.bodySmall
import dev.hermeskotlin.designsystem.colors
import dev.hermeskotlin.designsystem.components.Button
import dev.hermeskotlin.designsystem.components.ButtonVariant
import dev.hermeskotlin.designsystem.components.IconButton
import dev.hermeskotlin.designsystem.heading
import dev.hermeskotlin.designsystem.textSecondary
import dev.hermeskotlin.designsystem.typography
import dev.hermeskotlin.ui.DialogStatusBarAppearance
import dev.hermeskotlin.ui.enterSends
import dev.hermeskotlin.ui.fullScreenDialogProperties
import dev.hermeskotlin.ui.isDesktop
import dev.hermeskotlin.ui.resources.*
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.stringResource

@Composable
internal fun BotReplyThreadPane(
    state: ChatState,
    root: Long,
    draft: TextFieldState,
    connected: Boolean,
    actions: ChatActions,
    onClose: () -> Unit,
    onSend: (String, (SendOutcome) -> Unit) -> Unit,
    onRetrySync: suspend () -> Unit,
    docked: Boolean = isDesktop,
) {
    val scope = rememberCoroutineScope()
    val focus = remember(root) { FocusRequester() }
    val messages = remember(state.messages, state.replyThreads, root) { state.replyThreadMessages(root) }
    val lastReply = remember(state.messages) { state.messages.lastReplyKey() }
    val list = rememberLazyListState()
    val canSend = connected && draft.text.isNotBlank() && messages.isNotEmpty() && state.inputRequests.isEmpty()
    val send = {
        val value = draft.text.toString()
        if (canSend && value.isNotBlank()) {
            draft.edit { replace(0, length, "") }
            onSend(value) { outcome ->
                if (outcome == SendOutcome.NotSent) {
                    draft.edit {
                        val suffix = if (length > 0) "\n\n" else ""
                        replace(0, 0, value + suffix)
                    }
                }
            }
        }
    }

    val backgroundColor = Theme[colors][background]
    val page = @Composable {
        LaunchedEffect(root) { focus.requestFocus() }
        LaunchedEffect(messages.lastOrNull()?.key) {
            if (messages.size > 1) list.scrollToItem(messages.lastIndex)
        }

        Column(
            Modifier.fillMaxSize().background(backgroundColor)
                .then(if (docked) Modifier else Modifier.windowInsetsPadding(WindowInsets.safeDrawing))
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (!docked) IconButton(Lucide.ArrowLeft, stringResource(Res.string.common_back), onClose)
                Text(stringResource(Res.string.chat_reply_thread), Modifier.weight(1f), style = Theme[typography][heading])
                if (docked) IconButton(Lucide.X, stringResource(Res.string.chat_close), onClose)
            }
            LazyColumn(
                state = list,
                modifier = Modifier.weight(1f).fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                items(messages, key = { it.key }) { message ->
                    when (message) {
                        is ChatMessage.User -> UserBubble(message, actions, connected, "", null, null, editing = false)
                        is ChatMessage.Assistant -> AssistantReply(
                            message, onBranch = null, onRegenerate = null, last = message.key == lastReply,
                            showLiveTools = !docked,
                        )
                        else -> Unit
                    }
                }
            }
            if (state.inputRequests.isNotEmpty()) {
                Text(stringResource(Res.string.chat_status_needs_answer), style = Theme[typography][bodySmall])
                Button(stringResource(Res.string.chat_close), onClick = onClose, variant = ButtonVariant.Secondary)
            }
            (state.error ?: state.refused?.detail)?.let {
                Text(it, style = Theme[typography][bodySmall])
            }
            if (state.unconfirmedThreadNoticeKey != null) {
                Text(stringResource(Res.string.chat_reply_thread_link_unconfirmed), style = Theme[typography][bodySmall])
            }
            if (state.replyThreadSyncNeeded) {
                Text(stringResource(Res.string.chat_reply_thread_sync_failed), style = Theme[typography][bodySmall])
                Button(stringResource(Res.string.chat_try_again), onClick = { scope.launch { onRetrySync() } }, variant = ButtonVariant.Secondary)
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                ComposerTextInput(
                    draft,
                    Modifier.weight(1f).focusRequester(focus).onPreviewKeyEvent { event ->
                        if (!enterSends || composerKey(event) != ComposerKey.Send) return@onPreviewKeyEvent false
                        send()
                        true
                    },
                    onSend = send,
                ) {
                    Text(stringResource(Res.string.chat_reply_in_thread), color = Theme[colors][textSecondary])
                }
                if (state.runningReplyThread()?.second == root) {
                    ComposerButton(Lucide.Square, stringResource(Res.string.chat_stop_task), onClick = actions::interrupt, enabled = connected)
                }
                ComposerButton(Lucide.ArrowUp, stringResource(Res.string.chat_send), onClick = send, enabled = canSend)
            }
        }
    }
    if (docked) {
        page()
    } else {
        Dialog(onDismissRequest = onClose, properties = fullScreenDialogProperties()) {
            DialogStatusBarAppearance(lightBackground = backgroundColor.luminance() > 0.5f)
            page()
        }
    }
}
