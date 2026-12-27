package dev.hermeskotlin.ui.chat

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import dev.hermeskotlin.designsystem.components.verticalScrollWithBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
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
                    tool.summary != null || tool.durationSeconds != null || tool.output != null ->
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
    Column(modifier, verticalArrangement = Arrangement.spacedBy(10.dp)) {
        tool.risk?.let { RiskNote(it) }
        tool.input?.let { Block(stringResource(Res.string.chat_tool_input), it, source = source("input")) }
        tool.diff?.let { Block(stringResource(Res.string.chat_tool_changes), it, diff = true, source = source("changes")) }
        tool.output?.let {
            Block(stringResource(if (tool.failed) Res.string.chat_tool_error else Res.string.chat_tool_output), it, source = source(if (tool.failed) "error" else "output"))
        }
        if (tool.running && tool.output == null) {
            Text(stringResource(Res.string.chat_tool_still_running), style = Theme[typography][caption], color = Theme[colors][textTertiary])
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
        Box {
        Box(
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
