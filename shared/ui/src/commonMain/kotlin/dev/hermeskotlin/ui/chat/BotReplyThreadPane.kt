package dev.hermeskotlin.ui.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.composables.icons.lucide.ArrowLeft
import com.composables.icons.lucide.ArrowUp
import com.composables.icons.lucide.Lucide
import com.composables.icons.lucide.Square
import com.composables.icons.lucide.X
import com.composeunstyled.Text
import com.composeunstyled.theme.Theme
import dev.hermeskotlin.core.chat.ChatMessage
import dev.hermeskotlin.core.chat.ChatState
import dev.hermeskotlin.core.chat.MESSAGE_AGENT_TOOL
import dev.hermeskotlin.core.chat.SendOutcome
import dev.hermeskotlin.core.chat.SubagentTranscriptRead
import dev.hermeskotlin.core.chat.replyThreadMessages
import dev.hermeskotlin.core.chat.runningReplyThread
import dev.hermeskotlin.core.settings.RunningSend
import dev.hermeskotlin.core.media.GatewayFile
import dev.hermeskotlin.core.media.GatewayFileKind
import dev.hermeskotlin.designsystem.background
import dev.hermeskotlin.designsystem.bodySmall
import dev.hermeskotlin.designsystem.colors
import dev.hermeskotlin.designsystem.components.Button
import dev.hermeskotlin.designsystem.components.ButtonVariant
import dev.hermeskotlin.designsystem.components.IconButton
import dev.hermeskotlin.designsystem.components.LocalFileLinks
import dev.hermeskotlin.designsystem.components.verticalScrollWithBar
import dev.hermeskotlin.designsystem.heading
import dev.hermeskotlin.designsystem.textSecondary
import dev.hermeskotlin.designsystem.typography
import dev.hermeskotlin.ui.LocalAppSettings
import dev.hermeskotlin.ui.PlatformBackHandler
import dev.hermeskotlin.ui.voice.ReadAloudState
import dev.hermeskotlin.ui.enterSends
import dev.hermeskotlin.ui.isDesktop
import dev.hermeskotlin.ui.resources.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.stringResource

internal val LocalOpenThreadReasoning = staticCompositionLocalOf<((String) -> Unit)?> { null }

private sealed interface ThreadDetail {
    data class Tools(val reply: String, val tool: String) : ThreadDetail
    data class Subagent(val reply: String, val selected: String) : ThreadDetail
    data class Reasoning(val reply: String) : ThreadDetail
    data class File(val file: GatewayFile) : ThreadDetail
}

@Composable
internal fun BotReplyThreadPane(
    state: ChatState,
    root: Long,
    draft: TextFieldState,
    connected: Boolean,
    actions: ChatActions,
    onClose: () -> Unit,
    onSend: (text: String, steerKey: String?, result: (SendOutcome) -> Unit) -> Unit,
    onRetrySync: suspend () -> Unit,
    docked: Boolean = isDesktop,
    onBack: (() -> Unit)? = null,
    editing: String? = null,
    readAloud: ReadAloudState = ReadAloudState(),
    canReadAloud: Boolean = false,
    onReadLatest: (() -> Unit)? = null,
    connectionIdle: StateFlow<Boolean> = remember { MutableStateFlow(false) },
    loadSubagentTranscript: suspend (String, String?) -> SubagentTranscriptRead? = { _, _ -> null },
    openFile: (GatewayFile) -> Unit = {},
    fileDetail: (@Composable (GatewayFile, () -> Unit) -> Unit)? = null,
) {
    val scope = rememberCoroutineScope()
    val focus = remember(root) { FocusRequester() }
    val settings = LocalAppSettings.current
    val messages = remember(state.messages, state.replyThreads, root, docked, settings.showReasoning) {
        state.replyThreadMessages(root)
            .filterNot { docked && it is ChatMessage.User && it.queued }
            .withoutBlankReplies(settings.showReasoning)
    }
    val subagents = rememberSubagentToolOwners(state)
    var viewport by remember(root) { mutableStateOf<TranscriptViewport?>(null) }
    var detail by remember(root) { mutableStateOf<ThreadDetail?>(null) }
    val closeDetail = { detail = null }
    // Edits and rewinds use the same composer and transcript as inline chat.
    LaunchedEffect(editing, root) {
        if (editing != null && messages.any { it.key == editing }) onClose()
    }
    val leaveThread by rememberUpdatedState(onClose)
    val threadActions = remember(actions) {
        object : ChatActions by actions {
            override fun regenerate(key: String) {
                actions.regenerate(key)
                leaveThread()
            }

            override fun editLastPrompt(key: String) {
                actions.editLastPrompt(key)
                leaveThread()
            }

            override fun editMessage(key: String) {
                actions.editMessage(key)
                leaveThread()
            }
        }
    }
    val canSend = connected && draft.text.isNotBlank() && messages.isNotEmpty() && state.inputRequests.isEmpty()
    val live = state.runningReplyThread()?.takeIf { it.second == root }
    val preference by actions.runningSend.collectAsStateWithLifecycle()
    val mode = if (live != null && preference == RunningSend.Steer) RunningSend.Steer else RunningSend.Queue
    fun send(way: RunningSend = mode) {
        val value = draft.text.toString()
        if (canSend && value.isNotBlank()) {
            draft.edit { replace(0, length, "") }
            onSend(value, live?.first?.takeIf { way == RunningSend.Steer }) { outcome ->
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
        Column(
            Modifier.fillMaxSize().background(backgroundColor).padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            ThreadHeader(stringResource(Res.string.chat_reply_thread), docked, onClose, onBack)
            Box(Modifier.weight(1f)) {
                CompositionLocalProvider(
                    LocalOpenToolDetails provides { reply, tool -> detail = ThreadDetail.Tools(reply, tool) },
                    LocalOpenThreadReasoning provides { reply -> detail = ThreadDetail.Reasoning(reply) },
                    LocalSubagents provides SubagentContext(
                        subagents,
                        onStop = (actions::stopSubagent).takeIf { connected && state.runtimeSessionId != null },
                    ) { reply, selected -> detail = ThreadDetail.Subagent(reply, selected) },
                ) {
                    key(root) {
                        Messages(
                            messages, transcript = state.messages, conversationKey = root,
                            savedViewport = { viewport }, onSaveViewport = { viewport = it },
                            olderMessages = false, loadingOlder = false,
                            savedCopy = state.savedCopyAt != null, partialReply = state.partialReplyKey,
                            bottomInset = 0.dp, controlsInsetPx = { 0 }, controlHaze = null,
                            fold = remember { ComposerFold() }, actions = threadActions, connected = connected,
                            canChange = state.canChangeChat(connected && state.savedCopyAt == null), editing = editing,
                            replaceable = state.replaceableAdmissions - state.replacingAdmissions,
                            unreadAnswer = state.replyThreads?.unreadAnswer(root),
                            onReadLatest = if (LocalWindowInfo.current.isWindowFocused) onReadLatest else null,
                            reading = readAloud.key, readingPaused = readAloud.paused, canReadAloud = canReadAloud,
                            showLiveTools = !docked, canReact = connected && state.replyReactionsSupported,
                        )
                    }
                }
            }
            if (!docked) RunningTaskCard(state, connected, actions)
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
                        if (!enterSends) return@onPreviewKeyEvent false
                        when (composerKey(event)) {
                            ComposerKey.Send -> send()
                            ComposerKey.Queue -> send(RunningSend.Queue)
                            else -> return@onPreviewKeyEvent false
                        }
                        true
                    },
                    onSend = { send() },
                ) {
                    Text(stringResource(Res.string.chat_reply_in_thread), color = Theme[colors][textSecondary])
                }
                if (docked && live != null) {
                    ComposerButton(Lucide.Square, stringResource(Res.string.chat_stop_task), onClick = actions::interrupt, enabled = connected)
                }
                if (!state.running || draft.text.isBlank()) {
                    ComposerButton(Lucide.ArrowUp, stringResource(Res.string.chat_send), onClick = { send() }, enabled = canSend)
                } else if (live == null) {
                    ComposerButton(RunningSend.Queue.icon, stringResource(RunningSend.Queue.summary), onClick = { send() }, enabled = canSend)
                }
            }
            if (live != null && draft.text.isNotBlank()) {
                Box(Modifier.align(Alignment.End)) {
                    RunningSendSegments(mode, attachments = false, enabled = canSend, allowStopAndSend = false, onSend = ::send)
                }
            }
        }
    }
    val content: @Composable () -> Unit = {
        val selected = detail
        val reply = when (selected) {
            is ThreadDetail.Tools -> selected.reply
            is ThreadDetail.Reasoning -> selected.reply
            else -> null
        }?.let { key -> messages.firstOrNull { it.key == key } as? ChatMessage.Assistant }
        val toolList = reply?.tools?.filter { it.name != MESSAGE_AGENT_TOOL }.orEmpty()
        val subagent = (selected as? ThreadDetail.Subagent)?.let {
            selectedDelegationRow(messages, subagents, it.reply, it.selected)
        }
        val visible = when (selected) {
            is ThreadDetail.Tools -> settings.showToolActivity && toolList.any { it.id == selected.tool }
            is ThreadDetail.Reasoning -> settings.showReasoning && !reply?.reasoning.isNullOrBlank()
            is ThreadDetail.Subagent -> subagent != null
            is ThreadDetail.File -> fileDetail != null
            null -> false
        }
        LaunchedEffect(selected, visible) { if (selected != null && !visible) closeDetail() }
        PlatformBackHandler(enabled = visible && (selected is ThreadDetail.Reasoning || selected is ThreadDetail.Subagent), onBack = closeDetail)
        if (!visible) {
            page()
        } else when (selected) {
            is ThreadDetail.Tools -> key(selected.reply) {
                ToolDetailsViewer(
                    toolList, selected.reply, selected.tool, docked = true, showBack = !docked, onDismiss = closeDetail,
                )
            }
            is ThreadDetail.Subagent -> key(selected) {
                SubagentInspector(
                    selected = requireNotNull(subagent), runtimeId = state.runtimeSessionId.takeIf { connected },
                    load = loadSubagentTranscript, onStop = actions::stopSubagent, onDismiss = closeDetail,
                    desktop = docked, modifier = Modifier.fillMaxSize(), idle = connectionIdle,
                )
            }
            is ThreadDetail.Reasoning -> Column(Modifier.fillMaxSize().padding(12.dp)) {
                ThreadHeader(stringResource(Res.string.chat_usage_reasoning), docked, closeDetail)
                Box(Modifier.weight(1f).verticalScrollWithBar()) {
                    ReasoningBody(requireNotNull(reply).reasoning, reply.streaming)
                }
            }
            is ThreadDetail.File -> fileDetail?.invoke(selected.file, closeDetail)
            null -> Unit
        }
    }
    CompositionLocalProvider(
        LocalMediaCache provides rememberChatMediaCache(actions),
        LocalFileLinks provides { link ->
            GatewayFile.fromLink(link)?.let { file ->
                if (file.kind == GatewayFileKind.Image || fileDetail == null) openFile(file)
                else detail = ThreadDetail.File(file)
            }
        },
    ) {
        ThreadSurface(docked, { if (detail != null) closeDetail() else (onBack ?: onClose)() }, content)
    }
}

@Composable
internal fun ThreadHeader(title: String, docked: Boolean, onClose: () -> Unit, onBack: (() -> Unit)? = null) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        if (!docked || onBack != null) IconButton(Lucide.ArrowLeft, stringResource(Res.string.common_back), onBack ?: onClose)
        Text(title, Modifier.weight(1f), style = Theme[typography][heading])
        if (docked) IconButton(Lucide.X, stringResource(Res.string.chat_close), onClose)
    }
}
