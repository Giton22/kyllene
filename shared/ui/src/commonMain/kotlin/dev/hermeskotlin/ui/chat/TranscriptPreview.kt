package dev.hermeskotlin.ui.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.layout.SubcomposeLayout
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.constrainHeight
import androidx.compose.ui.unit.constrainWidth
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.isSpecified
import androidx.compose.ui.window.Dialog
import kotlin.math.ceil
import com.composables.icons.lucide.ArrowLeft
import com.composables.icons.lucide.Lucide
import com.composables.icons.lucide.X
import com.composeunstyled.Text
import com.composeunstyled.theme.Theme
import dev.hermeskotlin.core.media.GatewayFile
import dev.hermeskotlin.designsystem.background
import dev.hermeskotlin.designsystem.colors
import dev.hermeskotlin.designsystem.components.IconButton
import dev.hermeskotlin.designsystem.components.LocalFileLinks
import dev.hermeskotlin.designsystem.components.verticalScrollWithBar
import dev.hermeskotlin.designsystem.radii
import dev.hermeskotlin.designsystem.radiusMedium
import dev.hermeskotlin.designsystem.stroke
import dev.hermeskotlin.designsystem.surface
import dev.hermeskotlin.designsystem.text
import dev.hermeskotlin.designsystem.title
import dev.hermeskotlin.designsystem.typography
import dev.hermeskotlin.ui.PlatformBackHandler
import dev.hermeskotlin.ui.clearOfWindowControls
import dev.hermeskotlin.ui.fullScreenDialogProperties
import dev.hermeskotlin.ui.resources.Res
import dev.hermeskotlin.ui.resources.chat_close
import dev.hermeskotlin.ui.resources.common_back
import org.jetbrains.compose.resources.stringResource

internal class TranscriptPreview(val title: String, val content: @Composable () -> Unit)

internal val LocalOpenTranscriptPreview = staticCompositionLocalOf<((TranscriptPreview) -> Unit)?> { null }
internal val LocalTranscriptInlineBudget = compositionLocalOf { 0.dp }
internal val LocalTranscriptContentWidth = compositionLocalOf { 0.dp }

internal fun transcriptInlineBudget(viewport: Dp): Dp = viewport.coerceAtLeast(0.dp) * 0.4f

/**
 * Conservative lower bound on whether Markdown [text] rendered at [lineHeight]/[fontSize] inside
 * [contentWidth] is guaranteed to exceed [budget]. Used to skip subcomposing and parsing obviously
 * huge collapsed reasoning blocks while leaving short and borderline blocks to exact measurement.
 */
internal fun obviouslyExceedsInlineBudget(
    text: String,
    budget: Dp,
    contentWidth: Dp,
    lineHeight: TextUnit,
    fontSize: TextUnit,
    density: Density,
): Boolean {
    if (budget <= 0.dp || !lineHeight.isSpecified || !fontSize.isSpecified) return false
    val lineHeightDp = with(density) { lineHeight.toDp() }
    val fontSizeDp = with(density) { fontSize.toDp() }
    if (lineHeightDp <= 0.dp || fontSizeDp <= 0.dp) return false
    if (text.contains("<!--")) return false

    // Match AdaptiveTranscriptDisclosure's 8 dp gap and 12 dp vertical box padding.
    val bodyBudgetDp = (budget - 32.dp).coerceAtLeast(0.dp)
    val neededLines = (bodyBudgetDp / lineHeightDp).toInt() + 1
    // Require a 1.5x + 2-line safety margin so borderline blocks still measure exactly.
    val safeLines = (neededLines * 3) / 2 + 2
    val innerWidthDp = ((if (contentWidth > 0.dp) contentWidth else READING_WIDTH) - 24.dp).coerceAtLeast(1.dp)
    // 0.25 em per visible letter/digit is far narrower than real glyphs and ignores spaces.
    val maxCharsPerLine = ceil(innerWidthDp / (fontSizeDp * 0.25f)).toInt().coerceAtLeast(1)

    var guaranteedLines = 0
    var paraVisibleChars = 0
    var inFence: Char? = null

    fun flushParagraph() {
        if (paraVisibleChars > 0) {
            guaranteedLines += (paraVisibleChars - 1) / maxCharsPerLine + 1
            paraVisibleChars = 0
        }
    }

    for (line in text.lineSequence()) {
        val trimmed = line.trim()
        if (inFence == null) {
            val fenceChar = when {
                trimmed.startsWith("```") -> '`'
                trimmed.startsWith("~~~") -> '~'
                else -> null
            }
            if (fenceChar != null) {
                flushParagraph()
                if (guaranteedLines >= safeLines) return true
                inFence = fenceChar
                continue
            }
        } else {
            if (trimmed.length >= 3 && trimmed.all { it == inFence }) {
                inFence = null
            } else {
                // Code fences scroll horizontally by default, so each line guarantees 1 vertical line.
                guaranteedLines++
                if (guaranteedLines >= safeLines) return true
            }
            continue
        }

        if (trimmed.isEmpty()) {
            flushParagraph()
            if (guaranteedLines >= safeLines) return true
            continue
        }
        // Reference link definitions and tables are left to exact measurement.
        if ((trimmed.startsWith("[") && trimmed.contains("]:")) || trimmed.startsWith("|")) {
            flushParagraph()
            if (guaranteedLines >= safeLines) return true
            continue
        }
        if (startsMarkdownBlock(trimmed)) {
            flushParagraph()
            if (guaranteedLines >= safeLines) return true
        }
        paraVisibleChars += countVisibleProseChars(trimmed)
        val pendingLines = if (paraVisibleChars > 0) (paraVisibleChars - 1) / maxCharsPerLine + 1 else 0
        if (guaranteedLines + pendingLines >= safeLines) return true
    }
    flushParagraph()
    return guaranteedLines >= safeLines
}

private fun startsMarkdownBlock(trimmed: String): Boolean {
    if (trimmed.startsWith("#")) return true
    if (trimmed.length >= 2 && (trimmed[0] == '-' || trimmed[0] == '*' || trimmed[0] == '+') && trimmed[1] == ' ') return true
    var i = 0
    while (i < trimmed.length && trimmed[i].isDigit()) i++
    return i > 0 && i + 1 < trimmed.length && (trimmed[i] == '.' || trimmed[i] == ')') && trimmed[i + 1] == ' '
}

/** Counts letters and digits outside markdown link destinations `](...)` and inline/display math `$...$`. */
private fun countVisibleProseChars(line: String): Int {
    var count = 0
    var i = 0
    while (i < line.length) {
        val ch = line[i]
        if (ch == ']' && i + 1 < line.length && line[i + 1] == '(') {
            val close = line.indexOf(')', i + 2)
            if (close == -1) break
            i = close + 1
            continue
        }
        if (ch == '$') {
            val double = i + 1 < line.length && line[i + 1] == '$'
            val next = if (double) line.indexOf("$$", i + 2) else line.indexOf('$', i + 1)
            if (next == -1) break
            i = next + if (double) 2 else 1
            continue
        }
        if (ch.isLetterOrDigit()) count++
        i++
    }
    return count
}

@Composable
internal fun AdaptiveTranscriptDisclosure(
    icon: @Composable () -> Unit,
    label: String,
    disclosureKey: String? = null,
    initiallyOpen: Boolean = false,
    obviouslyOverBudget: Boolean = false,
    content: @Composable () -> Unit,
) {
    val openPreview = LocalOpenTranscriptPreview.current
    val budget = LocalTranscriptInlineBudget.current
    var inline by rememberSaveable(disclosureKey) { mutableStateOf<Boolean?>(if (initiallyOpen) null else false) }
    if (openPreview == null || budget <= 0.dp) {
        val expanded = inline ?: initiallyOpen
        Disclosure(icon, label, expanded, { inline = !expanded }, content = content)
        return
    }

    val previewBody by rememberUpdatedState(content)
    if (inline == false && obviouslyOverBudget) {
        Disclosure(
            icon,
            label,
            expanded = false,
            onToggle = { openPreview(TranscriptPreview(label) { previewBody() }) },
            opensPreview = true,
        )
        return
    }
    SubcomposeLayout { constraints ->
        val gap = 8.dp.roundToPx()
        val threshold = budget.roundToPx()
        // Measure the real content at chat width. A closed row only needs one pixel over budget.
        val bodyLimit = if (inline == true) constraints.maxHeight else minOf(constraints.maxHeight, (threshold - gap + 1).coerceAtLeast(1))
        val body = subcompose("body") {
            val shape = RoundedCornerShape(Theme[radii][radiusMedium])
            Box(
                Modifier.fillMaxWidth().border(1.dp, Theme[colors][stroke], shape)
                    .background(Theme[colors][surface], shape).padding(12.dp),
            ) { content() }
        }.single().measure(constraints.copy(minHeight = 0, maxHeight = bodyLimit))
        val usePreview = body.height + gap > threshold
        val expanded = inline ?: (initiallyOpen && !usePreview)
        val header = subcompose("header") {
            SideEffect { if (inline == null) inline = expanded }
            Disclosure(
                icon, label, expanded,
                onToggle = {
                    if (!expanded && usePreview) openPreview(TranscriptPreview(label) { previewBody() })
                    else inline = !expanded
                },
                opensPreview = !expanded && usePreview,
            )
        }.single().measure(constraints.copy(minHeight = 0))
        layout(
            constraints.constrainWidth(maxOf(header.width, if (expanded) body.width else 0)),
            constraints.constrainHeight(header.height + if (expanded) gap + body.height else 0),
        ) {
            header.placeRelative(0, 0)
            if (expanded) body.placeRelative(0, header.height + gap)
        }
    }
}

@Composable
internal fun TranscriptPreviewViewer(
    preview: TranscriptPreview,
    docked: Boolean,
    onOpenFile: (GatewayFile) -> Unit,
    onDismiss: () -> Unit,
) {
    val focus = remember { FocusRequester() }
    PlatformBackHandler(enabled = docked, onBack = onDismiss)
    LaunchedEffect(docked) { if (docked) focus.requestFocus() }
    val page = @Composable {
        Column(
            Modifier.fillMaxSize().background(Theme[colors][background])
                .then(if (docked) Modifier.focusRequester(focus).focusable() else Modifier.windowInsetsPadding(WindowInsets.safeDrawing)),
        ) {
            Row(
                Modifier.fillMaxWidth().clearOfWindowControls().padding(start = if (docked) 16.dp else 4.dp, end = 16.dp, top = 6.dp, bottom = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (!docked) IconButton(Lucide.ArrowLeft, stringResource(Res.string.common_back), onDismiss)
                Text(preview.title, modifier = Modifier.weight(1f), style = Theme[typography][title], color = Theme[colors][text])
                if (docked) IconButton(Lucide.X, stringResource(Res.string.chat_close), onDismiss)
            }
            Column(Modifier.fillMaxWidth().weight(1f).verticalScrollWithBar().padding(horizontal = 16.dp, vertical = 8.dp)) {
                // Keep any nested disclosures in the preview the reader already opened.
                CompositionLocalProvider(
                    LocalOpenTranscriptPreview provides null,
                    LocalFileLinks provides { link -> GatewayFile.fromLink(link)?.let(onOpenFile) },
                ) { preview.content() }
            }
        }
    }
    if (docked) page() else Dialog(onDismissRequest = onDismiss, properties = fullScreenDialogProperties()) { page() }
}
