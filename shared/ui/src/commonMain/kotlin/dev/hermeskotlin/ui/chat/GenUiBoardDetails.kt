package dev.hermeskotlin.ui.chat

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.unit.dp
import com.composeunstyled.Text
import dev.hermeskotlin.core.chat.ChatMessage
import dev.hermeskotlin.core.chat.ChatSession
import dev.hermeskotlin.core.gateway.GatewayUrl
import dev.hermeskotlin.core.network.ApiResult
import dev.hermeskotlin.core.plugins.GenUiApi
import dev.hermeskotlin.core.plugins.GenUiBoardLink
import dev.hermeskotlin.core.plugins.GenUiPage
import dev.hermeskotlin.core.plugins.GenUiRevision
import dev.hermeskotlin.core.plugins.links
import dev.hermeskotlin.core.plugins.markdown
import dev.hermeskotlin.core.plugins.versions
import dev.hermeskotlin.designsystem.components.Button
import dev.hermeskotlin.designsystem.components.ButtonSize
import dev.hermeskotlin.designsystem.components.ButtonVariant
import dev.hermeskotlin.designsystem.components.Spinner
import dev.hermeskotlin.designsystem.components.plainTextClipEntry
import dev.hermeskotlin.ui.isDesktop
import dev.hermeskotlin.ui.resources.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.stringResource

internal data class GenUiBoardSource(
    val api: GenUiApi,
    val gateway: GatewayUrl,
    val profile: String?,
    val pane: BoardPane = BoardPane(null) { true },
    val submit: ((String, Long?) -> Unit)? = null,
    val current: () -> ChatSession? = { null },
)

@Composable
internal fun GenUiBoard(
    boardId: String,
    source: GenUiBoardSource,
    cache: WidgetDocumentCache<GenUiPreviewKey, GenUiPage.Ready>,
    message: ChatMessage.Assistant,
) {
    var active by remember { mutableStateOf(boardId) }
    var details by remember { mutableStateOf(false) }
    var reload by remember { mutableIntStateOf(0) }
    val reloadFocus = remember { FocusRequester() }
    val previewKey = GenUiPreviewKey(message.key, active, message.text, message.reactionRowId)
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (active != boardId) {
            Button(stringResource(Res.string.chat_genui_original), { active = boardId }, variant = ButtonVariant.Ghost, size = ButtonSize.Small)
        }
        key(previewKey) { GenUiPageCard(previewKey, source, cache, reload) }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Button(
                stringResource(Res.string.chat_genui_reload),
                {
                    // Removing a focused WebView can re-enter lazy layout during composition.
                    if (!isDesktop) reloadFocus.requestFocus()
                    cache.remove(previewKey)
                    reload++
                },
                modifier = if (isDesktop) Modifier else Modifier.focusRequester(reloadFocus).focusProperties { canFocus = true },
                variant = ButtonVariant.Ghost,
                size = ButtonSize.Small,
            )
            Button(
                stringResource(if (details) Res.string.chat_hide_details else Res.string.chat_show_details),
                { details = !details },
                variant = ButtonVariant.Ghost,
                size = ButtonSize.Small,
            )
        }
        if (details) key(active, reload) {
            GenUiBoardDetails(active, source) { active = it }
        }
    }
}

@Composable
private fun GenUiBoardDetails(boardId: String, source: GenUiBoardSource, open: (String) -> Unit) {
    var retry by remember { mutableIntStateOf(0) }
    val versions by produceState<ApiResult<List<GenUiRevision>>?>(null, retry) {
        value = source.api.versions(source.gateway, source.profile, boardId)
    }
    val links by produceState<ApiResult<List<GenUiBoardLink>>?>(null, retry) {
        value = source.api.links(source.gateway, source.profile, boardId)
    }
    val clipboard = LocalClipboard.current
    val notice = LocalNotice.current
    val scope = rememberCoroutineScope()
    val failure = stringResource(Res.string.chat_get_failed_named, "Markdown")
    var copying by remember { mutableStateOf(false) }
    fun copy(revision: Int?) {
        if (copying) return
        copying = true
        scope.launch {
            try {
                val response = source.api.markdown(source.gateway, source.profile, boardId, revision)
                ensureActive()
                if (response is ApiResult.Success) clipboard.setClipEntry(plainTextClipEntry(response.value))
                else notice(failure)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                notice(failure)
            } finally {
                copying = false
            }
        }
    }
    val history = (versions as? ApiResult.Success)?.value
    when {
        versions == null -> Spinner()
        history == null -> Unit
        history.isEmpty() -> Button(
            stringResource(Res.string.chat_genui_copy_markdown),
            { copy(null) },
            enabled = !copying,
            variant = ButtonVariant.Secondary,
            size = ButtonSize.Small,
        )
        else -> history.forEach { revision ->
            val label = if (revision.current) Res.string.chat_genui_copy_current else Res.string.chat_genui_copy_revision
            Button(
                stringResource(label, revision.version),
                { copy(revision.version) },
                enabled = !copying,
                variant = ButtonVariant.Secondary,
                size = ButtonSize.Small,
            )
        }
    }
    if ((versions != null && versions !is ApiResult.Success) || (links != null && links !is ApiResult.Success)) {
        Text(stringResource(Res.string.plugins_page_failed))
        Button(stringResource(Res.string.app_try_again), { retry++ }, variant = ButtonVariant.Ghost, size = ButtonSize.Small)
    }
    (links as? ApiResult.Success)?.value.orEmpty().forEach { link ->
        Button(
            stringResource(Res.string.plugins_open, link.note?.takeIf { it.isNotBlank() } ?: link.id),
            { open(link.id) },
            variant = ButtonVariant.Ghost,
            size = ButtonSize.Small,
        )
    }
}
