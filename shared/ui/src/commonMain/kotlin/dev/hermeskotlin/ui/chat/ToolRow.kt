package dev.hermeskotlin.ui.chat

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import dev.hermeskotlin.designsystem.components.verticalScrollWithBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import com.composables.icons.lucide.Check
import com.composables.icons.lucide.ChevronDown
import com.composables.icons.lucide.ChevronRight
import com.composables.icons.lucide.CircleX
import com.composables.icons.lucide.Lucide
import com.composables.icons.lucide.ShieldAlert
import com.composables.icons.lucide.Wrench
import com.composeunstyled.Text
import com.composeunstyled.UnstyledIcon
import com.composeunstyled.theme.Theme
import dev.hermeskotlin.core.chat.ToolActivity
import dev.hermeskotlin.core.chat.ToolResult
import dev.hermeskotlin.core.chat.ToolRisk
import dev.hermeskotlin.designsystem.background
import dev.hermeskotlin.designsystem.caption
import dev.hermeskotlin.designsystem.code
import dev.hermeskotlin.designsystem.colors
import dev.hermeskotlin.designsystem.components.CopyButton
import dev.hermeskotlin.designsystem.components.LocalTextHighlights
import dev.hermeskotlin.designsystem.components.highlightColor
import dev.hermeskotlin.designsystem.components.withHighlights
import dev.hermeskotlin.designsystem.components.Spinner
import dev.hermeskotlin.designsystem.components.HorizontalScrollbar
import dev.hermeskotlin.designsystem.components.ScrollbarBox
import dev.hermeskotlin.designsystem.components.handCursor
import dev.hermeskotlin.ui.isDesktop
import dev.hermeskotlin.designsystem.danger
import dev.hermeskotlin.designsystem.label
import dev.hermeskotlin.designsystem.radii
import dev.hermeskotlin.designsystem.radiusSmall
import dev.hermeskotlin.designsystem.stroke
import dev.hermeskotlin.designsystem.success
import dev.hermeskotlin.designsystem.text
import dev.hermeskotlin.designsystem.textSecondary
import dev.hermeskotlin.designsystem.textTertiary
import dev.hermeskotlin.designsystem.typography
import dev.hermeskotlin.designsystem.warning
import dev.hermeskotlin.ui.resources.*
import org.jetbrains.compose.resources.stringResource

/**
 * One tool call in a reply's tool list: its name, time and one-line summary; tap it to see what it
 * was given and what came back, or the edit it made.
 */
@Composable
internal fun ToolRow(tool: ToolActivity, messageKey: String? = null) {
    val hasDetails = tool.input != null || tool.output != null || tool.diff != null || tool.risk != null
    // Saved: what was opened stays open when the activity is made again, as on unfolding a foldable.
    var expanded by rememberSaveable(tool.id) { mutableStateOf(false) }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(Theme[radii][radiusSmall]))
                .then(if (hasDetails) Modifier.handCursor().clickable { expanded = !expanded } else Modifier),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.Top,
        ) {
            Box(Modifier.padding(top = 3.dp)) {
                when {
                    tool.running -> Spinner(Modifier.size(14.dp))
                    tool.failed -> UnstyledIcon(Lucide.CircleX, contentDescription = stringResource(Res.string.chat_tool_failed), tint = Theme[colors][danger], modifier = Modifier.size(14.dp))
                    !tool.outcomeUnknown && (tool.summary != null || tool.durationSeconds != null || tool.output != null) ->
                        UnstyledIcon(Lucide.Check, contentDescription = null, tint = Theme[colors][success], modifier = Modifier.size(14.dp))
                    else -> UnstyledIcon(Lucide.Wrench, contentDescription = null, tint = Theme[colors][textTertiary], modifier = Modifier.size(14.dp))
                }
            }
            Column(Modifier.weight(1f)) {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(tool.name, style = Theme[typography][label], color = Theme[colors][text])
                    tool.durationSeconds?.let {
                        Text(formatDuration(it), style = Theme[typography][caption], color = Theme[colors][textTertiary], modifier = Modifier.padding(top = 2.dp))
                    }
                    if (tool.risk != null) {
                        Row(
                            Modifier.padding(top = 2.dp),
                            horizontalArrangement = Arrangement.spacedBy(3.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            UnstyledIcon(Lucide.ShieldAlert, contentDescription = null, tint = Theme[colors][warning], modifier = Modifier.size(12.dp))
                            Text(stringResource(Res.string.chat_tool_suspicious), style = Theme[typography][caption], color = Theme[colors][warning])
                        }
                    }
                }
                val detail = tool.summary ?: tool.detail
                if (!detail.isNullOrBlank() && !expanded) {
                    Text(
                        detail.trim(),
                        style = Theme[typography][caption],
                        color = Theme[colors][textTertiary],
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            if (hasDetails) {
                UnstyledIcon(
                    if (expanded) Lucide.ChevronDown else Lucide.ChevronRight,
                    contentDescription = stringResource(if (expanded) Res.string.chat_hide_details else Res.string.chat_show_details),
                    tint = Theme[colors][textTertiary],
                    modifier = Modifier.padding(top = 3.dp).size(14.dp),
                )
            }
        }
        AnimatedVisibility(visible = expanded) {
            ToolDetailsContent(tool, messageKey, Modifier.padding(start = 24.dp))
        }
    }
}

@Composable
internal fun ToolDetailsContent(tool: ToolActivity, messageKey: String?, modifier: Modifier = Modifier) {
    // The input, changes and output can each be commented on, named after the call so the agent finds it.
    fun source(part: String) = messageKey?.let {
        val what = tool.detail?.lineSequence()?.firstOrNull()?.trim()?.takeIf { d -> d.isNotEmpty() }?.let { d -> " (“${d.take(80)}”)" }.orEmpty()
        CommentSource(it, "the $part of your ${tool.name} tool call$what", code = true)
    }
    val rest = rememberRestOfResult(tool)
    val whole = rest?.read as? ToolResult.Whole
    val output = whole?.output ?: tool.output
    val failed = whole?.failed ?: tool.failed
    Column(modifier, verticalArrangement = Arrangement.spacedBy(10.dp)) {
        tool.risk?.let { RiskNote(it) }
        tool.input?.let { Block(stringResource(Res.string.chat_tool_input), it, source = source("input")) }
        tool.diff?.let { Block(stringResource(Res.string.chat_tool_changes), it, diff = true, source = source("changes")) }
        output?.let {
            Block(stringResource(if (failed) Res.string.chat_tool_error else Res.string.chat_tool_output), it, source = source(if (failed) "error" else "output"))
        }
        if (rest != null) RestOfResultLine(rest)
        if (tool.running && tool.output == null) {
            Text(stringResource(Res.string.chat_tool_still_running), style = Theme[typography][caption], color = Theme[colors][textTertiary])
        }
    }
}

/** Reads the whole result of a call the chat has only the beginning of, by its stored row; null where nothing can (previews). */
internal val LocalToolResults = staticCompositionLocalOf<(suspend (Long) -> ToolResult?)?> { null }

/** The rest of a cut result: [read] is null while it's on its way. */
private class RestOfResult(val read: ToolResult?, val retry: () -> Unit)

/** Asks for the whole result of [tool] now that it's open; null when what the chat has is all there is. */
@Composable
private fun rememberRestOfResult(tool: ToolActivity): RestOfResult? {
    val row = tool.cutRow ?: return null
    val load = LocalToolResults.current ?: return null
    var attempt by remember(row) { mutableIntStateOf(0) }
    var read by remember(row) { mutableStateOf<ToolResult?>(null) }
    LaunchedEffect(row, attempt) {
        read = null
        read = load(row) ?: ToolResult.Failed(null)
    }
    return RestOfResult(read) { attempt++ }
}

/** Under the beginning of a cut result: that the rest is coming, or why it isn't. */
@Composable
private fun RestOfResultLine(rest: RestOfResult) {
    when (val read = rest.read) {
        is ToolResult.Whole -> Unit
        null -> Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Spinner(Modifier.size(12.dp))
            Text(stringResource(Res.string.chat_tool_loading_rest), style = Theme[typography][caption], color = Theme[colors][textTertiary])
        }
        is ToolResult.Failed -> Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(
                listOfNotNull(stringResource(Res.string.chat_tool_rest_failed), read.message?.takeIf { it.isNotBlank() }).joinToString(" "),
                modifier = Modifier.weight(1f, fill = false),
                style = Theme[typography][caption],
                color = Theme[colors][textSecondary],
            )
            RetryChip(stringResource(Res.string.chat_try_again), onClick = rest.retry)
        }
    }
}

/** What the scan found in the output. The agent still saw it, fenced off as untrusted. */
@Composable
private fun RiskNote(risk: ToolRisk) {
    val shape = RoundedCornerShape(Theme[radii][radiusSmall])
    val tint = Theme[colors][warning]
    Column(
        Modifier
            .fillMaxWidth()
            .border(1.dp, tint.copy(alpha = 0.4f), shape)
            .background(tint.copy(alpha = 0.08f), shape)
            .padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(
            stringResource(Res.string.chat_tool_risk),
            style = Theme[typography][caption],
            color = Theme[colors][text],
        )
        risk.labels.takeIf { it.isNotEmpty() }?.let { labels ->
            Text(stringResource(Res.string.chat_tool_risk_found, labels.joinToString(", ")), style = Theme[typography][caption], color = Theme[colors][textSecondary])
        }
        if (risk.redacted) {
            Text(stringResource(Res.string.chat_tool_redacted), style = Theme[typography][caption], color = Theme[colors][textSecondary])
        }
    }
}

/** A titled, scrollable box of monospaced text with a copy button. */
@Composable
private fun Block(title: String, content: String, diff: Boolean = false, source: CommentSource? = null) {
    val shape = RoundedCornerShape(Theme[radii][radiusSmall])
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(title, style = Theme[typography][caption], color = Theme[colors][textSecondary], modifier = Modifier.weight(1f))
            CopyButton(content)
        }
        val sideways = rememberScrollState()
        // Stripped before it's cut, as an escape sequence can lie across two pieces.
        val pieces = remember(content) { if (content.length > PIECE_CHARS) stripAnsiEscapes(content).inPieces() else null }
        Box {
        if (pieces != null) LongText(pieces, source, sideways, shape) else Box(
            Modifier
                .fillMaxWidth()
                .heightIn(max = 260.dp)
                .border(1.dp, Theme[colors][stroke], shape)
                .background(Theme[colors][background], shape)
                .verticalScrollWithBar()
                // Long lines scroll sideways rather than wrapping, so output keeps its columns.
                .horizontalScroll(sideways)
                .padding(10.dp),
        ) {
            CommentableSelection(source) {
                BasicText(
                    (if (diff) diffText(content) else AnnotatedString(stripAnsiEscapes(content))).withHighlights(LocalTextHighlights.current, highlightColor()),
                    style = Theme[typography][code].copy(color = Theme[colors][text]),
                    softWrap = false,
                )
            }
        }
        // The desktop's bar along the foot, for the long lines.
        if (isDesktop) Box(Modifier.matchParentSize()) { HorizontalScrollbar(sideways, Modifier.align(Alignment.BottomStart).fillMaxWidth()) }
        }
    }
}

/** A whole result can run to megabytes, which laid out as one text would freeze the screen: only the pieces in view are. */
@Composable
private fun LongText(pieces: List<String>, source: CommentSource?, sideways: ScrollState, shape: Shape) {
    val state = rememberLazyListState()
    ScrollbarBox(
        state,
        Modifier.fillMaxWidth().heightIn(max = 260.dp).border(1.dp, Theme[colors][stroke], shape).background(Theme[colors][background], shape),
    ) {
        LazyColumn(Modifier.horizontalScroll(sideways), state, contentPadding = PaddingValues(10.dp)) {
            items(pieces) { piece ->
                CommentableSelection(source) {
                    BasicText(
                        AnnotatedString(piece).withHighlights(LocalTextHighlights.current, highlightColor()),
                        style = Theme[typography][code].copy(color = Theme[colors][text]),
                        softWrap = false,
                    )
                }
            }
        }
    }
}

/** The longest text laid out at once, the length tool output has been shown at until now. */
private const val PIECE_CHARS = 8_000

/** The text in pieces of whole lines, up to [PIECE_CHARS] each; a longer line is broken, never inside a character. */
internal fun String.inPieces(): List<String> = buildList {
    var start = 0
    while (start < length) {
        var end = (start + PIECE_CHARS).coerceAtMost(length)
        var next = end
        if (end < length) {
            val lineEnd = lastIndexOf('\n', end)
            if (lineEnd > start) {
                end = lineEnd
                next = lineEnd + 1
            } else if (this@inPieces[end - 1].isHighSurrogate()) {
                end--
                next = end
            }
        }
        add(substring(start, end))
        start = next
    }
}

/** Added lines in the success colour, removed ones in danger, hunk headers quiet. */
@Composable
private fun diffText(diff: String): AnnotatedString {
    val added = Theme[colors][success]
    val removed = Theme[colors][danger]
    val quiet = Theme[colors][textTertiary]
    return buildAnnotatedString {
        stripAnsiEscapes(diff).lines().forEachIndexed { i, line ->
            if (i > 0) append('\n')
            val color = when {
                line.startsWith("+++") || line.startsWith("---") || line.startsWith("@@") -> quiet
                line.startsWith("+") -> added
                line.startsWith("-") -> removed
                else -> null
            }
            if (color != null) withStyle(SpanStyle(color = color)) { append(line) } else append(line)
        }
    }
}

internal fun formatDuration(seconds: Double): String = when {
    seconds < 1 -> "<1s"
    seconds < 60 -> "${seconds.toInt()}s"
    else -> "${(seconds / 60).toInt()}m ${(seconds % 60).toInt()}s"
}

private val ANSI_ESCAPE = Regex("\u001B\\[[0-?]*[ -/]*[@-~]|\u001B\\][^\u0007\u001B]*(?:\u0007|\u001B\\\\)|\u001B[@-Z\\\\-_]")

/**
 * [text] without terminal escape sequences (colours, cursor moves, hyperlinks): a tool's diff or output can carry
 * them when the command wrote them for a terminal (#808). Other text is left as it is.
 */
internal fun stripAnsiEscapes(text: String): String =
    if (text.indexOf('\u001B') < 0) text else ANSI_ESCAPE.replace(text, "")
