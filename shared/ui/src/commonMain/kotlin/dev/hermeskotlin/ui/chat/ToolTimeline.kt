package dev.hermeskotlin.ui.chat

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterExitState
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import com.composables.icons.lucide.AlarmClock
import com.composables.icons.lucide.ArrowLeft
import com.composables.icons.lucide.ChevronDown
import com.composables.icons.lucide.ChevronRight
import com.composables.icons.lucide.Lucide
import com.composables.icons.lucide.ShieldAlert
import com.composables.icons.lucide.X
import com.composeunstyled.Text
import com.composeunstyled.UnstyledIcon
import com.composeunstyled.theme.Theme
import dev.hermeskotlin.core.chat.ChatState
import dev.hermeskotlin.core.chat.ToolActivity
import dev.hermeskotlin.core.chat.TranscriptEvent
import dev.hermeskotlin.designsystem.*
import dev.hermeskotlin.designsystem.components.IconButton
import dev.hermeskotlin.designsystem.components.MarkdownText
import dev.hermeskotlin.designsystem.components.MinTouchTarget
import dev.hermeskotlin.designsystem.components.handCursor
import dev.hermeskotlin.designsystem.components.verticalScrollWithBar
import dev.hermeskotlin.ui.CopyableOnDesktop
import dev.hermeskotlin.ui.PlatformBackHandler
import dev.hermeskotlin.ui.clearOfWindowControls
import dev.hermeskotlin.ui.fullScreenDialogProperties
import dev.hermeskotlin.ui.resources.*
import kotlin.math.roundToLong
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.pluralStringResource
import org.jetbrains.compose.resources.stringResource

private const val INLINE_TOOL_LIMIT = 10
private const val LIVE_TOOL_LIMIT = 4

internal val LocalOpenToolDetails = staticCompositionLocalOf<((String, String) -> Unit)?> { null }

/** Completed tools read like the other disclosures in the reply. The list itself is a flat timeline. */
@Composable
internal fun Tools(
    tools: List<ToolActivity>, messageKey: String, inlineDetails: Boolean = false, silent: Boolean = false,
    routine: TranscriptEvent.Routine? = null, reasoning: String? = null,
    /** The turn ran more than [tools]: its start isn't loaded ([ChatState.partialReplyKey]). */
    partial: Boolean = false,
    expansion: MutableState<Boolean> = rememberSaveable(messageKey) { mutableStateOf(false) },
) {
    var expanded by expansion
    var selectedToolId by rememberSaveable(messageKey) { mutableStateOf<String?>(null) }
    val openToolDetails = LocalOpenToolDetails.current
    val icons = remember(tools) { tools.map { toolIcon(it.name) }.distinct().take(3) }
    val expandedState = stringResource(if (expanded) Res.string.chat_expanded else Res.string.chat_collapsed)
    val interaction = remember { MutableInteractionSource() }
    val total = tools.mapNotNull { it.durationSeconds?.takeIf(::validToolDuration) }.takeIf { it.isNotEmpty() }?.sum()
    Column {
        Row(
            Modifier.heightIn(min = MinTouchTarget)
                .clip(RoundedCornerShape(Theme[radii][radiusSmall]))
                .handCursor()
                .clickable(
                    interaction,
                    indication = rememberHoverIndication(Theme[colors][textSecondary]),
                    role = Role.Button,
                ) { expanded = !expanded }
                .semantics { stateDescription = expandedState }
                .padding(horizontal = 2.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val name = routine?.name?.takeIf { it.isNotBlank() }
            if (name != null) {
                UnstyledIcon(Lucide.AlarmClock, null, Modifier.size(16.dp), tint = Theme[colors][textMuted])
            } else {
                Row(horizontalArrangement = Arrangement.spacedBy((-6).dp)) {
                    icons.forEach { ToolKindIcon(it) }
                }
            }
            Text(
                when {
                    name != null -> pluralStringResource(Res.plurals.chat_silent_routine_tools, tools.size, name, tools.size)
                    silent -> pluralStringResource(Res.plurals.chat_silent_tools, tools.size, tools.size)
                    partial -> stringResource(Res.string.chat_tools_ran_partial, tools.size)
                    else -> pluralStringResource(Res.plurals.chat_tools_ran, tools.size, tools.size)
                },
                modifier = Modifier.weight(1f, fill = false),
                style = Theme[typography][caption],
                color = Theme[colors][textSecondary],
            )
            // The time of some of the calls would read as the time of all of them.
            if (!silent && !partial) total?.let {
                Text("· " + formatDuration(it), style = Theme[typography][caption], color = Theme[colors][textTertiary])
            }
            UnstyledIcon(
                if (expanded) Lucide.ChevronDown else Lucide.ChevronRight,
                contentDescription = null,
                tint = Theme[colors][textMuted],
                modifier = Modifier.size(13.dp),
            )
        }
        if (expanded) {
            routine?.body?.takeIf { it.isNotBlank() }?.let { body ->
                val shape = RoundedCornerShape(Theme[radii][radiusMedium])
                Box(
                    Modifier
                        .fillMaxWidth()
                        .padding(top = 4.dp, bottom = 6.dp)
                        .border(1.dp, Theme[colors][stroke], shape)
                        .background(Theme[colors][surface], shape)
                        .padding(12.dp),
                ) {
                    CopyableOnDesktop { MarkdownText(body) }
                }
            }
            if (!reasoning.isNullOrBlank()) {
                Box(Modifier.padding(bottom = 4.dp)) {
                    Reasoning(reasoning, streaming = false, messageKey = messageKey)
                }
            }
            val limit = if (inlineDetails) tools.size else INLINE_TOOL_LIMIT
            // Keep early failures in a silent summary, with offsets measured from the first call.
            val visible = remember(tools, limit, silent) {
                tools.indices.filter { it >= tools.size - limit || (silent && tools[it].failed) }
            }
            val offsets = remember(tools) { toolTimelineOffsets(tools) }
            val showOffsets = visible.any { offsets[it] != null }
            visible.forEachIndexed { index, position ->
                val tool = tools[position]
                val hasPrevious = visible.getOrNull(index - 1) == position - 1
                val hasNext = visible.getOrNull(index + 1) == position + 1
                key(tool.id) {
                    if (inlineDetails) {
                        InlineTranscriptToolRow(tool, messageKey, offsets[position], showOffsets, hasPrevious, hasNext)
                    } else {
                        ToolTimelineRow(tool, offsets[position], showOffsets, hasPrevious, hasNext) {
                            if (openToolDetails != null) openToolDetails(messageKey, tool.id)
                            else selectedToolId = tool.id
                        }
                    }
                }
            }
        }
    }
    val selected = selectedToolId
    if (selected != null && openToolDetails == null) key(messageKey) {
        ToolDetailsViewer(tools, messageKey, selected) { selectedToolId = null }
    }
}

@Composable
private fun InlineTranscriptToolRow(
    tool: ToolActivity, messageKey: String, offset: String?, showOffsets: Boolean,
    hasPrevious: Boolean, hasNext: Boolean,
) {
    val hasDetails = tool.input != null || tool.output != null || tool.diff != null || tool.risk != null
    var expanded by rememberSaveable { mutableStateOf(false) }
    ToolTimelineRow(
        tool, offset, showOffsets, hasPrevious, hasNext,
        onCollapse = if (expanded) ({ expanded = false }) else null,
        clickLabel = if (expanded) Res.string.chat_hide_details else Res.string.chat_show_details,
        onClick = if (hasDetails) ({ expanded = !expanded }) else null,
    )
    if (hasDetails && expanded) {
        ToolDetailsContent(tool, messageKey, Modifier.padding(start = 26.dp, bottom = 8.dp))
    }
}

/** Older gateways can provide just a tool name and preview, without a result or timing. */
@Composable
internal fun SubagentActivityTimeline(activity: List<String>) {
    Column {
        activity.forEachIndexed { index, line ->
            ToolTimelineRow(
                ToolActivity(id = "activity-$index", name = line.substringBefore(':').trim(), detail = line),
                offset = null, showOffsets = false, hasPrevious = index > 0, hasNext = index < activity.lastIndex,
                titleMaxLines = Int.MAX_VALUE, onClick = null,
            )
        }
    }
}

/** Keep the latest calls visible while the reply is streaming. [partial] as for [Tools]. */
@Composable
internal fun LiveSteps(tools: List<ToolActivity>, messageKey: String, partial: Boolean = false) {
    if (tools.isEmpty()) return

    val earlier = (tools.size - LIVE_TOOL_LIMIT).coerceAtLeast(0)
    val shown = earlier..tools.lastIndex
    val offsets = remember(tools) { toolTimelineOffsets(tools) }
    val showOffsets = shown.any { offsets[it] != null }
    val openToolDetails = LocalOpenToolDetails.current
    var selectedToolId by rememberSaveable(messageKey) { mutableStateOf<String?>(null) }

    Column {
        if (earlier > 0) {
            Text(
                if (partial) stringResource(Res.string.chat_earlier_steps_partial, earlier)
                else pluralStringResource(Res.plurals.chat_earlier_steps, earlier, earlier),
                style = Theme[typography][caption],
                color = Theme[colors][textMuted],
                modifier = Modifier.padding(start = 26.dp, bottom = 4.dp),
            )
        }
        shown.forEach { index ->
            val tool = tools[index]
            key(tool.id) {
                var expanded by rememberSaveable { mutableStateOf(false) }
                val step = if (tool.running) null else toolDone(tool)
                val title = if (step != null) listOfNotNull(step.title.text(), step.detail).joinToString(" ") else tool.title()
                ToolTimelineRow(
                    tool, offsets[index], showOffsets, index > earlier, index < tools.lastIndex,
                    title = title,
                    titleMaxLines = 1,
                    preview = if (expanded) liveToolPreview(tool, step?.detail ?: title) else null,
                    onCollapse = if (expanded) ({ expanded = false }) else null,
                    clickLabel = if (expanded) Res.string.chat_tool_details_page else Res.string.chat_show_details,
                ) {
                    if (!expanded) expanded = true
                    else if (openToolDetails != null) openToolDetails(messageKey, tool.id)
                    else selectedToolId = tool.id
                }
            }
        }
    }
    val selected = selectedToolId
    if (selected != null && openToolDetails == null) key(messageKey) {
        ToolDetailsViewer(tools, messageKey, selected) { selectedToolId = null }
    }
}

@Composable
private fun liveToolPreview(tool: ToolActivity, detail: String): String {
    if (tool.risk != null) return stringResource(Res.string.chat_tool_risk)
    return sequenceOf(tool.summary, tool.output, tool.diff)
        .mapNotNull { it?.let(::stripAnsiEscapes)?.lineSequence()?.firstOrNull(String::isNotBlank)?.trim()?.take(240) }
        .firstOrNull { it != detail }
        ?: stringResource(when {
            tool.failed -> Res.string.chat_tool_failed
            tool.running -> Res.string.chat_tool_still_running
            tool.completed -> Res.string.chat_tool_no_output
            else -> Res.string.chat_tool_completion_unknown
        })
}

/** One kind of tool, using the existing circles and overlap from the original Tools header. */
@Composable
private fun ToolKindIcon(icon: ImageVector) {
    Box(
        Modifier
            .size(24.dp)
            .border(2.dp, Theme[colors][surface], CircleShape)
            .padding(1.dp)
            .background(Theme[colors][surface3], CircleShape),
        contentAlignment = Alignment.Center,
    ) {
        UnstyledIcon(icon, contentDescription = null, tint = Theme[colors][textTertiary], modifier = Modifier.size(11.dp))
    }
}

private fun validToolDuration(value: Double) = value.isFinite() && value >= 0

private fun ToolActivity.title() =
    (detail?.takeIf(String::isNotBlank) ?: summary)?.lineSequence()?.firstOrNull()?.trim()
        .takeUnless { it.isNullOrEmpty() } ?: name

@Composable
private fun ToolActivity.statusColor() = when {
    running -> Theme[colors][accentText]
    failed -> Theme[colors][danger]
    completed -> Theme[colors][success]
    else -> Theme[colors][textTertiary]
}

@Composable
private fun ToolActivity.statusLabel() = stringResource(when {
    failed -> Res.string.chat_tool_failed
    running -> Res.string.chat_tool_still_running
    completed -> Res.string.chat_tool_completed
    else -> Res.string.chat_tool_completion_unknown
})

@Composable
private fun ToolTimelineRow(
    tool: ToolActivity,
    offset: String?,
    showOffsets: Boolean,
    hasPrevious: Boolean,
    hasNext: Boolean,
    title: String = tool.title(),
    titleMaxLines: Int = 2,
    preview: String? = null,
    onCollapse: (() -> Unit)? = null,
    clickLabel: StringResource = Res.string.chat_tool_details_page,
    onClick: (() -> Unit)?,
) {
    val status = tool.statusColor()
    val statusLabel = tool.statusLabel()
    val rail = Theme[colors][textMuted].copy(alpha = 0.55f)
    val click = if (onClick == null) Modifier else Modifier.handCursor()
        .clickable(onClickLabel = stringResource(clickLabel), role = Role.Button, onClick = onClick)
    Box {
        Canvas(Modifier.matchParentSize()) {
            val inset = 12.dp.toPx()
            val x = if (layoutDirection == LayoutDirection.Ltr) inset else size.width - inset
            if (hasPrevious) drawLine(rail, Offset(x, 0f), Offset(x, 6.dp.toPx()), 1.dp.toPx())
            if (hasNext) drawLine(rail, Offset(x, 25.dp.toPx()), Offset(x, size.height), 1.dp.toPx())
        }
        UnstyledIcon(
            toolIcon(tool.name),
            contentDescription = null,
            tint = status,
            modifier = Modifier.align(Alignment.TopStart).padding(start = 5.dp, top = 8.dp).size(14.dp),
        )
        Column(
            Modifier.fillMaxWidth()
                .heightIn(min = MinTouchTarget)
                .clip(RoundedCornerShape(Theme[radii][radiusSmall]))
                .then(click)
                .semantics(mergeDescendants = true) { stateDescription = statusLabel }
                .padding(start = 26.dp, end = 6.dp, top = 6.dp, bottom = 6.dp),
        ) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.Top,
            ) {
                if (showOffsets) Text(
                    offset.orEmpty(), Modifier.widthIn(min = 44.dp, max = 80.dp),
                    style = Theme[typography][caption], color = Theme[colors][textSecondary],
                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
                Text(title, Modifier.weight(1f), style = Theme[typography][label], color = Theme[colors][text],
                    maxLines = titleMaxLines, overflow = TextOverflow.Ellipsis)
                AnimatedVisibility(
                    visible = onCollapse != null,
                    enter = EnterTransition.None,
                    exit = fadeOut(tween(durationMillis = 90, delayMillis = 130)),
                ) {
                    val rotation by transition.animateFloat(
                        transitionSpec = { tween(durationMillis = 130) },
                        label = "tool preview chevron",
                    ) { if (it == EnterExitState.Visible) 90f else 0f }
                    val collapseLabel = stringResource(Res.string.chat_hide_details)
                    Box(
                        Modifier.width(MinTouchTarget).height(20.dp).then(
                            if (onCollapse != null) Modifier
                                .handCursor()
                                .clickable(role = Role.Button, onClick = onCollapse)
                                .semantics { contentDescription = collapseLabel }
                            else Modifier,
                        ),
                        contentAlignment = Alignment.Center,
                    ) {
                        UnstyledIcon(
                            Lucide.ChevronRight, contentDescription = null, tint = Theme[colors][textSecondary],
                            modifier = Modifier.size(14.dp).graphicsLayer { rotationZ = rotation },
                        )
                    }
                }
                ToolDuration(tool)
                if (tool.risk != null) {
                    UnstyledIcon(Lucide.ShieldAlert, stringResource(Res.string.chat_tool_suspicious), tint = Theme[colors][warning], modifier = Modifier.size(14.dp))
                }
            }
            if (preview != null) Text(
                preview, Modifier.padding(top = 4.dp),
                style = Theme[typography][bodySmall], color = Theme[colors][textSecondary],
                maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun ToolDuration(tool: ToolActivity) {
    tool.durationSeconds?.takeIf(::validToolDuration)?.let { duration ->
        val text = if (duration < 60) {
            val tenths = (duration * 10).roundToLong()
            "${tenths / 10}.${tenths % 10}s"
        } else formatDuration(duration)
        Text(text, style = Theme[typography][caption], color = Theme[colors][textSecondary])
    }
}

@Composable
internal fun ToolDetailsViewer(
    tools: List<ToolActivity>,
    messageKey: String,
    selectedToolId: String,
    docked: Boolean = false,
    showBack: Boolean = !docked,
    onDismiss: () -> Unit,
) {
    var expandedIds by rememberSaveable { mutableStateOf(arrayOf(selectedToolId)) }
    val selectedRow = remember { BringIntoViewRequester() }
    val offsets = remember(tools) { toolTimelineOffsets(tools) }
    val showOffsets = offsets.any { it != null }
    LaunchedEffect(selectedToolId) {
        if (selectedToolId !in expandedIds) expandedIds = expandedIds + selectedToolId
        withFrameNanos { }
        selectedRow.bringIntoView()
    }
    val focus = remember { FocusRequester() }
    PlatformBackHandler(enabled = docked, onBack = onDismiss)
    LaunchedEffect(docked) { if (docked) focus.requestFocus() }
    val page = @Composable {
        Column(
            Modifier.fillMaxSize().background(Theme[colors][background])
                .then(if (docked) Modifier.focusRequester(focus).focusable() else Modifier.windowInsetsPadding(WindowInsets.safeDrawing)),
        ) {
            Row(
                Modifier.fillMaxWidth().clearOfWindowControls().padding(
                    start = if (docked) 16.dp else 4.dp, end = 16.dp, top = 6.dp, bottom = 10.dp,
                ),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (showBack) IconButton(Lucide.ArrowLeft, stringResource(Res.string.common_back), onDismiss)
                Text(
                    stringResource(Res.string.chat_tool_details_page),
                    modifier = if (showBack) Modifier else Modifier.weight(1f),
                    style = Theme[typography][title], color = Theme[colors][text],
                )
                if (!showBack) IconButton(Lucide.X, stringResource(Res.string.chat_close), onDismiss)
            }
            Column(
                Modifier.fillMaxWidth().weight(1f).verticalScrollWithBar().padding(horizontal = 16.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                tools.forEachIndexed { index, tool ->
                    if (index > 0) {
                        Box(Modifier.fillMaxWidth().size(1.dp).background(Theme[colors][textMuted].copy(alpha = 0.45f)))
                    }
                    key(tool.id) {
                        val expanded = tool.id in expandedIds
                        ToolComparisonRow(
                            tool, messageKey, expanded, offsets[index], showOffsets,
                            modifier = if (tool.id == selectedToolId) Modifier.bringIntoViewRequester(selectedRow) else Modifier,
                        ) {
                            expandedIds = if (expanded) expandedIds.filterNot { it == tool.id }.toTypedArray()
                            else expandedIds + tool.id
                        }
                    }
                }
            }
        }
    }
    if (docked) page() else Dialog(onDismissRequest = onDismiss, properties = fullScreenDialogProperties()) { page() }
}

@Composable
private fun ToolComparisonRow(
    tool: ToolActivity, messageKey: String, expanded: Boolean, offset: String?, showOffsets: Boolean,
    modifier: Modifier, onToggle: () -> Unit,
) {
    val status = tool.statusLabel()
    Column {
        Row(
            modifier.fillMaxWidth().heightIn(min = MinTouchTarget).handCursor().clickable(
                onClickLabel = stringResource(if (expanded) Res.string.chat_hide_details else Res.string.chat_show_details),
                role = Role.Button, onClick = onToggle,
            ).semantics { stateDescription = status },
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            UnstyledIcon(toolIcon(tool.name), null, tint = tool.statusColor(), modifier = Modifier.size(16.dp))
            if (showOffsets) Text(
                offset.orEmpty(), Modifier.widthIn(min = 44.dp),
                style = Theme[typography][caption], color = Theme[colors][textSecondary],
            )
            Text(
                tool.title(), Modifier.weight(1f), style = Theme[typography][label], color = Theme[colors][text],
                maxLines = 2, overflow = TextOverflow.Ellipsis,
            )
            ToolDuration(tool)
            UnstyledIcon(
                if (expanded) Lucide.ChevronDown else Lucide.ChevronRight,
                null, tint = Theme[colors][textMuted], modifier = Modifier.size(14.dp),
            )
        }
        if (expanded) {
            Column(Modifier.fillMaxWidth().padding(bottom = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                ToolDetailsContent(tool, messageKey)
                if (tool.output.isNullOrBlank() && tool.diff.isNullOrBlank()) {
                    val summary = tool.summary?.takeIf { it.isNotBlank() }
                        ?: if (tool.running) null else stringResource(Res.string.chat_tool_no_output)
                    summary?.let {
                        Text(it, style = Theme[typography][bodySmall], color = Theme[colors][textSecondary])
                    }
                }
            }
        }
    }
}

/** A relative offset needs the live receipt time of both this call and the first listed call. */
internal fun toolTimelineOffsets(tools: List<ToolActivity>): List<String?> {
    val origin = tools.firstOrNull()?.startedAt?.takeIf(Double::isFinite)
    return tools.map { tool ->
        val start = tool.startedAt?.takeIf(Double::isFinite)
        if (origin == null || start == null || start < origin) null else {
            val tenths = ((start - origin) * 10).roundToLong()
            val seconds = tenths / 10
            when {
                seconds >= 3600 -> "+${seconds / 3600}h ${seconds / 60 % 60}m"
                seconds >= 60 -> "+${seconds / 60}m ${seconds % 60}s"
                else -> "+$seconds.${tenths % 10}s"
            }
        }
    }
}
