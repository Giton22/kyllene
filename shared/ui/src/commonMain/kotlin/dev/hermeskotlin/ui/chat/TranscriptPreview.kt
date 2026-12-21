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
    if (budget <= 0.dp || !lineHeight.isSp || !fontSize.isSp) return false
    val lineHeightDp = with(density) { lineHeight.toDp() }
    val fontSizeDp = with(density) { fontSize.toDp() }
    if (lineHeightDp <= 0.dp || fontSizeDp <= 0.dp) return false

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
    var fenceRun = 0
    var inMathCloser: String? = null
    var inOrderedList = false

    fun flushParagraph() {
        if (paraVisibleChars > 0) {
            guaranteedLines += (paraVisibleChars - 1) / maxCharsPerLine + 1
            paraVisibleChars = 0
        }
    }

    for (rawLine in text.lineSequence()) {
        val line = rawLine.trimEnd('\r')
        val leadingSpaces = leadingIndentSpaces(line)
        val trimmed = line.trim()

        if (inFence != null) {
            if (isClosingFence(line, leadingSpaces, inFence, fenceRun)) {
                inFence = null
                fenceRun = 0
            } else {
                // Code fences scroll horizontally by default, so each line guarantees 1 vertical line.
                guaranteedLines++
                if (guaranteedLines >= safeLines) return true
            }
            continue
        }

        if (inMathCloser != null) {
            val closeIdx = findUnescapedToken(trimmed, inMathCloser, 0)
            if (closeIdx < 0) continue
            val after = trimmed.substring(closeIdx + inMathCloser.length).trim()
            inMathCloser = null
            if (after.isEmpty()) continue
            if (after.contains("<!--")) return false
            val (visible, openedMath) = scanProseLine(after)
            paraVisibleChars += visible
            inMathCloser = openedMath
            val pendingLines = if (paraVisibleChars > 0) (paraVisibleChars - 1) / maxCharsPerLine + 1 else 0
            if (guaranteedLines + pendingLines >= safeLines) return true
            continue
        }

        val openingFence = openingFence(line, leadingSpaces)
        if (openingFence != null) {
            flushParagraph()
            inOrderedList = false
            if (guaranteedLines >= safeLines) return true
            inFence = openingFence.first
            fenceRun = openingFence.second
            continue
        }

        if (trimmed.isEmpty()) {
            flushParagraph()
            inOrderedList = false
            if (guaranteedLines >= safeLines) return true
            continue
        }
        // Raw HTML blocks and comments can render with zero height; leave to exact measurement.
        if (trimmed.contains("<!--") || (leadingSpaces <= 3 && startsHtmlBlock(trimmed))) {
            return false
        }
        // Reference link definitions and tables are left to exact measurement.
        if ((trimmed.startsWith("[") && trimmed.contains("]:")) || trimmed.startsWith("|")) {
            flushParagraph()
            inOrderedList = false
            if (guaranteedLines >= safeLines) return true
            continue
        }

        val orderedStart = orderedListStartNumber(trimmed)
        if (orderedStart != null) {
            if (paraVisibleChars == 0 || inOrderedList || orderedStart == 1) {
                flushParagraph()
                if (guaranteedLines >= safeLines) return true
                inOrderedList = true
            }
        } else if (startsAtxHeading(trimmed) || startsUnorderedList(trimmed)) {
            flushParagraph()
            inOrderedList = false
            if (guaranteedLines >= safeLines) return true
        }

        val (visible, openedMath) = scanProseLine(trimmed)
        paraVisibleChars += visible
        inMathCloser = openedMath
        val pendingLines = if (paraVisibleChars > 0) (paraVisibleChars - 1) / maxCharsPerLine + 1 else 0
        if (guaranteedLines + pendingLines >= safeLines) return true
    }
    flushParagraph()
    return guaranteedLines >= safeLines
}

private fun leadingIndentSpaces(line: String): Int {
    var spaces = 0
    while (spaces < line.length && line[spaces] == ' ') spaces++
    if (spaces < line.length && line[spaces] == '\t') return 4
    return spaces
}

private fun openingFence(line: String, leadingSpaces: Int): Pair<Char, Int>? {
    if (leadingSpaces > 3 || leadingSpaces >= line.length) return null
    val fenceChar = line[leadingSpaces]
    if (fenceChar != '`' && fenceChar != '~') return null
    var run = 0
    while (leadingSpaces + run < line.length && line[leadingSpaces + run] == fenceChar) run++
    if (run < 3) return null
    // CommonMark 4.5: backtick fence info strings cannot contain backticks (so ```foo``` is inline code).
    if (fenceChar == '`' && line.indexOf('`', leadingSpaces + run) >= 0) return null
    return fenceChar to run
}

private fun isClosingFence(line: String, leadingSpaces: Int, fenceChar: Char, fenceRun: Int): Boolean {
    if (leadingSpaces > 3 || leadingSpaces >= line.length || line[leadingSpaces] != fenceChar) return false
    var run = 0
    while (leadingSpaces + run < line.length && line[leadingSpaces + run] == fenceChar) run++
    if (run < fenceRun) return false
    for (i in leadingSpaces + run until line.length) {
        if (!line[i].isWhitespace()) return false
    }
    return true
}

private fun startsHtmlBlock(trimmed: String): Boolean {
    if (trimmed.length < 2 || trimmed[0] != '<') return false
    val second = trimmed[1]
    if (second == '!' || second == '?' || second == '/') return true
    if (!second.isLetter()) return false
    var i = 2
    while (i < trimmed.length && (trimmed[i].isLetterOrDigit() || trimmed[i] == '-')) i++
    return i == trimmed.length || trimmed[i] == '>' || trimmed[i] == '/' || trimmed[i].isWhitespace()
}

private fun startsAtxHeading(trimmed: String): Boolean {
    var hashes = 0
    while (hashes < trimmed.length && trimmed[hashes] == '#') hashes++
    return hashes in 1..6 && (hashes == trimmed.length || trimmed[hashes] == ' ' || trimmed[hashes] == '\t')
}

private fun startsUnorderedList(trimmed: String): Boolean =
    trimmed.length >= 2 && (trimmed[0] == '-' || trimmed[0] == '*' || trimmed[0] == '+') &&
        (trimmed[1] == ' ' || trimmed[1] == '\t')

private fun orderedListStartNumber(trimmed: String): Int? {
    var i = 0
    while (i < trimmed.length && trimmed[i].isDigit() && i < 10) i++
    if (i !in 1..9 || i + 1 >= trimmed.length) return null
    if ((trimmed[i] != '.' && trimmed[i] != ')') || (trimmed[i + 1] != ' ' && trimmed[i + 1] != '\t')) return null
    return trimmed.substring(0, i).toIntOrNull()
}

private fun isEscapedAt(line: String, index: Int): Boolean {
    var backslashes = 0
    var i = index - 1
    while (i >= 0 && line[i] == '\\') {
        backslashes++
        i--
    }
    return backslashes % 2 == 1
}

private fun findUnescapedToken(line: String, token: String, startIndex: Int): Int {
    var i = line.indexOf(token, startIndex)
    while (i >= 0) {
        if (!isEscapedAt(line, i)) return i
        i = line.indexOf(token, i + 1)
    }
    return -1
}

/**
 * Counts letters and digits outside markdown link destinations `](...)` (supporting balanced
 * parentheses) and TeX math (`$$...$$`, `\[...\]`, `\(...\)`, `$...$`). Returns the count and an
 * unclosed multi-line display math closer (`"$$"` or `"\\]"`) if opened on this line.
 */
private fun scanProseLine(line: String): Pair<Int, String?> {
    var count = 0
    var i = 0
    while (i < line.length) {
        val ch = line[i]
        if (ch == ']' && i + 1 < line.length && line[i + 1] == '(' && !isEscapedAt(line, i)) {
            var j = i + 2
            var depth = 1
            while (j < line.length && depth > 0) {
                when (line[j]) {
                    '\\' -> j++
                    '(' -> depth++
                    ')' -> depth--
                }
                j++
            }
            if (depth > 0) break
            i = j
            continue
        }
        if (ch == '\\' && i + 1 < line.length && !isEscapedAt(line, i)) {
            val nextChar = line[i + 1]
            if (nextChar == '[') {
                val close = findUnescapedToken(line, "\\]", i + 2)
                if (close < 0) return count to "\\]"
                i = close + 2
                continue
            }
            if (nextChar == '(') {
                val close = findUnescapedToken(line, "\\)", i + 2)
                if (close >= 0) {
                    i = close + 2
                    continue
                }
            }
        }
        if (ch == '$' && !isEscapedAt(line, i)) {
            val double = i + 1 < line.length && line[i + 1] == '$'
            if (double) {
                val close = findUnescapedToken(line, "$$", i + 2)
                if (close < 0) return count to "$$"
                i = close + 2
                continue
            } else {
                val close = findUnescapedToken(line, "$", i + 1)
                if (close < 0) break
                i = close + 1
                continue
            }
        }
        if (ch.isLetterOrDigit()) count++
        i++
    }
    return count to null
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
