package dev.hermeskotlin.ui.chat

import dev.hermeskotlin.designsystem.components.ScrollbarBox

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import com.composables.icons.lucide.ChevronDown
import com.composables.icons.lucide.ChevronRight
import com.composables.icons.lucide.FileDiff
import com.composables.icons.lucide.History
import com.composables.icons.lucide.Lucide
import com.composeunstyled.UnstyledIcon
import dev.hermeskotlin.designsystem.accentSoft
import dev.hermeskotlin.designsystem.accentText
import dev.hermeskotlin.designsystem.dangerSoft
import dev.hermeskotlin.designsystem.radiusLarge
import dev.hermeskotlin.designsystem.strokeStrong
import dev.hermeskotlin.designsystem.successSoft
import dev.hermeskotlin.designsystem.surface2
import dev.hermeskotlin.designsystem.surface3
import dev.hermeskotlin.designsystem.textTertiary
import dev.hermeskotlin.designsystem.well
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import dev.hermeskotlin.designsystem.components.verticalScrollWithBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.composeunstyled.Text
import com.composeunstyled.theme.Theme
import dev.hermeskotlin.core.chat.ChatSession
import dev.hermeskotlin.core.chat.Checkpoint
import dev.hermeskotlin.core.chat.CheckpointDiff
import dev.hermeskotlin.core.chat.Checkpoints
import dev.hermeskotlin.designsystem.body
import dev.hermeskotlin.designsystem.bodySmall
import dev.hermeskotlin.designsystem.code
import dev.hermeskotlin.designsystem.colors
import dev.hermeskotlin.designsystem.components.BottomSheet
import dev.hermeskotlin.designsystem.components.Button
import dev.hermeskotlin.designsystem.components.ButtonSize
import dev.hermeskotlin.designsystem.components.ButtonVariant
import dev.hermeskotlin.designsystem.components.Dialog
import dev.hermeskotlin.designsystem.components.SheetHeader
import dev.hermeskotlin.designsystem.components.Spinner
import dev.hermeskotlin.designsystem.danger
import dev.hermeskotlin.designsystem.radii
import dev.hermeskotlin.designsystem.stroke
import dev.hermeskotlin.designsystem.success
import dev.hermeskotlin.designsystem.text
import dev.hermeskotlin.designsystem.textSecondary
import dev.hermeskotlin.designsystem.typography
import dev.hermeskotlin.ui.components.messageTime
import dev.hermeskotlin.designsystem.components.HorizontalScrollbar
import dev.hermeskotlin.designsystem.components.handCursor
import dev.hermeskotlin.ui.CopyableOnDesktop
import dev.hermeskotlin.ui.isDesktop
import dev.hermeskotlin.ui.components.uses24HourClock
import kotlin.time.Clock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import dev.hermeskotlin.ui.resources.*
import org.jetbrains.compose.resources.pluralStringResource
import org.jetbrains.compose.resources.stringResource

data class CheckpointsState(
    /** Null until the first answer arrives. */
    val list: Checkpoints? = null,
    /** Offline, or a chat with nothing on the gateway yet. */
    val unavailable: Boolean = false,
    /** Why the gateway couldn't list them; empty when it gave no reason. */
    val error: String? = null,
    /** Each opened checkpoint's changes since; a key with a null value is still loading. */
    val diffs: Map<String, CheckpointDiff?> = emptyMap(),
    /** The checkpoint being restored right now. */
    val restoring: String? = null,
    /** How the last restore went. */
    val message: String? = null,
)

/**
 * The open chat's checkpoints: Hermes snapshots the chat's folder just before the agent changes files, and
 * any snapshot can be compared with the folder now, or restored (Desktop's and the terminal's `/rollback`).
 */
class CheckpointsController(private val scope: CoroutineScope) {

    private val _state = MutableStateFlow(CheckpointsState())
    val state: StateFlow<CheckpointsState> = _state.asStateFlow()

    private var loading: Job? = null

    /** The chat the sheet shows; answers that come back for another one, after a switch, are dropped. */
    private var shown: ChatSession? = null
    private var open = false

    /** Bumped whenever the folder or the chat may have changed, so a diff read before then is dropped. */
    private var folderVersion = 0

    fun load(chat: ChatSession?) {
        loading?.cancel()
        // Reopened on the same chat mid-restore: Restore stays off until that one ends.
        val restoring = _state.value.restoring.takeIf { chat != null && chat === shown }
        open = true
        shown = chat
        folderVersion++
        _state.value = CheckpointsState(restoring = restoring)
        loading = scope.launch {
            if (chat == null) return@launch _state.update { it.copy(unavailable = true) }
            read(chat).fold(
                onSuccess = { list -> _state.update { if (list == null) it.copy(unavailable = true) else it.copy(list = list) } },
                onFailure = { e -> _state.update { it.copy(error = e.message.orEmpty()) } },
            )
        }
    }

    fun close() {
        open = false
    }

    /** The open chat changed; while the sheet is up, it shows the new chat's checkpoints. */
    fun follow(chat: ChatSession?) {
        if (open && chat !== shown) load(chat)
    }

    /** Reads what changed since [checkpoint], once; a failed read is tried again on the next call. */
    fun loadDiff(chat: ChatSession?, checkpoint: Checkpoint) {
        if (chat == null || chat !== shown) return
        val known = _state.value.diffs
        if (checkpoint.hash in known && known[checkpoint.hash]?.error == null) return
        _state.update { it.copy(diffs = it.diffs + (checkpoint.hash to null)) }
        val asked = folderVersion
        scope.launch {
            val diff = chat.checkpointDiff(checkpoint)
            if (asked == folderVersion) _state.update { it.copy(diffs = it.diffs + (checkpoint.hash to diff)) }
        }
    }

    fun restore(chat: ChatSession?, checkpoint: Checkpoint) {
        if (chat == null || chat !== shown) return
        folderVersion++
        _state.update { it.copy(restoring = checkpoint.hash, message = null) }
        scope.launch {
            val outcome = chat.restoreCheckpoint(checkpoint)
            // The folder changed, so every diff read so far is stale; the gateway also snapshots it before restoring.
            val list = read(chat).getOrNull()
            if (chat === shown) {
                folderVersion++
                _state.update { it.copy(list = list ?: it.list, diffs = emptyMap(), restoring = null, message = outcome) }
            }
        }
    }

    private suspend fun read(chat: ChatSession): Result<Checkpoints?> = try {
        Result.success(chat.checkpoints())
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Result.failure(e)
    }
}

@Composable
fun CheckpointsSheet(
    visible: Boolean,
    controller: CheckpointsController,
    onLoad: () -> Unit,
    onDiff: (Checkpoint) -> Unit,
    onRestore: (Checkpoint) -> Unit,
    /** A reply is running; the gateway won't restore until it ends. */
    running: Boolean,
    onDismiss: () -> Unit,
) {
    LaunchedEffect(visible) { if (visible) onLoad() else controller.close() }
    CheckpointsSheetView(visible, controller.state.collectAsStateWithLifecycle().value, onDiff, onRestore, running, onDismiss)
}

/** The checkpoints sheet's layout, apart from its controller, so previews can draw it from sample data. */
@Composable
internal fun CheckpointsSheetView(
    visible: Boolean,
    state: CheckpointsState,
    onDiff: (Checkpoint) -> Unit,
    onRestore: (Checkpoint) -> Unit,
    running: Boolean,
    onDismiss: () -> Unit,
    initiallyExpanded: String? = null,
) {
    var expanded by remember { mutableStateOf(initiallyExpanded) }
    var confirm by remember { mutableStateOf<Checkpoint?>(null) }
    val use24Hour = uses24HourClock()
    BottomSheet(visible = visible, onDismiss = onDismiss) {
        val list = state.list
        SheetHeader(
            title = stringResource(Res.string.chat_checkpoints_title),
            subtitle = when {
                list == null || !list.enabled || list.checkpoints.isEmpty() -> stringResource(Res.string.chat_checkpoints_subtitle)
                else -> pluralStringResource(Res.plurals.chat_checkpoints_count, list.checkpoints.size, list.checkpoints.size)
            },
        )
        when {
            list == null && state.error != null ->
                Note(state.error.ifEmpty { stringResource(Res.string.chat_checkpoints_read_failed) }, error = true)
            list == null && state.unavailable ->
                Note(stringResource(Res.string.chat_available_after_first_reply))
            list == null -> Box(Modifier.fillMaxWidth().padding(32.dp), contentAlignment = Alignment.Center) { Spinner() }
            !list.enabled -> Note(stringResource(Res.string.chat_checkpoints_off))
            list.checkpoints.isEmpty() -> Note(stringResource(Res.string.chat_checkpoints_none))
            else -> ScrollbarBox { listState -> LazyColumn(
                Modifier.fillMaxWidth().heightIn(max = 560.dp),
                state = listState,
                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 4.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                items(list.checkpoints, key = { it.hash }) { checkpoint ->
                    CheckpointRow(
                        checkpoint,
                        time = checkpointTime(checkpoint, use24Hour),
                        expanded = expanded == checkpoint.hash,
                        diff = state.diffs[checkpoint.hash],
                        diffAsked = checkpoint.hash in state.diffs,
                        restoring = state.restoring == checkpoint.hash,
                        canRestore = state.restoring == null && !running,
                        onToggle = { expanded = if (expanded == checkpoint.hash) null else checkpoint.hash },
                        onDiff = { onDiff(checkpoint) },
                        onRestore = { confirm = checkpoint },
                    )
                }
            } }
        }
        if (running && list?.checkpoints?.isNotEmpty() == true) Note(stringResource(Res.string.chat_checkpoints_restore_waits))
        state.message?.let { Note(it) }
    }
    RestoreDialog(confirm, use24Hour, onDismiss = { confirm = null }, onConfirm = onRestore)
}

@Composable
private fun RestoreDialog(checkpoint: Checkpoint?, use24Hour: Boolean, onDismiss: () -> Unit, onConfirm: (Checkpoint) -> Unit) {
    // Kept while the dialog fades out, so its text doesn't lose the time.
    var shown by remember { mutableStateOf(checkpoint) }
    if (checkpoint != null) shown = checkpoint
    val target = shown ?: return
    Dialog(
        visible = checkpoint != null,
        onDismissRequest = onDismiss,
        title = stringResource(Res.string.chat_checkpoints_restore_title),
        message = stringResource(Res.string.chat_checkpoints_restore_message, checkpointTime(target, use24Hour)),
        actions = {
            Button(stringResource(Res.string.common_cancel), onClick = onDismiss, variant = ButtonVariant.Ghost, size = ButtonSize.Small)
            Button(stringResource(Res.string.chat_restore), onClick = { onDismiss(); onConfirm(target) }, variant = ButtonVariant.Danger, size = ButtonSize.Small)
        },
    )
}

@Composable
private fun CheckpointRow(
    checkpoint: Checkpoint,
    time: String,
    expanded: Boolean,
    diff: CheckpointDiff?,
    diffAsked: Boolean,
    restoring: Boolean,
    canRestore: Boolean,
    onToggle: () -> Unit,
    onDiff: () -> Unit,
    onRestore: () -> Unit,
) {
    // Also asks again once a restore or reopening the sheet drops the changes read so far.
    LaunchedEffect(expanded, diffAsked) { if (expanded) onDiff() }
    val shape = RoundedCornerShape(Theme[radii][radiusLarge])
    Column(
        Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(Theme[colors][surface2])
            .border(1.dp, Theme[colors][if (expanded) strokeStrong else stroke], shape),
    ) {
        Row(
            Modifier
                .fillMaxWidth()
                .handCursor()
                .clickable(role = Role.Button, onClickLabel = stringResource(if (expanded) Res.string.chat_checkpoints_hide_changes else Res.string.chat_checkpoints_show_changes), onClick = onToggle)
                .padding(start = 10.dp, end = 8.dp, top = 10.dp, bottom = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                Modifier
                    .size(24.dp)
                    .background(Theme[colors][if (expanded) accentSoft else surface3], CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                UnstyledIcon(
                    Lucide.History,
                    contentDescription = null,
                    tint = Theme[colors][if (expanded) accentText else textTertiary],
                    modifier = Modifier.size(13.dp),
                )
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(
                    checkpoint.message.ifBlank { stringResource(Res.string.chat_checkpoint) },
                    style = Theme[typography][body].copy(fontSize = 14.5.sp, lineHeight = 20.sp, fontWeight = FontWeight.Medium),
                    color = Theme[colors][text],
                    maxLines = if (expanded) 4 else 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    "$time · ${checkpoint.shortHash}",
                    style = Theme[typography][code].copy(fontSize = 11.5.sp),
                    color = Theme[colors][textTertiary],
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            UnstyledIcon(
                if (expanded) Lucide.ChevronDown else Lucide.ChevronRight,
                contentDescription = null,
                tint = Theme[colors][if (expanded) accentText else textTertiary],
                modifier = Modifier.size(14.dp),
            )
            Button(
                stringResource(Res.string.chat_restore),
                onClick = onRestore,
                variant = ButtonVariant.Secondary,
                size = ButtonSize.Small,
                loading = restoring,
                enabled = canRestore,
            )
        }
        if (expanded) {
            when {
                !diffAsked || diff == null -> Well { Box(Modifier.fillMaxWidth().padding(12.dp), contentAlignment = Alignment.Center) { Spinner() } }
                diff.error != null -> Well {
                    CopyableOnDesktop { Text(diff.error.orEmpty(), style = Theme[typography][bodySmall], color = Theme[colors][danger], modifier = Modifier.padding(14.dp)) }
                }
                diff.unchanged -> Well {
                    Text(
                        stringResource(Res.string.chat_checkpoints_unchanged),
                        style = Theme[typography][bodySmall],
                        color = Theme[colors][textSecondary],
                        modifier = Modifier.padding(14.dp),
                    )
                }
                else -> Well { DiffText(diff) }
            }
        }
    }
}

/** A recessed well under a hairline across the card's foot, as a process's output sits. */
@Composable
private fun Well(content: @Composable () -> Unit) {
    val line = Theme[colors][stroke]
    Box(
        Modifier
            .fillMaxWidth()
            .background(Theme[colors][well])
            .drawBehind { drawLine(line, Offset(0f, 0f), Offset(size.width, 0f), 1.dp.toPx()) },
    ) { content() }
}

/**
 * A compact summary header for [CheckpointDiff.stat], followed by the unified diff with full-width
 * tinted lines for additions, removals, and hunk headers. Long lines scroll sideways.
 */
@Composable
private fun DiffText(diff: CheckpointDiff) {
    val added = Theme[colors][success]
    val addedBg = Theme[colors][successSoft]
    val removed = Theme[colors][danger]
    val removedBg = Theme[colors][dangerSoft]
    val hunk = Theme[colors][accentText]
    val hunkBg = Theme[colors][accentSoft]
    val header = Theme[colors][textTertiary]
    val plain = Theme[colors][textSecondary]
    val style = Theme[typography][code].copy(fontSize = 11.5.sp, lineHeight = 18.sp)
    val parsedStat = remember(diff.stat) { parseDiffStat(diff.stat) }
    val lines = remember(diff.diff) {
        if (diff.diff.isBlank()) {
            emptyList()
        } else {
            val raw = stripAnsiEscapes(diff.diff).trimEnd().lines().take(DIFF_LINES)
            val kinds = classifyDiffLines(raw)
            raw.zip(kinds) { line, kind -> trimDiffLine(line) to kind }
        }
    }
    Column(Modifier.fillMaxWidth()) {
        if (diff.stat.isNotBlank()) {
            DiffStatBar(rawStat = diff.stat, parsed = parsedStat)
        }
        if (lines.isNotEmpty()) {
            val sideways = rememberScrollState()
            // On the desktop the diff can be selected and copied, and a bar along its foot scrolls the long lines.
            BoxWithConstraints(Modifier.fillMaxWidth()) {
                val minLineWidth = maxWidth
                CopyableOnDesktop {
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .heightIn(max = 320.dp)
                            .verticalScrollWithBar()
                            .horizontalScroll(sideways)
                            .padding(vertical = 8.dp),
                    ) {
                        Column(Modifier.widthIn(min = minLineWidth).width(IntrinsicSize.Max)) {
                            lines.forEach { (line, kind) ->
                                val color = when (kind) {
                                    DiffLineKind.Added -> added
                                    DiffLineKind.Removed -> removed
                                    DiffLineKind.Hunk -> hunk
                                    DiffLineKind.FileHeader -> header
                                    DiffLineKind.Context -> plain
                                }
                                val bg = when (kind) {
                                    DiffLineKind.Added -> addedBg
                                    DiffLineKind.Removed -> removedBg
                                    DiffLineKind.Hunk -> hunkBg
                                    DiffLineKind.FileHeader, DiffLineKind.Context -> Color.Transparent
                                }
                                val verticalPad = if (kind == DiffLineKind.Hunk) 2.dp else 0.dp
                                Text(
                                    line,
                                    style = if (kind == DiffLineKind.Hunk) style.copy(fontWeight = FontWeight.Medium) else style,
                                    color = color,
                                    singleLine = true,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .background(bg)
                                        .padding(horizontal = 12.dp, vertical = verticalPad),
                                )
                            }
                        }
                    }
                }
                if (isDesktop) Box(Modifier.matchParentSize()) { HorizontalScrollbar(sideways, Modifier.align(Alignment.BottomStart).fillMaxWidth()) }
            }
        }
    }
}

/** Pinned stat strip above the diff: changed file names and compact +N / -M pills, falling back to raw stat text. */
@Composable
private fun DiffStatBar(rawStat: String, parsed: DiffStat?) {
    val line = Theme[colors][stroke]
    Row(
        Modifier
            .fillMaxWidth()
            .background(Theme[colors][surface2].copy(alpha = 0.55f))
            .drawBehind { drawLine(line, Offset(0f, size.height), Offset(size.width, size.height), 1.dp.toPx()) }
            .padding(horizontal = 12.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        UnstyledIcon(Lucide.FileDiff, contentDescription = null, tint = Theme[colors][textTertiary], modifier = Modifier.size(14.dp))
        if (parsed != null) {
            Row(
                Modifier.weight(1f),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    parsed.files.first(),
                    style = Theme[typography][code].copy(fontSize = 11.5.sp, fontWeight = FontWeight.Medium),
                    color = Theme[colors][text],
                    maxLines = 1,
                    overflow = TextOverflow.MiddleEllipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                if (parsed.extraFiles > 0) {
                    Text(
                        "+${parsed.extraFiles}",
                        style = Theme[typography][code].copy(fontSize = 11.sp, fontWeight = FontWeight.Medium),
                        color = Theme[colors][textTertiary],
                        maxLines = 1,
                    )
                }
            }
            if (parsed.insertions > 0) {
                DiffCountPill("+${parsed.insertions}", Theme[colors][success], Theme[colors][successSoft])
            }
            if (parsed.deletions > 0) {
                DiffCountPill("-${parsed.deletions}", Theme[colors][danger], Theme[colors][dangerSoft])
            }
        } else {
            Text(
                rawStat.trim(),
                style = Theme[typography][code].copy(fontSize = 11.5.sp),
                color = Theme[colors][textSecondary],
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
        }
    }
}

@Composable
private fun DiffCountPill(text: String, tint: Color, container: Color) {
    Text(
        text,
        style = Theme[typography][code].copy(fontSize = 11.sp, fontWeight = FontWeight.SemiBold),
        color = tint,
        maxLines = 1,
        modifier = Modifier
            .background(container, CircleShape)
            .padding(horizontal = 7.dp, vertical = 1.dp),
    )
}

internal data class DiffStat(
    val files: List<String>,
    val insertions: Int,
    val deletions: Int,
    val fileCount: Int = files.size,
) {
    val extraFiles: Int get() = (fileCount - 1).coerceAtLeast(0)
}

internal enum class DiffLineKind { Added, Removed, Hunk, FileHeader, Context }

internal fun classifyDiffLine(line: String, inHunk: Boolean = false): DiffLineKind = when {
    line.startsWith("diff --git ") -> DiffLineKind.FileHeader
    !inHunk && isFileHeaderLine(line) -> DiffLineKind.FileHeader
    line.startsWith("@@") -> DiffLineKind.Hunk
    line.startsWith("+") -> DiffLineKind.Added
    line.startsWith("-") -> DiffLineKind.Removed
    else -> DiffLineKind.Context
}

internal fun classifyDiffLines(lines: List<String>): List<DiffLineKind> {
    var inHunk = false
    return List(lines.size) { index ->
        val line = lines[index]
        when {
            line.startsWith("diff --git ") -> {
                inHunk = false
                DiffLineKind.FileHeader
            }
            inHunk && isNextFileHeaderStart(lines, index) -> {
                inHunk = false
                DiffLineKind.FileHeader
            }
            !inHunk && isFileHeaderLine(line) -> DiffLineKind.FileHeader
            line.startsWith("@@") -> {
                inHunk = true
                DiffLineKind.Hunk
            }
            line.startsWith("+") -> DiffLineKind.Added
            line.startsWith("-") -> DiffLineKind.Removed
            else -> DiffLineKind.Context
        }
    }
}

private fun isFileHeaderLine(line: String): Boolean =
    line.startsWith("+++ ") ||
        line.startsWith("--- ") ||
        line.startsWith("index ") ||
        line.startsWith("new file mode ") ||
        line.startsWith("deleted file mode ") ||
        line.startsWith("old mode ") ||
        line.startsWith("new mode ") ||
        line.startsWith("similarity index ") ||
        line.startsWith("rename from ") ||
        line.startsWith("rename to ") ||
        line.startsWith("Binary files ")

private fun isNextFileHeaderStart(lines: List<String>, index: Int): Boolean =
    lines[index].startsWith("--- ") &&
        lines.getOrNull(index + 1)?.startsWith("+++ ") == true &&
        lines.getOrNull(index + 2)?.startsWith("@@") == true

internal fun trimDiffLine(line: String): String =
    if (line.length <= DIFF_LINE_MAX_CHARS) line else line.take(DIFF_LINE_MAX_CHARS) + "…"

internal fun parseDiffStat(stat: String): DiffStat? {
    val lines = stat.lines().map { it.trim() }.filter { it.isNotEmpty() }
    if (lines.isEmpty()) return null
    val summary = lines.last()
    val summaryFiles = STAT_FILES_RE.find(summary)?.groupValues?.get(1)?.toIntOrNull() ?: return null
    val insertions = STAT_INSERTIONS_RE.find(summary)?.groupValues?.get(1)?.toIntOrNull() ?: 0
    val deletions = STAT_DELETIONS_RE.find(summary)?.groupValues?.get(1)?.toIntOrNull() ?: 0
    val files = lines.dropLast(1).mapNotNull { line ->
        val sep = line.lastIndexOf(" | ")
        if (sep > 0) line.substring(0, sep).trim().takeIf { it.isNotEmpty() } else null
    }
    if (files.isEmpty()) return null
    return DiffStat(
        files = files,
        insertions = insertions,
        deletions = deletions,
        fileCount = maxOf(summaryFiles, files.size),
    )
}

private val STAT_FILES_RE = Regex("""(\d+)\s+files?\s+changed""")
private val STAT_INSERTIONS_RE = Regex("""(\d+)\s+insertions?\(\+\)""")
private val STAT_DELETIONS_RE = Regex("""(\d+)\s+deletions?\(-\)""")

/** When [checkpoint] was taken, in the phone's time zone and as a message's time reads; its hash without a time. */
internal fun checkpointTime(checkpoint: Checkpoint, use24Hour: Boolean, nowMillis: Long = Clock.System.now().toEpochMilliseconds()): String =
    messageTime(checkpoint.epochSeconds, use24Hour, nowMillis).ifEmpty { checkpoint.timestamp.ifBlank { checkpoint.shortHash } }

/** The gateway sends at most 4000 characters of diff; this many lines keeps the sheet light on a phone. */
private const val DIFF_LINES = 400
/** Caps any single line so horizontal intrinsic measurement stays well within Compose's Constraints limit. */
internal const val DIFF_LINE_MAX_CHARS = 2_000
