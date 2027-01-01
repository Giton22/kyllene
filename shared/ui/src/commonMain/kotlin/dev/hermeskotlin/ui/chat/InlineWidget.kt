package dev.hermeskotlin.ui.chat

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.composeunstyled.Text
import com.composeunstyled.theme.Theme
import dev.hermeskotlin.core.chat.ReplyMedia
import dev.hermeskotlin.core.media.FileText
import dev.hermeskotlin.core.media.GatewayFile
import dev.hermeskotlin.core.plugins.GenUiPage
import dev.hermeskotlin.designsystem.accent
import dev.hermeskotlin.designsystem.components.handCursor
import dev.hermeskotlin.designsystem.background
import dev.hermeskotlin.designsystem.bodySmall
import dev.hermeskotlin.designsystem.colors
import dev.hermeskotlin.designsystem.components.Spinner
import dev.hermeskotlin.designsystem.stroke
import dev.hermeskotlin.designsystem.surface
import dev.hermeskotlin.designsystem.text
import dev.hermeskotlin.designsystem.textTertiary
import dev.hermeskotlin.designsystem.typography
import dev.hermeskotlin.ui.isDesktop
import dev.hermeskotlin.ui.resources.*
import org.jetbrains.compose.resources.stringResource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull

/** The file callbacks and preview cache for one bound gateway, profile and conversation. */
internal data class WidgetFiles(
    val identity: Any,
    val load: suspend (GatewayFile) -> FileLoad,
    val download: suspend (GatewayFile) -> FileDownload,
    val cache: WidgetPreviewCache = WidgetPreviewCache(),
    val loadGenUi: (suspend (String) -> GenUiPage)? = null,
    val boardAction: BoardAction? = null,
)

internal data class WidgetPreviewKey(val messageKey: String, val file: GatewayFile)

internal class WidgetPreviewCache(private val capacity: Int = 12) {
    private data class Measurement(val width: Dp, val theme: WidgetTheme, val height: Dp)

    private val recent = LinkedHashMap<WidgetPreviewKey, FileText>()
    // Heights are small. Keep them after the corresponding HTML is evicted.
    private val measurements = LinkedHashMap<WidgetPreviewKey, Measurement>()

    operator fun get(key: WidgetPreviewKey): FileText? =
        recent.remove(key)?.also { recent[key] = it }

    fun store(key: WidgetPreviewKey, document: FileText): FileText {
        recent.remove(key)
        recent[key] = document
        if (recent.size > capacity) recent.remove(recent.keys.first())
        return document
    }

    fun height(key: WidgetPreviewKey, width: Dp, theme: WidgetTheme): Dp? {
        val measurement = measurements[key]?.takeIf { it.width == width && it.theme == theme } ?: return null
        measurements.remove(key)
        measurements[key] = measurement
        return measurement.height
    }

    fun rememberHeight(key: WidgetPreviewKey, width: Dp, theme: WidgetTheme, height: Dp) {
        measurements.remove(key)
        measurements[key] = Measurement(width, theme, height)
        if (measurements.size > 256) measurements.remove(measurements.keys.first())
    }

    fun remove(key: WidgetPreviewKey) {
        recent.remove(key)
        measurements.remove(key)
    }
}

internal val LocalWidgetFiles = staticCompositionLocalOf<WidgetFiles?> { null }

internal suspend fun downloadWidget(files: WidgetFiles, file: GatewayFile): FileDownload = try {
    files.download(file)
} catch (e: CancellationException) {
    throw e
} catch (_: Exception) {
    FileDownload.Failed(FileProblem.WidgetNotFetched)
}

internal suspend fun loadWidget(files: WidgetFiles, file: GatewayFile): FileLoad = try {
    val loaded = withTimeoutOrNull(20_000) { files.load(file) } ?: FileLoad.Failed(FileProblem.WidgetSlow)
    if (loaded is FileLoad.Ready) widgetProblem(loaded.text)?.let { FileLoad.Failed(it) } ?: loaded
    else if (loaded is FileLoad.Failed) loaded else FileLoad.Failed(FileProblem.WidgetUnreadable)
} catch (e: CancellationException) {
    throw e
} catch (_: Exception) {
    FileLoad.Failed(FileProblem.WidgetNotLoaded)
}

@Composable
internal fun InlineWidget(item: ReplyMedia, file: GatewayFile, files: WidgetFiles, messageKey: String) {
    val previewKey = WidgetPreviewKey(messageKey, file)
    key(files.identity, files.cache, previewKey) { WidgetFrame(item, file, files, previewKey) }
}

// GenUI prunes old phone pages and may suffix their names to avoid overwriting a user's file.
private val phonePageName = Regex("""([0-9a-f]{8})(?:-(?:[2-9]|1[0-9]|20))?\.html""")

internal fun recoverableBoardId(file: GatewayFile, problem: FileProblem?): String? {
    if (problem != FileProblem.Missing && problem != FileProblem.WidgetTooBig &&
        problem != FileProblem.TooLargeToPreview
    ) return null
    return phoneBoardId(file)
}

internal fun phoneBoardId(file: GatewayFile): String? {
    if (file.line != null || file.folder.substringAfterLast('/') != "genui-boards") return null
    return phonePageName.matchEntire(file.name)?.groupValues?.get(1)
}

@Composable
private fun WidgetFrame(item: ReplyMedia, file: GatewayFile, files: WidgetFiles, previewKey: WidgetPreviewKey) {
    var attempt by remember { mutableIntStateOf(0) }
    var failed by remember(attempt) { mutableStateOf<String?>(null) }
    var preview by remember(attempt) { mutableStateOf(files.cache[previewKey]) }
    val loadProblem by key(attempt) {
        produceState<FileProblem?>(null) {
            if (preview == null) {
                when (val loaded = loadWidget(files, file)) {
                    is FileLoad.Ready -> preview = files.cache.store(previewKey, loaded.text)
                    is FileLoad.Failed -> value = loaded.problem
                    else -> value = FileProblem.WidgetUnreadable
                }
            }
        }
    }
    val boardId = recoverableBoardId(file, loadProblem)
    if (boardId != null && files.loadGenUi != null) {
        GenUiBoard(boardId, files.loadGenUi)
        return
    }
    if (phoneBoardId(file) != null && failed == null && loadProblem == null) {
        val page = preview
        if (page == null) {
            Box(Modifier.fillMaxWidth().height(160.dp), contentAlignment = Alignment.Center) { Spinner() }
        } else {
            GenUiContent(page.text, files.cache, previewKey) { failed = it }
        }
        return
    }
    val theme = currentWidgetTheme()
    InlineFilePreviewFrame(item, maxWidth = READING_WIDTH, download = { downloadWidget(files, file) }) {
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val width = maxWidth
            val restored = remember(attempt, width, theme) { files.cache.height(previewKey, width, theme) }
            var height by remember(attempt, width, theme) {
                mutableStateOf(restored ?: (width * 0.625f).coerceIn(280.dp, 640.dp))
            }
            val current = preview
            when {
                current != null && failed == null -> {
                    val sizing = remember(current, theme, width) { WidgetHeightTracker() }
                    WidgetWebView(
                        current.text, theme, item.name,
                        Modifier.fillMaxWidth().height(height),
                        onReport = { report ->
                            // A restarted page can report intermediate heights as it paints. Its cached
                            // frame stays fixed for this visit; overflowing content scrolls inside it.
                            if (restored == null && report.contentHeight != null && report.viewportHeight != null) {
                                sizing.measuredHeight(report)?.let { height = it.dp.coerceIn(160.dp, 640.dp) }
                                files.cache.rememberHeight(previewKey, width, theme, height)
                            }
                        },
                        onFailure = { failed = it },
                    )
                }
                current == null && loadProblem == null ->
                    Box(Modifier.fillMaxWidth().height(height), contentAlignment = Alignment.Center) { Spinner() }
            }
        }
        val problem = loadProblem?.let { fileProblemText(it) } ?: failed
        if (problem != null) {
            Text(stringResource(if (isDesktop) Res.string.chat_widget_retry_click else Res.string.chat_widget_retry_tap, problem), style = Theme[typography][bodySmall], color = Theme[colors][textTertiary],
                modifier = Modifier.fillMaxWidth().handCursor().clickable {
                    files.cache.remove(previewKey)
                    attempt++
                }.padding(12.dp))
        }
    }
}

@Composable
internal fun currentWidgetTheme(): WidgetTheme {
    fun css(color: Color) = cssColor(color.toArgb())
    return WidgetTheme(
        css(Theme[colors][text]), css(Theme[colors][textTertiary]), css(Theme[colors][accent]),
        css(Theme[colors][stroke]), css(Theme[colors][surface]), Theme[colors][background].luminance() < 0.5f,
        Theme[typography][bodySmall].fontSize.value * LocalDensity.current.fontScale,
    )
}

@Composable
internal expect fun WidgetWebView(html: String, theme: WidgetTheme, name: String, modifier: Modifier, onReport: (WidgetReport) -> Unit, onFailure: (String) -> Unit)
