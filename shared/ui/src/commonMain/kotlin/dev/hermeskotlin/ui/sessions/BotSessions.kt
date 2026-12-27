package dev.hermeskotlin.ui.sessions

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.composables.icons.lucide.Bot
import com.composables.icons.lucide.Lucide
import com.composables.icons.lucide.MessageSquare
import com.composables.icons.lucide.Pin
import com.composables.icons.lucide.History
import com.composeunstyled.Text
import com.composeunstyled.UnstyledIcon
import com.composeunstyled.theme.Theme
import dev.hermeskotlin.core.bots.Bot
import dev.hermeskotlin.core.bots.BotSession
import dev.hermeskotlin.core.network.ApiResult
import dev.hermeskotlin.core.sessions.*
import dev.hermeskotlin.designsystem.*
import dev.hermeskotlin.designsystem.components.VerticalScrollbar
import dev.hermeskotlin.designsystem.components.Button
import dev.hermeskotlin.designsystem.components.SegmentedControl
import dev.hermeskotlin.designsystem.components.handCursor
import dev.hermeskotlin.ui.inbox.Words
import dev.hermeskotlin.ui.inbox.text
import dev.hermeskotlin.ui.resources.*
import org.jetbrains.compose.resources.stringResource

internal enum class BotSessionFilter { All, Chats, Background }

// A resumed session can have the current client's source even when it began as a job.
private val SessionSummary.origin: String
    get() = (createdSource?.takeIf { it.isNotBlank() } ?: source).orEmpty().trim().lowercase()

private val SessionSummary.category: BotSessionFilter
    get() = when (origin) {
        in MACHINE_SOURCES -> BotSessionFilter.Background
        "", "unknown" -> BotSessionFilter.All
        else -> BotSessionFilter.Chats
    }

internal fun List<SessionSummary>.botSessions(canonical: BotSession?, filter: BotSessionFilter) = filter { row ->
    canonical?.isChat(row.id) != true && row.lineageIds.orEmpty().none { canonical?.isChat(it) == true } &&
        (filter == BotSessionFilter.All || filter == row.category)
}

@Composable
private fun sourceLabel(row: SessionSummary): String = when (val source = row.origin) {
    "cron" -> stringResource(Res.string.sessions_nav_scheduled)
    "subagent" -> stringResource(Res.string.bots_subagent)
    "oneshot" -> stringResource(Res.string.bots_oneshot)
    "tool" -> stringResource(Res.string.bots_tool)
    "acp", "cli", "tui" -> source.uppercase()
    "", "unknown" -> stringResource(Res.string.common_unknown)
    in LOCAL_SOURCES -> if (source == "kanban") "Kanban" else stringResource(Res.string.app_chat_fallback_title)
    else -> source.replaceFirstChar { it.uppercase() }
}

@Composable
internal fun BotSessions(
    bot: Bot,
    selectedId: String?,
    notice: Words?,
    load: suspend (Int) -> ApiResult<SessionPage>,
    onBack: () -> Unit,
    onOpenBot: () -> Unit,
    onOpen: (String, String) -> Unit,
    onExpired: () -> Unit,
    opening: Boolean = false,
) {
    var filter by rememberSaveable { mutableStateOf(BotSessionFilter.Chats) }
    val canonical = bot.canonicalSession
    var rows by remember(canonical?.id) { mutableStateOf(emptyList<SessionSummary>()) }
    var offset by remember(canonical?.id) { mutableIntStateOf(0) }
    var loading by remember(canonical?.id) { mutableStateOf(true) }
    var more by remember(canonical?.id) { mutableStateOf(false) }
    var failed by remember(canonical?.id) { mutableStateOf(false) }
    LaunchedEffect(loading, canonical?.id) {
        if (!loading) return@LaunchedEffect
        failed = false
        when (val result = load(offset)) {
            is ApiResult.Success -> {
                val page = result.value
                // Pins can be appended outside the requested window and repeated on later pages.
                rows = (rows + page.sessions).distinctBy { it.id }.sortedByDescending { it.activityAt }
                offset += page.limit.takeIf { it > 0 } ?: SessionsApi.PAGE_SIZE
                more = page.sessions.isNotEmpty() && offset < page.total
            }
            ApiResult.SessionExpired -> onExpired()
            else -> failed = true
        }
        loading = false
    }
    val shown = remember(rows, canonical, filter) { rows.botSessions(canonical, filter) }
    Column(Modifier.fillMaxSize()) {
        SubpageHeader(bot.label, onBack, compact = true) {
            Text(stringResource(Res.string.sessions_badge), color = Theme[colors][textSecondary],
                style = Theme[typography][bodySmall], modifier = Modifier.padding(end = 8.dp))
        }
        val labels = listOf(
            stringResource(Res.string.sessions_filter_all),
            stringResource(Res.string.sessions_mode_chats),
            stringResource(Res.string.bots_background),
        )
        SegmentedControl(
            options = BotSessionFilter.entries, selected = filter, onSelect = { filter = it },
            optionLabel = { labels[it.ordinal] }, modifier = Modifier.padding(horizontal = 12.dp),
        )
        ExplorerRow(
            Lucide.Pin, stringResource(Res.string.bots_canonical), if (opening) stringResource(Res.string.sessions_loading) else bot.label,
            shortAge(canonical?.activityAt), canonical?.isChat(selectedId) == true, !opening, onOpenBot,
        )
        notice?.let { ExplorerNote(it.text()) }
        key(filter) {
            val list = rememberLazyListState()
            val bottom = LocalFooterInset.current
            Box(Modifier.fillMaxSize()) {
                LazyColumn(Modifier.fillMaxWidth(), state = list, contentPadding = PaddingValues(bottom = bottom)) {
                    items(shown, key = { it.id }) { row ->
                        val title = row.title?.takeIf { it.isNotBlank() } ?: row.preview?.lineSequence()?.firstOrNull { it.isNotBlank() }
                            ?: stringResource(Res.string.app_untitled_session)
                        val icon = when (row.category) {
                            BotSessionFilter.Background -> Lucide.Bot
                            BotSessionFilter.Chats -> Lucide.MessageSquare
                            BotSessionFilter.All -> Lucide.History
                        }
                        val label = sourceLabel(row)
                        val detail = if (row.archived) label + " · " + stringResource(Res.string.sessions_archived) else label
                        ExplorerRow(icon, title, detail, shortAge(row.activityAt), selectedId != null && row.isChat(selectedId), !opening) {
                            onOpen(row.id, title)
                        }
                    }
                    item {
                        when {
                            loading -> ExplorerNote(stringResource(Res.string.sessions_loading))
                            failed -> ExplorerNote(stringResource(Res.string.sessions_load_failed))
                            shown.isEmpty() && !more -> ExplorerNote(stringResource(Res.string.bots_no_sessions))
                        }
                        if (!loading && (failed || more)) {
                            Button(
                                stringResource(if (failed) Res.string.rooms_retry else Res.string.bots_more),
                                onClick = { loading = true }, modifier = Modifier.padding(12.dp).fillMaxWidth(),
                            )
                        }
                    }
                }
                VerticalScrollbar(list, Modifier.align(Alignment.TopEnd).fillMaxHeight().padding(bottom = bottom))
            }
        }
    }
}

@Composable
private fun ExplorerNote(message: String) {
    Text(message, color = Theme[colors][textSecondary], modifier = Modifier.padding(16.dp))
}

@Composable
private fun ExplorerRow(icon: ImageVector, title: String, detail: String, age: String, active: Boolean, enabled: Boolean, open: () -> Unit) {
    val accentColor = Theme[colors][accent]
    val secondary = Theme[colors][textSecondary]
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 2.dp).clip(RoundedCornerShape(12.dp))
            .then(if (active) Modifier.background(accentColor.copy(alpha = 0.12f)) else Modifier)
            .semantics { selected = active }.handCursor().clickable(enabled = enabled, onClick = open).padding(12.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        UnstyledIcon(icon, contentDescription = null, tint = if (active || icon == Lucide.Pin) accentColor else secondary, modifier = Modifier.size(18.dp))
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(title, style = Theme[typography][body].copy(fontSize = 15.sp, fontWeight = FontWeight.SemiBold),
                color = Theme[colors][text], maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(detail, style = Theme[typography][body].copy(fontSize = 12.sp), color = secondary,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Text(age, style = Theme[typography][body].copy(fontSize = 12.sp), color = secondary)
    }
}
