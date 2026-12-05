package dev.hermeskotlin.ui.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.composables.icons.lucide.ChevronRight
import com.composables.icons.lucide.Lucide
import com.composables.icons.lucide.MessageSquare
import com.composables.icons.lucide.MessageSquarePlus
import com.composables.icons.lucide.Pin
import com.composeunstyled.Text
import com.composeunstyled.UnstyledButton
import com.composeunstyled.UnstyledIcon
import com.composeunstyled.theme.Theme
import dev.hermeskotlin.core.sessions.SessionSummary
import dev.hermeskotlin.designsystem.accentSoft
import dev.hermeskotlin.designsystem.accentText
import dev.hermeskotlin.designsystem.body
import dev.hermeskotlin.designsystem.bodySmall
import dev.hermeskotlin.designsystem.code
import dev.hermeskotlin.designsystem.colors
import dev.hermeskotlin.designsystem.components.BottomSheet
import dev.hermeskotlin.designsystem.components.MinTouchTarget
import dev.hermeskotlin.designsystem.components.SectionLabel
import dev.hermeskotlin.designsystem.components.SheetHeader
import dev.hermeskotlin.designsystem.components.Spinner
import dev.hermeskotlin.designsystem.components.handCursor
import dev.hermeskotlin.designsystem.components.verticalScrollWithBar
import dev.hermeskotlin.designsystem.radii
import dev.hermeskotlin.designsystem.radiusLarge
import dev.hermeskotlin.designsystem.rememberHoverIndication
import dev.hermeskotlin.designsystem.stroke
import dev.hermeskotlin.designsystem.surface2
import dev.hermeskotlin.designsystem.text as textColor
import dev.hermeskotlin.designsystem.textMuted
import dev.hermeskotlin.designsystem.textSecondary
import dev.hermeskotlin.designsystem.textTertiary
import dev.hermeskotlin.designsystem.typography
import dev.hermeskotlin.ui.resources.*
import dev.hermeskotlin.ui.sessions.shortAge
import org.jetbrains.compose.resources.stringResource

/**
 * Where something shared from another app goes: into a chat that is already open, or into a new one. Nothing is
 * sent from here. The share lands in the chosen chat's composer, unsent, as it did in a new chat before, so it can
 * be looked over with the rest of the message first. [loading] covers the chat list still arriving.
 */
@Composable
fun ShareTargetSheet(
    visible: Boolean,
    chats: List<SessionSummary>,
    loading: Boolean,
    onPick: (SessionSummary) -> Unit,
    onNewChat: () -> Unit,
    onDismiss: () -> Unit,
    unreadIds: Set<String> = emptySet(),
) {
    // Partition before capping so older pinned chats stay visible ahead of recent ones.
    val (pinned, recent) = remember(chats) {
        val (allPinned, allRecent) = chats.partition { it.pinned }
        val shownPinned = allPinned.take(MAX_CHATS)
        shownPinned to allRecent.take((MAX_CHATS - shownPinned.size).coerceAtLeast(0))
    }

    BottomSheet(visible, onDismiss, onEscape = onDismiss) {
        SheetHeader(stringResource(Res.string.chat_share_title))
        NewChatAction(onClick = onNewChat)
        Column(
            Modifier
                .fillMaxWidth()
                .heightIn(max = MAX_SHEET_HEIGHT)
                .verticalScrollWithBar()
                .padding(bottom = 12.dp),
        ) {
            if (pinned.isNotEmpty()) {
                SectionLabel(
                    stringResource(Res.string.sessions_section_pinned),
                    Modifier.padding(start = 18.dp, end = 18.dp, top = 4.dp, bottom = 4.dp),
                )
                pinned.forEach { chat ->
                    ShareChatRow(chat, unread = chat.id in unreadIds, onClick = { onPick(chat) })
                }
            }
            if (recent.isNotEmpty()) {
                SectionLabel(
                    stringResource(Res.string.sessions_section_recent),
                    Modifier.padding(
                        start = 18.dp,
                        end = 18.dp,
                        top = if (pinned.isNotEmpty()) 12.dp else 4.dp,
                        bottom = 4.dp,
                    ),
                )
                recent.forEach { chat ->
                    ShareChatRow(chat, unread = chat.id in unreadIds, onClick = { onPick(chat) })
                }
            }
            if (loading && chats.isEmpty()) {
                Column(
                    Modifier.fillMaxWidth().padding(vertical = 24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) { Spinner() }
            }
        }
    }
}

/** Pinned above the scrollable list so starting a fresh chat stays one tap away. */
@Composable
private fun NewChatAction(onClick: () -> Unit) {
    val shape = RoundedCornerShape(Theme[radii][radiusLarge])
    val tint = Theme[colors][accentText]
    Box(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 2.dp, bottom = 10.dp)) {
        UnstyledButton(
            onClick = onClick,
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 52.dp)
                .clip(shape)
                .background(Theme[colors][surface2], shape)
                .border(1.dp, Theme[colors][stroke], shape)
                .handCursor(),
            indication = rememberHoverIndication(tint),
            contentAlignment = Alignment.CenterStart,
        ) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 9.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    Modifier
                        .size(32.dp)
                        .background(Theme[colors][accentSoft], RoundedCornerShape(10.dp)),
                    contentAlignment = Alignment.Center,
                ) {
                    UnstyledIcon(
                        Lucide.MessageSquarePlus,
                        contentDescription = null,
                        tint = tint,
                        modifier = Modifier.size(17.dp),
                    )
                }
                Text(
                    stringResource(Res.string.chat_new_chat),
                    style = Theme[typography][body].copy(fontWeight = FontWeight.SemiBold),
                    color = Theme[colors][textColor],
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                UnstyledIcon(
                    Lucide.ChevronRight,
                    contentDescription = null,
                    tint = Theme[colors][textMuted],
                    modifier = Modifier.size(16.dp),
                )
            }
        }
    }
}

/** An existing chat target: pin or chat icon, title, optional preview line, and compact recency age. */
@Composable
private fun ShareChatRow(chat: SessionSummary, unread: Boolean, onClick: () -> Unit) {
    val age = shortAge(chat.activityAt)
    val subtitle = if (!chat.title.isNullOrBlank()) {
        (chat.preview?.takeIf { it.isNotBlank() } ?: chat.snippet)
            ?.trim()
            ?.lineSequence()
            ?.firstOrNull()
            ?.trim()
            ?.takeIf { it.isNotBlank() && !it.equals(chat.displayTitle.trim(), ignoreCase = true) }
    } else {
        null
    }
    UnstyledButton(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth().heightIn(min = MinTouchTarget).handCursor(),
        indication = rememberHoverIndication(Theme[colors][textColor]),
        contentAlignment = Alignment.CenterStart,
    ) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 7.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                Modifier
                    .size(32.dp)
                    .background(Theme[colors][surface2], RoundedCornerShape(10.dp)),
                contentAlignment = Alignment.Center,
            ) {
                UnstyledIcon(
                    if (chat.pinned) Lucide.Pin else Lucide.MessageSquare,
                    contentDescription = null,
                    tint = Theme[colors][textSecondary],
                    modifier = Modifier.size(16.dp),
                )
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                Text(
                    chat.displayTitle,
                    style = Theme[typography][body].copy(
                        fontWeight = if (unread) FontWeight.SemiBold else FontWeight.Medium,
                    ),
                    color = Theme[colors][textColor],
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (subtitle != null) {
                    Text(
                        subtitle,
                        style = Theme[typography][bodySmall].copy(fontSize = 12.sp),
                        color = Theme[colors][textTertiary],
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            if (unread || age.isNotEmpty()) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (unread) {
                        val unreadLabel = stringResource(Res.string.sessions_status_new_reply)
                        Box(
                            Modifier
                                .size(6.dp)
                                .background(Theme[colors][accentText], CircleShape)
                                .clearAndSetSemantics { contentDescription = unreadLabel },
                        )
                    }
                    if (age.isNotEmpty()) {
                        Text(
                            age,
                            style = Theme[typography][code].copy(fontSize = 11.5.sp),
                            color = Theme[colors][textMuted],
                            maxLines = 1,
                        )
                    }
                }
            }
        }
    }
}

/** The chats on offer: the ones in use, not the whole history. */
private const val MAX_CHATS = 12

private val MAX_SHEET_HEIGHT = 380.dp
