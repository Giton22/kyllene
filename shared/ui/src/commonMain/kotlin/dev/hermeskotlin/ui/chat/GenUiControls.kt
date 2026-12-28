package dev.hermeskotlin.ui.chat

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.composeunstyled.Text
import com.composeunstyled.theme.Theme
import dev.hermeskotlin.core.chat.ChatMessage
import dev.hermeskotlin.core.chat.ChatState
import dev.hermeskotlin.core.chat.replyThreadMessages
import dev.hermeskotlin.core.chat.replyThreadRoot
import dev.hermeskotlin.core.plugins.GenUiPage
import dev.hermeskotlin.core.plugins.GenUiRow
import dev.hermeskotlin.designsystem.*
import dev.hermeskotlin.designsystem.components.Button
import dev.hermeskotlin.ui.resources.*
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.jetbrains.compose.resources.stringResource

internal fun ChatState.boardReply(key: String, sending: Boolean): ChatMessage.Assistant? {
    if (runtimeSessionId == null || !historyRead) return null
    val index = messages.indexOfLast { it.key == key }
    val reply = messages.getOrNull(index) as? ChatMessage.Assistant ?: return null
    if (reply.streaming || sending && (running || messages.drop(index + 1).any(ScreenViews::movesOn))) return null
    return reply
}

// The same root reply appears both in the transcript and at the top of its thread.
internal class BoardPane(val root: Long?, val visible: () -> Boolean)

internal fun WidgetFiles.forPane(root: Long?, visible: () -> Boolean) =
    copy(genUi = genUi?.copy(pane = BoardPane(root, visible)))

internal fun ChatState.ownsBoard(key: GenUiPreviewKey, pane: BoardPane, sending: Boolean): Boolean {
    if (!pane.visible() || pane.root != null && replyThreads == null) return false
    val reply = boardReply(key.messageKey, sending) ?: return false
    return reply.text == key.text && reply.reactionRowId == key.rowId && reply in replyThreadMessages(pane.root)
}

internal fun ChatState.stillOwnsBoard(before: ChatState, key: GenUiPreviewKey, pane: BoardPane, sending: Boolean): Boolean =
    attachment === before.attachment && storedSessionId == before.storedSessionId && ownsBoard(key, pane, sending) &&
        boardReply(key.messageKey, sending)?.replyThreadRoot(replyThreads) ==
        before.boardReply(key.messageKey, sending)?.replyThreadRoot(before.replyThreads)

@Composable
internal fun GenUiControls(
    source: GenUiBoardSource,
    key: GenUiPreviewKey,
    page: GenUiPage.Ready,
    rows: List<GenUiRow>,
    sandbox: @Composable (String) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val uris = LocalUriHandler.current
    val chat = source.current()
    var busy by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    fun tap(row: GenUiRow) {
        if (busy || chat == null || source.current() !== chat ||
            !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return
        val before = chat.state.value
        val pane = source.pane
        val prompt = row.prompt
        if (!before.ownsBoard(key, pane, prompt != null)) return
        busy = true
        scope.launch {
            val fresh = withTimeoutOrNull(10_000) { source.api.page(source.gateway, source.profile, key.boardId) }
            ensureActive()
            val now = chat.state.value
            failed = when {
                fresh != page || source.current() !== chat || !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) ||
                    !now.stillOwnsBoard(before, key, pane, prompt != null) -> true
                prompt != null -> source.submit?.invoke(prompt, pane.root) == null
                else -> runCatching { uris.openUri(requireNotNull(row.url)) }.isFailure
            }
            busy = false
        }
    }
    Column(Modifier.fillMaxWidth().padding(12.dp)) {
        for (row in rows) {
            val isolated = row.sandbox
            if (isolated != null) {
                sandbox(isolated)
                continue
            }
            val link = row.url
            Column(Modifier.fillMaxWidth().then(if (link != null) Modifier.clickable(!busy) { tap(row) } else Modifier).padding(6.dp)) {
                SelectionContainer {
                    Column {
                        Text(row.label, style = Theme[typography][body], color = Theme[colors][text])
                        if (link != null) Text(link, style = Theme[typography][bodySmall], color = Theme[colors][accent])
                    }
                }
                row.prompt?.let {
                    SelectionContainer { Text(it, style = Theme[typography][bodySmall], color = Theme[colors][text]) }
                    Button(stringResource(Res.string.chat_send), { tap(row) }, enabled = !busy)
                }
            }
        }
        if (failed) Text(stringResource(Res.string.chat_tool_failed), color = Theme[colors][danger])
    }
}
