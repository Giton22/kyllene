package dev.hermeskotlin.ui.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import com.composeunstyled.Text
import com.composeunstyled.theme.Theme
import dev.hermeskotlin.core.plugins.GenUiPage
import dev.hermeskotlin.core.plugins.GenUiRow
import dev.hermeskotlin.core.plugins.rows
import dev.hermeskotlin.designsystem.bodySmall
import dev.hermeskotlin.designsystem.colors
import dev.hermeskotlin.designsystem.components.Spinner
import dev.hermeskotlin.designsystem.components.handCursor
import dev.hermeskotlin.designsystem.radii
import dev.hermeskotlin.designsystem.radiusMedium
import dev.hermeskotlin.designsystem.stroke
import dev.hermeskotlin.designsystem.surface
import dev.hermeskotlin.designsystem.textTertiary
import dev.hermeskotlin.designsystem.typography
import dev.hermeskotlin.ui.isDesktop
import dev.hermeskotlin.ui.resources.*
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import org.jetbrains.compose.resources.stringResource

internal data class GenUiPreviewKey(val messageKey: String, val boardId: String, val text: String, val rowId: Long?)

@Composable
internal fun GenUiPageCard(
    previewKey: GenUiPreviewKey,
    source: GenUiBoardSource,
    cache: WidgetDocumentCache<GenUiPreviewKey, GenUiPage.Ready>,
    reload: Int,
) {
    var attempt by remember(reload) { mutableIntStateOf(0) }
    val theme = currentWidgetTheme()
    val shape = RoundedCornerShape(Theme[radii][radiusMedium])
    BoxWithConstraints(
        Modifier.widthIn(max = READING_WIDTH).fillMaxWidth()
            .clip(shape).border(1.dp, Theme[colors][stroke], shape).background(Theme[colors][surface]),
    ) {
        val width = maxWidth
        key(reload, attempt, source) {
            var rows by remember { mutableStateOf<List<GenUiRow>?>(null) }
            val cached = remember { cache[previewKey] }
            val page by produceState<GenUiPage?>(if (isDesktop) cached else null) {
                val loaded = cached ?: withTimeoutOrNull(20_000) {
                    source.api.page(source.gateway, source.profile, previewKey.boardId)
                } ?: GenUiPage.TimedOut
                ensureActive()
                if (loaded is GenUiPage.Ready) {
                    if (cached == null) cache.store(previewKey, loaded)
                    if (!isDesktop) rows = withTimeoutOrNull(5_000) {
                        source.api.rows(source.gateway, source.profile, previewKey.boardId, loaded)
                    }
                }
                value = loaded
            }
            val restored = remember(width, theme) { cache.height(previewKey, width, theme) }
            var height by remember(width, theme) {
                mutableStateOf(restored ?: (width * 0.625f).coerceIn(280.dp, 640.dp))
            }
            var browserFailure by remember(theme) { mutableStateOf<String?>(null) }
            val document = page
            val problem = browserFailure ?: when (document) {
                GenUiPage.Missing -> stringResource(Res.string.chat_genui_unavailable)
                GenUiPage.SignInRequired -> stringResource(Res.string.app_session_expired)
                GenUiPage.TimedOut -> stringResource(Res.string.chat_widget_slow)
                GenUiPage.Failed -> stringResource(Res.string.chat_widget_not_loaded)
                is GenUiPage.Ready, null -> null
            }
            when {
                problem != null -> Text(
                    stringResource(if (isDesktop) Res.string.chat_widget_retry_click else Res.string.chat_widget_retry_tap, problem),
                    style = Theme[typography][bodySmall],
                    color = Theme[colors][textTertiary],
                    modifier = Modifier.fillMaxWidth().handCursor().clickable {
                        cache.remove(previewKey)
                        attempt++
                    }.padding(12.dp),
                )
                document is GenUiPage.Ready && rows != null ->
                    GenUiControls(source, previewKey, document, requireNotNull(rows)) { isolated ->
                        var size by remember(isolated, width, theme) { mutableStateOf(160.dp) }
                        val sizing = remember(isolated, width, theme) { WidgetHeightTracker() }
                        WidgetWebView(
                            isolated, theme, "Hermes GenUI",
                            Modifier.fillMaxWidth().height(size),
                            onReport = { report ->
                                sizing.measuredHeight(report)?.let { size = it.dp.coerceIn(160.dp, 640.dp) }
                            },
                            onFailure = { browserFailure = it },
                        )
                    }
                document is GenUiPage.Ready -> {
                    val sizing = remember(document, theme, width) { WidgetHeightTracker() }
                    WidgetWebView(
                        document.html, theme, "Hermes GenUI",
                        Modifier.fillMaxWidth().height(height),
                        onReport = { report ->
                            if (restored == null && report.contentHeight != null && report.viewportHeight != null) {
                                sizing.measuredHeight(report)?.let { height = it.dp.coerceIn(160.dp, 640.dp) }
                                cache.rememberHeight(previewKey, width, theme, height)
                            }
                        },
                        onFailure = { browserFailure = it },
                    )
                }
                else -> Box(Modifier.fillMaxWidth().height(restored ?: 160.dp), contentAlignment = Alignment.Center) { Spinner() }
            }
        }
    }
}
