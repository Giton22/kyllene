package dev.hermeskotlin.ui.chat

import dev.hermeskotlin.designsystem.components.ScrollbarBox
import dev.hermeskotlin.designsystem.components.handCursor
import dev.hermeskotlin.ui.isDesktop
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.runtime.snapshotFlow

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.indication
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.composables.icons.lucide.Check
import com.composables.icons.lucide.ChevronDown
import com.composables.icons.lucide.ChevronRight
import com.composables.icons.lucide.Lucide
import com.composables.icons.lucide.Square
import com.composables.icons.lucide.Terminal
import com.composables.icons.lucide.X
import com.composeunstyled.Text
import com.composeunstyled.UnstyledIcon
import com.composeunstyled.theme.Theme
import dev.hermeskotlin.designsystem.rememberHoverIndication
import dev.hermeskotlin.core.chat.BackgroundProcess
import dev.hermeskotlin.core.chat.ChatSession
import dev.hermeskotlin.core.chat.SubagentRow
import dev.hermeskotlin.designsystem.LocalDesktopLayout
import dev.hermeskotlin.designsystem.accentText
import dev.hermeskotlin.designsystem.body
import dev.hermeskotlin.designsystem.bodySmall
import dev.hermeskotlin.designsystem.caption
import dev.hermeskotlin.designsystem.code
import dev.hermeskotlin.designsystem.colors
import dev.hermeskotlin.designsystem.components.BottomSheet
import dev.hermeskotlin.designsystem.components.CopyButton
import dev.hermeskotlin.designsystem.components.MinTouchTarget
import dev.hermeskotlin.designsystem.components.Spinner
import dev.hermeskotlin.designsystem.danger
import dev.hermeskotlin.designsystem.dangerSoft
import dev.hermeskotlin.designsystem.eyebrow
import dev.hermeskotlin.designsystem.label
import dev.hermeskotlin.designsystem.radii
import dev.hermeskotlin.designsystem.radiusLarge
import dev.hermeskotlin.designsystem.radiusSmall
import dev.hermeskotlin.designsystem.stroke
import dev.hermeskotlin.designsystem.strokeStrong
import dev.hermeskotlin.designsystem.success
import dev.hermeskotlin.designsystem.successSoft
import dev.hermeskotlin.designsystem.surface
import dev.hermeskotlin.designsystem.surface2
import dev.hermeskotlin.designsystem.surface3
import dev.hermeskotlin.designsystem.text
import dev.hermeskotlin.designsystem.textMuted
import dev.hermeskotlin.designsystem.textSecondary
import dev.hermeskotlin.designsystem.textTertiary
import dev.hermeskotlin.designsystem.title
import dev.hermeskotlin.designsystem.typography
import dev.hermeskotlin.designsystem.well
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import dev.hermeskotlin.ui.resources.*
import org.jetbrains.compose.resources.pluralStringResource
import org.jetbrains.compose.resources.stringResource

data class ProcessesState(
    /** Null until the first answer arrives. */
    val processes: List<BackgroundProcess>? = null,
    val unavailable: Boolean = false,
    /** The processes being stopped right now. */
    val stopping: Set<String> = emptySet(),
    val message: String? = null,
    /** The subagents running now; null until the first answer arrives. */
    val subagents: List<SubagentRow>? = null,
    val subagentsUnavailable: Boolean = false,
) {
    /** A poll's answer. One that didn't come keeps the last list, and only says unavailable when there is none. */
    internal fun withProcesses(answer: List<BackgroundProcess>?): ProcessesState =
        if (answer == null) copy(unavailable = processes == null) else copy(processes = answer, unavailable = false)

    internal fun withSubagents(answer: List<SubagentRow>?): ProcessesState =
        if (answer == null) copy(subagentsUnavailable = subagents == null) else copy(subagents = answer, subagentsUnavailable = false)
}

/**
 * The open chat's background processes, polled while the sheet is open, as Desktop's status stack
 * does; `process.list` is cheap and the output tail moves faster than any change event.
 */
class ProcessesController(
    private val scope: CoroutineScope,
    private val idle: StateFlow<Boolean> = MutableStateFlow(false),
) {

    private val _state = MutableStateFlow(ProcessesState())
    val state: StateFlow<ProcessesState> = _state.asStateFlow()

    private var polling: Job? = null
    private var shownChat: ChatSession? = null

    fun start(chats: StateFlow<ChatSession?>) {
        stop()
        _state.value = ProcessesState()
        polling = scope.launch {
            chats.collectLatest { chat ->
                shownChat = chat
                _state.value = ProcessesState()
                idle.collectLatest { isIdle ->
                    if (isIdle) return@collectLatest
                    coroutineScope {
                        launch {
                            while (isActive) {
                                val processes = chat?.processes()
                                if (chats.value === chat) _state.update { it.withProcesses(processes) }
                                delay(POLL_MILLIS)
                            }
                        }
                        while (isActive) {
                            val subagents = chat?.activeSubagents()
                            if (chats.value === chat) _state.update { it.withSubagents(subagents) }
                            delay(POLL_MILLIS)
                        }
                    }
                }
            }
        }
    }

    fun stop() {
        polling?.cancel()
        polling = null
        shownChat = null
    }

    fun kill(chats: StateFlow<ChatSession?>, process: BackgroundProcess) {
        val chat = chats.value ?: return
        val owner = polling ?: return
        val state = _state.value
        if (shownChat !== chat || process.id in state.stopping ||
            state.processes?.any { it.id == process.id && it.running } != true
        ) return
        _state.update { it.copy(stopping = it.stopping + process.id, message = null) }
        scope.launch {
            val outcome = chat.killProcess(process.id)
            val processes = chat.processes()
            if (polling !== owner || chats.value !== chat) return@launch
            _state.update {
                it.copy(
                    processes = processes ?: it.processes,
                    stopping = it.stopping - process.id,
                    message = outcome,
                )
            }
        }
    }

    private companion object {
        const val POLL_MILLIS = 2_000L
    }
}

@Composable
fun ProcessesSheet(
    visible: Boolean,
    controller: ProcessesController,
    onStart: () -> Unit,
    onKill: (BackgroundProcess) -> Unit,
    onDismiss: () -> Unit,
) {
    DisposableEffect(visible, controller) {
        if (visible) onStart()
        onDispose { controller.stop() }
    }
    ProcessesSheetView(visible, controller.state.collectAsStateWithLifecycle().value, onKill, onDismiss)
}

/** The processes sheet's layout, apart from its controller, so previews can draw it from sample data. */
@Composable
internal fun ProcessesSheetView(
    visible: Boolean,
    state: ProcessesState,
    onKill: (BackgroundProcess) -> Unit,
    onDismiss: () -> Unit,
    initiallyExpanded: String? = null,
) {
    var expanded by remember { mutableStateOf(initiallyExpanded) }
    BottomSheet(visible = visible, onDismiss = onDismiss) {
        val processes = state.processes
        val running = processes?.filter { it.running }.orEmpty()
        val finished = processes?.filterNot { it.running }.orEmpty()
        val subagents = state.subagents.orEmpty()
        val active = running.size + subagents.sumOf { it.count() }
        // A first answer is still out, and what has come is empty: no claim yet that nothing runs.
        val waiting = ((processes == null && !state.unavailable) || (state.subagents == null && !state.subagentsUnavailable)) &&
            processes.isNullOrEmpty() && subagents.isEmpty()
        Header(
            when {
                active > 0 -> pluralStringResource(Res.plurals.chat_processes_running, active, active)
                processes != null && state.subagents != null -> stringResource(Res.string.chat_processes_none_running)
                else -> stringResource(Res.string.chat_processes_subtitle)
            },
            live = active > 0,
        )
        when {
            waiting -> Box(Modifier.fillMaxWidth().padding(32.dp), contentAlignment = Alignment.Center) { Spinner() }
            else -> ScrollbarBox(Modifier.weight(1f, fill = false)) { listState -> LazyColumn(
                Modifier.fillMaxWidth().heightIn(max = 560.dp),
                state = listState,
                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 4.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                if (subagents.isNotEmpty()) {
                    item("subagents") { SectionLabel(stringResource(Res.string.chat_processes_subagents), count = subagents.sumOf { it.count() }) }
                    items(subagents, key = { "subagent:${it.key}" }) { SubagentCard(it) }
                }
                // A chat that isn't attached yet gets neither list, and the one note below says why.
                if (state.subagentsUnavailable && processes != null) {
                    item("subagents-unavailable") { Note(stringResource(Res.string.chat_processes_subagents_unavailable)) }
                }
                // Finished ones have their own label.
                if (subagents.isNotEmpty() && running.isNotEmpty()) {
                    item("shell-processes") { SectionLabel(stringResource(Res.string.chat_processes_shell), count = running.size, divider = true) }
                }
                when {
                    processes == null -> if (state.unavailable) {
                        item("processes-unavailable") { Note(stringResource(Res.string.chat_available_after_first_reply)) }
                    }
                    processes.isNotEmpty() -> Unit
                    state.subagents?.isEmpty() == true -> item("empty") { Note(stringResource(Res.string.chat_processes_empty)) }
                    else -> item("empty-processes") { Note(stringResource(Res.string.chat_processes_shell_empty)) }
                }
                items(running, key = { it.id }) { process ->
                    RunningCard(
                        process,
                        expanded = expanded == process.id,
                        stopping = process.id in state.stopping,
                        onToggle = { expanded = if (expanded == process.id) null else process.id },
                        onKill = { onKill(process) },
                    )
                }
                if (finished.isNotEmpty()) {
                    item(key = "finished") {
                        SectionLabel(
                            stringResource(Res.string.chat_processes_finished),
                            count = finished.size,
                            divider = running.isNotEmpty() || subagents.isNotEmpty(),
                        )
                    }
                    items(finished, key = { it.id }) { process ->
                        FinishedRow(
                            process,
                            expanded = expanded == process.id,
                            onToggle = { expanded = if (expanded == process.id) null else process.id },
                        )
                    }
                }
            } }
        }
        state.message?.let { Note(it) }
    }
}

/** A subagent and those it started in turn. */
private fun SubagentRow.count(): Int = 1 + children.sumOf { it.count() }

@Composable
private fun SectionLabel(label: String, count: Int? = null, divider: Boolean = false) {
    Column(
        Modifier.fillMaxWidth().padding(top = if (divider) 4.dp else 2.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (divider) {
            Box(Modifier.fillMaxWidth().height(1.dp).background(Theme[colors][stroke]))
        }
        Row(
            Modifier
                .fillMaxWidth()
                .padding(start = 4.dp)
                .semantics(mergeDescendants = true) {
                    heading()
                    contentDescription = if (count != null) "$label, $count" else label
                },
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                label.uppercase(),
                style = Theme[typography][eyebrow],
                color = Theme[colors][textTertiary],
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false),
            )
            if (count != null) {
                Text(
                    count.toString(),
                    style = Theme[typography][caption].copy(fontSize = 10.5.sp, fontWeight = FontWeight.SemiBold),
                    color = Theme[colors][textSecondary],
                    singleLine = true,
                    modifier = Modifier
                        .background(Theme[colors][surface3], CircleShape)
                        .padding(horizontal = 6.dp, vertical = 1.dp),
                )
            }
        }
    }
}

/** The sheet's title, matching SheetHeader's desktop scale, with a semantic live status pill. */
@Composable
private fun Header(status: String, live: Boolean) {
    val desktop = LocalDesktopLayout.current
    val headingStyle = Theme[typography][title]
    Column(
        Modifier
            .fillMaxWidth()
            .padding(start = 18.dp, end = 18.dp, top = if (desktop) 2.dp else 4.dp, bottom = if (desktop) 8.dp else 10.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(
            stringResource(Res.string.chat_processes_title),
            style = if (desktop) headingStyle.copy(fontSize = 17.sp, lineHeight = 23.sp, fontWeight = FontWeight.SemiBold) else headingStyle,
            color = Theme[colors][text],
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.semantics { heading() },
        )
        if (live) {
            Row(
                Modifier
                    .clip(CircleShape)
                    .background(Theme[colors][successSoft])
                    .padding(horizontal = 9.dp, vertical = 3.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    Modifier
                        .size(7.dp)
                        .background(Theme[colors][success], CircleShape),
                )
                Text(
                    status,
                    style = Theme[typography][label].copy(fontSize = 12.sp, fontWeight = FontWeight.SemiBold),
                    color = Theme[colors][success],
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        } else {
            Text(
                status,
                style = Theme[typography][bodySmall].copy(fontSize = 13.sp),
                color = Theme[colors][textTertiary],
            )
        }
    }
}

/**
 * A running process on a ringed card: a live dot, its command in mono with the program in the accent
 * color, structured uptime/pid/directory metadata, a red Stop pill, and a disclosure chevron. Tapping
 * expands its output underneath in a recessed terminal well.
 */
@Composable
private fun RunningCard(process: BackgroundProcess, expanded: Boolean, stopping: Boolean, onToggle: () -> Unit, onKill: () -> Unit) {
    val shape = RoundedCornerShape(Theme[radii][radiusLarge])
    val borderColor = if (expanded) Theme[colors][strokeStrong] else Theme[colors][stroke]
    Column(
        Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(Theme[colors][surface2])
            .border(1.dp, borderColor, shape),
    ) {
        Row(
            Modifier
                .fillMaxWidth()
                .handCursor()
                .clickable(role = Role.Button, onClickLabel = outputLabel(expanded), onClick = onToggle)
                .padding(start = 12.dp, end = 10.dp, top = 6.dp, bottom = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                Modifier
                    .size(14.dp)
                    .background(Theme[colors][successSoft], CircleShape)
                    .padding(3.5.dp)
                    .background(Theme[colors][success], CircleShape),
            )
            Column(Modifier.weight(1f).padding(vertical = 5.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                Command(process, maxLines = if (expanded) 6 else 2, color = Theme[colors][text])
                ProcessMetadata(process, running = true, failed = false)
            }
            StopButton(stopping, onKill)
            UnstyledIcon(
                if (expanded) Lucide.ChevronDown else Lucide.ChevronRight,
                contentDescription = null,
                tint = Theme[colors][if (expanded) textSecondary else textMuted],
                modifier = Modifier.size(14.dp),
            )
        }
        if (expanded) Output(process)
    }
}

/** Stop, a red pill in a full-height touch target; a spinner while it stops. */
@Composable
private fun StopButton(stopping: Boolean, onClick: () -> Unit) {
    val interaction = remember { MutableInteractionSource() }
    val tint = Theme[colors][danger]
    // Stays clickable while stopping so a tap on "Stopping" is swallowed here instead of toggling the card;
    // it does nothing then, and says so as disabled.
    Box(
        Modifier
            .sizeIn(minWidth = MinTouchTarget, minHeight = MinTouchTarget)
            .semantics { if (stopping) disabled() }
            .handCursor(!stopping)
            .clickable(interaction, indication = null, role = Role.Button) { if (!stopping) onClick() },
        contentAlignment = Alignment.Center,
    ) {
        Row(
            Modifier
                .heightIn(min = 32.dp)
                .clip(CircleShape)
                .background(Theme[colors][dangerSoft])
                .indication(interaction, rememberHoverIndication(tint))
                .padding(horizontal = 11.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (stopping) Spinner(Modifier.size(10.dp), color = tint)
            else UnstyledIcon(Lucide.Square, contentDescription = null, tint = tint, modifier = Modifier.size(10.dp))
            Text(
                stringResource(if (stopping) Res.string.chat_process_stopping else Res.string.chat_stop),
                style = Theme[typography][label].copy(fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold),
                color = tint,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.widthIn(max = 88.dp),
            )
        }
    }
}

/**
 * A process that ended on a subtle card: a semantic status disc (green check for exit 0, red cross for
 * non-zero, neutral square when stopped), its command and structured exit metadata, and a chevron that
 * expands its output seamlessly inside the same card.
 */
@Composable
private fun FinishedRow(process: BackgroundProcess, expanded: Boolean, onToggle: () -> Unit) {
    val failed = !process.stopped && process.exitCode != null && process.exitCode != 0
    val succeeded = !process.stopped && process.exitCode == 0
    // No exit code and not stopped: how it ended isn't known, so the disc claims neither success nor failure.
    val unknown = !process.stopped && process.exitCode == null
    val shape = RoundedCornerShape(Theme[radii][radiusLarge])
    val borderColor = if (expanded) Theme[colors][strokeStrong] else Theme[colors][stroke]
    Column(
        Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(Theme[colors][surface])
            .border(1.dp, borderColor, shape),
    ) {
        Row(
            Modifier
                .fillMaxWidth()
                .heightIn(min = 52.dp)
                .handCursor()
                .clickable(role = Role.Button, onClickLabel = outputLabel(expanded), onClick = onToggle)
                .padding(start = 12.dp, end = 10.dp, top = 8.dp, bottom = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                Modifier
                    .size(26.dp)
                    .background(
                        when {
                            failed -> Theme[colors][dangerSoft]
                            succeeded -> Theme[colors][successSoft]
                            else -> Theme[colors][surface3]
                        },
                        CircleShape,
                    ),
                contentAlignment = Alignment.Center,
            ) {
                if (unknown) {
                    Box(Modifier.size(6.dp).background(Theme[colors][textMuted], CircleShape))
                } else {
                    UnstyledIcon(
                        when {
                            process.stopped -> Lucide.Square
                            failed -> Lucide.X
                            else -> Lucide.Check
                        },
                        contentDescription = null,
                        tint = when {
                            failed -> Theme[colors][danger]
                            succeeded -> Theme[colors][success]
                            else -> Theme[colors][textSecondary]
                        },
                        modifier = Modifier.size(12.dp),
                    )
                }
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Command(process, maxLines = if (expanded) 6 else 1, color = Theme[colors][textSecondary])
                ProcessMetadata(process, running = false, failed = failed)
            }
            UnstyledIcon(
                if (expanded) Lucide.ChevronDown else Lucide.ChevronRight,
                contentDescription = null,
                tint = Theme[colors][if (expanded) textSecondary else textMuted],
                modifier = Modifier.size(14.dp),
            )
        }
        if (expanded) Output(process)
    }
}

/** Structured metadata row: semantic uptime/exit status, quiet monospace pid pill, and working directory. */
@Composable
private fun ProcessMetadata(process: BackgroundProcess, running: Boolean, failed: Boolean) {
    val statusText = when {
        running -> process.uptimeSeconds?.let { duration(it) } ?: stringResource(Res.string.chat_process_running)
        process.stopped -> stringResource(Res.string.chat_process_stopped)
        process.exitCode != null -> stringResource(Res.string.chat_process_exited, process.exitCode ?: 0)
        else -> stringResource(Res.string.chat_process_ended)
    }
    val pidText = process.pid?.let { stringResource(Res.string.chat_process_pid, it) }
    val cwdText = process.cwd?.takeIf { it.isNotBlank() }
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
        itemVerticalAlignment = Alignment.CenterVertically,
    ) {
        if (running) {
            Text(
                statusText,
                style = Theme[typography][code].copy(fontSize = 11.sp, fontWeight = FontWeight.SemiBold),
                color = Theme[colors][success],
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier
                    .background(Theme[colors][successSoft], RoundedCornerShape(Theme[radii][radiusSmall]))
                    .padding(horizontal = 6.dp, vertical = 1.dp),
            )
        } else {
            Text(
                statusText,
                style = Theme[typography][caption].copy(fontSize = 11.5.sp, fontWeight = if (failed) FontWeight.Medium else FontWeight.Normal),
                color = Theme[colors][if (failed) danger else textSecondary],
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (pidText != null) {
            Text(
                pidText,
                style = Theme[typography][code].copy(fontSize = 11.sp),
                color = Theme[colors][textTertiary],
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier
                    .background(Theme[colors][surface3], RoundedCornerShape(Theme[radii][radiusSmall]))
                    .padding(horizontal = 6.dp, vertical = 1.dp),
            )
        }
        if (cwdText != null) {
            Text(
                cwdText,
                style = Theme[typography][code].copy(fontSize = 11.sp),
                color = Theme[colors][textTertiary],
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/** The command in mono, its program (past any `NAME=value` prefixes) in the accent text color. */
@Composable
private fun Command(process: BackgroundProcess, maxLines: Int, color: Color) {
    val accent = Theme[colors][accentText]
    val command = process.command.trim()
    val program = PROGRAM.find(command)?.groups?.get(2)
    Text(
        buildAnnotatedString {
            if (command.isEmpty()) {
                append(process.id)
            } else if (program == null) {
                append(command)
            } else {
                append(command.substring(0, program.range.first))
                withStyle(SpanStyle(color = accent)) { append(program.value) }
                append(command.substring(program.range.last + 1))
            }
        },
        style = Theme[typography][code].copy(fontSize = 12.5.sp, lineHeight = 19.sp),
        color = color,
        maxLines = maxLines,
        overflow = TextOverflow.Ellipsis,
    )
}

/**
 * The last of the output, in a recessed well under a hairline with a compact terminal utility bar
 * and copy button; the newest line is brightest. Reverse scrolling starts at the bottom and stays
 * there as lines arrive, like a terminal.
 */
@Composable
private fun Output(process: BackgroundProcess) {
    val trimmed = remember(process.output) { process.output.trimEnd() }
    val lines = remember(trimmed) {
        trimmed.lines().takeLast(OUTPUT_LINES).takeUnless { it.singleOrNull()?.isEmpty() == true }
    }
    val line = Theme[colors][stroke]
    val dim = Theme[colors][textSecondary]
    val bright = Theme[colors][text]
    val desktop = LocalDesktopLayout.current
    val logText = remember(lines, bright, dim) {
        lines?.let {
            buildAnnotatedString {
                it.forEachIndexed { index, text ->
                    if (index > 0) append("\n")
                    withStyle(SpanStyle(color = if (index == it.lastIndex) bright else dim)) { append(text) }
                }
            }
        }
    }
    // On the desktop the log scrolls the usual way, with a bar, and keeps to the newest line as lines arrive
    // unless the user scrolled up to read; its text can be selected and copied.
    val scroll = rememberScrollState()
    if (isDesktop) LaunchedEffect(scroll) {
        var follow = true
        var lastMax = -1
        snapshotFlow { scroll.value to scroll.maxValue }.collect { (at, max) ->
            if (max != lastMax) {
                lastMax = max
                if (follow) scroll.scrollTo(max)
            } else {
                follow = at >= max - FOLLOW_SLACK_PX
            }
        }
    }
    Column(
        Modifier
            .fillMaxWidth()
            .background(Theme[colors][well])
            .drawBehind { drawLine(line, Offset(0f, 0f), Offset(size.width, 0f), 1.dp.toPx()) },
    ) {
        if (lines != null) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(
                        start = 12.dp,
                        end = if (desktop) 6.dp else 2.dp,
                        top = if (desktop) 4.dp else 0.dp,
                    ),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                UnstyledIcon(
                    Lucide.Terminal,
                    contentDescription = null,
                    tint = Theme[colors][textTertiary],
                    modifier = Modifier.size(12.dp),
                )
                Text(
                    process.id,
                    style = Theme[typography][code].copy(fontSize = 11.sp),
                    color = Theme[colors][textTertiary],
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                CopyButton(
                    text = trimmed,
                    modifier = if (desktop) Modifier else Modifier.size(MinTouchTarget),
                    label = stringResource(Res.string.chat_copy),
                )
            }
        }
        val log = @Composable {
            Text(
                logText ?: AnnotatedString(stringResource(Res.string.chat_process_no_output)),
                style = Theme[typography][code].copy(fontSize = 11.5.sp, lineHeight = 18.sp),
                color = dim,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 240.dp)
                    .verticalScroll(scroll, reverseScrolling = !isDesktop)
                    .padding(
                        start = 12.dp,
                        end = 12.dp,
                        top = when {
                            lines == null -> 10.dp
                            desktop -> 2.dp
                            else -> 0.dp
                        },
                        bottom = 10.dp,
                    ),
            )
        }
        if (isDesktop) ScrollbarBox(scroll) { SelectionContainer { log() } } else log()
    }
}

/** How near the end a scrolled log still counts as at it, so it goes on following. */
private const val FOLLOW_SLACK_PX = 4

/** A line of text across a chat sheet, for its empty, off and error states. */
@Composable
internal fun Note(text: String, error: Boolean = false) {
    Text(
        text,
        style = Theme[typography][body],
        color = if (error) Theme[colors][danger] else Theme[colors][textSecondary],
        modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 16.dp),
    )
}

/** "45s", "12m", "3h 5m". */
internal fun duration(seconds: Long): String = when {
    seconds < 60 -> "${seconds}s"
    seconds < 3600 -> "${seconds / 60}m"
    else -> "${seconds / 3600}h ${(seconds % 3600) / 60}m"
}

private const val OUTPUT_LINES = 40

@Composable
private fun outputLabel(expanded: Boolean): String =
    stringResource(if (expanded) Res.string.chat_process_hide_output else Res.string.chat_process_show_output)

/** Leading `NAME=value` assignments (group 1), then the program word (group 2). */
private val PROGRAM = Regex("""^((?:[A-Za-z_][A-Za-z0-9_]*=\S*\s+)*)(\S+)""")
