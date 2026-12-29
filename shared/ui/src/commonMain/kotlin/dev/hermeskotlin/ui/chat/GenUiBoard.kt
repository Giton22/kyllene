package dev.hermeskotlin.ui.chat

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.composeunstyled.Text
import com.composeunstyled.theme.Theme
import dev.hermeskotlin.core.plugins.GenUiPage
import dev.hermeskotlin.designsystem.background
import dev.hermeskotlin.designsystem.bodySmall
import dev.hermeskotlin.designsystem.colors
import dev.hermeskotlin.designsystem.components.Spinner
import dev.hermeskotlin.designsystem.components.handCursor
import dev.hermeskotlin.designsystem.textTertiary
import dev.hermeskotlin.designsystem.typography
import dev.hermeskotlin.ui.isDesktop
import dev.hermeskotlin.ui.resources.*
import kotlinx.coroutines.withTimeoutOrNull
import org.jetbrains.compose.resources.stringResource

// Haze replays its source into the dock and floating controls. An accelerated Android
// WebView must only be drawn once; keep the two blur sources on the wallpaper instead.
internal class BoardCaptureScope {
    private var mounted by mutableIntStateOf(0)
    val backdropOnly: Boolean get() = mounted > 0

    @Composable
    fun TrackBoard() {
        DisposableEffect(this) {
            mounted++
            onDispose { mounted-- }
        }
    }
}

internal val LocalBoardCapture = staticCompositionLocalOf<BoardCaptureScope?> { null }

@Composable
internal fun GenUiBoard(boardId: String, load: suspend (String) -> GenUiPage) {
    var attempt by remember { mutableIntStateOf(0) }
    val theme = currentWidgetTheme()
    var lastHeight by androidx.compose.runtime.saveable.rememberSaveable(boardId) { mutableStateOf(280f) }
    Box(Modifier.widthIn(max = READING_WIDTH).fillMaxWidth()) {
        key(attempt) {
            val page by produceState<GenUiPage?>(null) {
                value = withTimeoutOrNull(20_000) { load(boardId) } ?: GenUiPage.TimedOut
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
                    modifier = Modifier.fillMaxWidth().handCursor().clickable { attempt++ }.padding(12.dp),
                )
                document is GenUiPage.Ready -> GenUiContent(
                    document.html, initialHeight = lastHeight.dp, onHeight = { lastHeight = it.value },
                    onFailure = { browserFailure = it },
                )
                else -> Box(Modifier.fillMaxWidth().height(lastHeight.dp), contentAlignment = Alignment.Center) { Spinner() }
            }
        }
    }
}

// Keep a safety ceiling for hostile or viewport-dependent documents, not the file preview's 640 dp.
internal fun WidgetHeightTracker.boardHeight(report: WidgetReport): Dp? =
    measuredHeight(report)?.coerceIn(1, 8192)?.dp

@Composable
internal fun GenUiContent(
    html: String,
    cache: WidgetPreviewCache? = null,
    previewKey: WidgetPreviewKey? = null,
    initialHeight: Dp = 280.dp,
    onHeight: (Dp) -> Unit = {},
    onFailure: (String) -> Unit,
) {
    if (!isDesktop) LocalBoardCapture.current?.TrackBoard()
    val theme = currentWidgetTheme().copy(boardBackground = if (isDesktop) null else Theme[colors][background].toArgb())
    BoxWithConstraints(Modifier.widthIn(max = READING_WIDTH).fillMaxWidth()) {
        val width = maxWidth
        val sizing = remember(html, theme, width) { WidgetHeightTracker() }
        var height by remember(sizing) {
            // A cached height is only a starting point: controls can change the layout after reopening.
            mutableStateOf(previewKey?.let { cache?.height(it, width, theme) } ?: initialHeight)
        }
        WidgetWebView(
            html, theme, "Hermes GenUI", Modifier.fillMaxWidth().height(height),
            onReport = { report ->
                sizing.boardHeight(report)?.let { measured ->
                    height = measured
                    onHeight(measured)
                    if (previewKey != null) cache?.rememberHeight(previewKey, width, theme, measured)
                }
            },
            onFailure = onFailure,
        )
    }
}
