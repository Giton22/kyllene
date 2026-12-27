package dev.hermeskotlin.ui.bots

import dev.hermeskotlin.designsystem.components.handCursor

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import dev.hermeskotlin.designsystem.components.VerticalScrollbar
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.composables.icons.lucide.CalendarClock
import com.composables.icons.lucide.ChevronDown
import com.composables.icons.lucide.ChevronRight
import com.composables.icons.lucide.Copy
import com.composables.icons.lucide.Eye
import com.composables.icons.lucide.EyeOff
import com.composables.icons.lucide.History
import com.composables.icons.lucide.Lucide
import com.composables.icons.lucide.MessageSquarePlus
import com.composables.icons.lucide.MessagesSquare
import com.composables.icons.lucide.Pencil
import com.composables.icons.lucide.Pin
import com.composables.icons.lucide.PinOff
import com.composables.icons.lucide.Plus
import com.composables.icons.lucide.RefreshCw
import com.composables.icons.lucide.RotateCcw
import com.composables.icons.lucide.Trash2
import com.composables.icons.lucide.TriangleAlert
import com.composables.icons.lucide.X
import com.composeunstyled.Text
import com.composeunstyled.UnstyledIcon
import com.composeunstyled.theme.Theme
import dev.hermeskotlin.designsystem.rememberHoverIndication
import dev.hermeskotlin.core.bots.Bot
import dev.hermeskotlin.core.bots.BotTrouble
import dev.hermeskotlin.core.bots.rosterPreview
import dev.hermeskotlin.core.bots.showsPicture
import dev.hermeskotlin.core.chat.Waiting
import dev.hermeskotlin.core.cron.CronJob
import dev.hermeskotlin.core.rooms.DesktopRoom
import dev.hermeskotlin.core.rooms.Room
import dev.hermeskotlin.core.rooms.RoomMember
import dev.hermeskotlin.designsystem.accent
import dev.hermeskotlin.designsystem.accentSoft
import dev.hermeskotlin.designsystem.accentText
import dev.hermeskotlin.designsystem.body
import dev.hermeskotlin.designsystem.bodySmall
import dev.hermeskotlin.designsystem.caption
import dev.hermeskotlin.designsystem.code
import dev.hermeskotlin.designsystem.colors
import dev.hermeskotlin.designsystem.components.Button
import dev.hermeskotlin.designsystem.components.ButtonSize
import dev.hermeskotlin.designsystem.components.ButtonVariant
import dev.hermeskotlin.designsystem.components.Dialog
import dev.hermeskotlin.designsystem.components.DropdownMenu
import dev.hermeskotlin.designsystem.components.IconButton
import dev.hermeskotlin.designsystem.components.MenuAction
import dev.hermeskotlin.designsystem.components.MinTouchTarget
import dev.hermeskotlin.designsystem.components.Spinner
import dev.hermeskotlin.designsystem.eyebrow
import dev.hermeskotlin.designsystem.radii
import dev.hermeskotlin.designsystem.radiusLarge
import dev.hermeskotlin.designsystem.radiusMedium
import dev.hermeskotlin.designsystem.stroke
import dev.hermeskotlin.designsystem.surface
import dev.hermeskotlin.designsystem.text
import dev.hermeskotlin.designsystem.textMuted
import dev.hermeskotlin.designsystem.textSecondary
import dev.hermeskotlin.designsystem.textTertiary
import dev.hermeskotlin.designsystem.typography
import dev.hermeskotlin.designsystem.warning
import dev.hermeskotlin.ui.components.relativeTime
import dev.hermeskotlin.ui.rooms.RoomAsk
import dev.hermeskotlin.ui.rooms.RoomAskDialogs
import dev.hermeskotlin.ui.rooms.RoomFaces
import dev.hermeskotlin.ui.rooms.RoomMenuActions
import dev.hermeskotlin.ui.rooms.roomMembers
import dev.hermeskotlin.ui.rooms.rowSubtitle
import dev.hermeskotlin.ui.isDesktop
import dev.hermeskotlin.ui.inbox.Words
import dev.hermeskotlin.ui.inbox.text
import dev.hermeskotlin.ui.inbox.wordsThen
import dev.hermeskotlin.ui.resources.*
import org.jetbrains.compose.resources.pluralStringResource
import org.jetbrains.compose.resources.stringResource
import dev.hermeskotlin.ui.sessions.ListNotice
import dev.hermeskotlin.ui.sessions.RowContextMenu
import dev.hermeskotlin.ui.sessions.RowMenuItem
import dev.hermeskotlin.ui.sessions.onSecondaryPress
import dev.hermeskotlin.ui.sessions.ListSpinner
import dev.hermeskotlin.ui.sessions.MessageBanner
import dev.hermeskotlin.ui.sessions.LocalFooterInset

/** What a roster card's long-press menu can ask for. */
interface BotActions {
    fun open(bot: Bot)
    fun setPinned(bot: Bot, pinned: Boolean)
    fun setHidden(bot: Bot, hidden: Boolean)

    /** Archive the bot's chat and begin an empty one. */
    fun startFresh(bot: Bot)

    /** The bot's newest conversation that isn't its Bot Chat (a routine run, a side thread). */
    fun openRecent(bot: Bot)
    fun browse(bot: Bot)

    /** A throwaway chat with the bot, apart from its permanent one. */
    fun newChat(bot: Bot)

    fun create()
    fun edit(bot: Bot)
    fun duplicate(bot: Bot)

    /** Delete the bot's profile for good; asked about first. */
    fun delete(bot: Bot)

    /** Ask the gateway again whether the bot can work, e.g. after fixing its keys elsewhere. */
    fun checkAgain(bot: Bot)

    /** The bot's scheduled routines. */
    fun routines(bot: Bot)
}

/**
 * The Bots side of the sidebar: what needs the user first, as cards, then a card per bot with its face,
 * name and what it's up to, then the rooms. Tapping a bot opens its one permanent chat;
 * a long press offers the rest.
 */
@Composable
fun BotsRoster(
    state: BotsUiState,
    avatars: Map<String, ByteArray>,
    /** The stored session open in the chat pane; its bot's card is highlighted. */
    selectedId: String?,
    /** The open chat has a turn running, so its bot is thinking. */
    selectedRunning: Boolean,
    /** Bots whose chat has a turn running on the gateway (whether or not it is the open chat), by profile name. */
    runningBots: Set<String> = emptySet(),
    nowSeconds: Double,
    actions: BotActions,
    onRetry: () -> Unit,
    onDismissNotice: () -> Unit,
    onDismissRoutine: ((NeedsYou.Routine) -> Unit)? = null,
    /** Drawn above everything else in the list, scrolling with it: the sidebar's page buttons when it has no switch. */
    top: (@Composable () -> Unit)? = null,
    /** Bots that can't work until something is fixed, by profile. */
    troubles: Map<String, BotTrouble> = emptyMap(),
    /** Each bot's routine whose last run went wrong, by profile. */
    failingRoutines: Map<String, CronJob> = emptyMap(),
    /** The bots needing the user, most pressing first. */
    needsYou: List<NeedsYou> = emptyList(),
    /** The gateway's hosted rooms; the section is drawn only when the gateway hosts them. */
    rooms: List<Room> = emptyList(),
    /** Whether this gateway hosts rooms at all (`groups.capabilities`). */
    roomsAvailable: Boolean = false,
    /** The rooms with lines the user hasn't seen, by id. */
    unreadRooms: Set<String> = emptySet(),
    /** Opens a room's conversation. */
    onOpenRoom: (Room) -> Unit = {},
    /** Opens a Desktop room's mirrored copy; it stays read-only here. */
    onOpenDesktopRoom: (DesktopRoom) -> Unit = {},
    /** Starts a new room: name it and pick its bots. */
    onNewRoom: () -> Unit = {},
    onRenameRoom: (Room, String) -> Unit = { _, _ -> },
    onDeleteRoom: (Room) -> Unit = {},
    /** Why a room's rename or delete didn't work. */
    roomsNotice: Words? = null,
    onDismissRoomsNotice: () -> Unit = {},
) {
    val heldUp = remember(needsYou) { needsYou.filterIsInstance<NeedsYou.Answer>().associate { it.bot.name to it.waiting } }
    var roomAsk by remember { mutableStateOf<RoomAsk?>(null) }
    RoomAskDialogs(roomAsk, onDismiss = { roomAsk = null }, onRename = onRenameRoom, onDelete = onDeleteRoom)
    var hiddenOpen by remember { mutableStateOf(false) }
    var startOver by remember { mutableStateOf<Bot?>(null) }
    var deleting by remember { mutableStateOf<Bot?>(null) }
    // Two bots that read the same get their @handles, like Desktop's roster.
    val sameName = remember(state.all) { state.all.groupBy { it.label.lowercase() }.filterValues { it.size > 1 }.keys }
    // A room's members are drawn with the same faces as their bots' cards.
    val roomFaces = remember(state.all, avatars) { BotFaces(state.all, avatars) }
    val desktopRooms = state.desktopRooms
    val card: @Composable (Bot, Boolean, Modifier) -> Unit = { bot, hidden, modifier ->
        val chat = bot.canonicalSession
        val selected = selectedId != null && chat != null && (selectedId == chat.id || selectedId == chat.openId)
        BotCard(
            bot = bot,
            picture = avatars[bot.name]?.takeIf { showsPicture(bot, it) },
            selected = selected,
            unread = bot.name in state.unread,
            thinking = (selected && selectedRunning) || bot.name in runningBots,
            working = bot.isWorking(nowSeconds),
            opening = state.opening == bot.name,
            hidden = hidden,
            showHandle = bot.label.lowercase() in sameName,
            trouble = troubles[bot.name],
            failingRoutine = failingRoutines[bot.name],
            waiting = heldUp[bot.name],
            actions = actions,
            onStartOver = { startOver = bot },
            onDelete = { deleting = bot },
            modifier = modifier,
        )
    }
    Box(Modifier.fillMaxSize()) {
        fun LazyListScope.botRows(bots: List<Bot>, prefix: String, hidden: Boolean) {
            items(bots, key = { "$prefix:${it.name}" }) { bot ->
                card(bot, hidden, Modifier.fillMaxWidth().padding(bottom = 3.dp))
            }
        }
        val list = rememberLazyListState()
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            state = list,
            // Room to scroll the last cards out from under the floating footer.
            contentPadding = PaddingValues(start = 14.dp, end = 14.dp, top = 4.dp, bottom = LocalFooterInset.current),
        ) {
            if (top != null) item(key = "top") { top() }
            // Row keys carry a ':', which no profile name has, so a bot named like a key can't collide.
            items(needsYou, key = { "needs:${it.bot.name}" }) { item ->
                NeedsYouCard(
                    item,
                    picture = avatars[item.bot.name]?.takeIf { showsPicture(item.bot, it) },
                    // A failing routine is mended on its page; anything else in the bot's chat.
                    onClick = { if (item is NeedsYou.Routine) actions.routines(item.bot) else actions.open(item.bot) },
                    onDismiss = if (item is NeedsYou.Routine && item.job.routineFailureOccurrence != null) {
                        onDismissRoutine?.let { dismiss -> { dismiss(item) } }
                    } else null,
                    modifier = Modifier.padding(bottom = 8.dp),
                )
            }
            item(key = "label") {
                SectionHeader(stringResource(Res.string.bots_section), top = if (needsYou.isEmpty()) 0.dp else 10.dp) {
                    IconButton(Lucide.Plus, contentDescription = stringResource(Res.string.bots_new_bot), onClick = actions::create, tint = Theme[colors][textTertiary])
                }
            }
            when {
                state.loading && state.all.isEmpty() -> item(key = "loading") { ListSpinner() }
                state.unsupported -> item(key = "unsupported") {
                    ListNotice(stringResource(Res.string.bots_unsupported))
                }
                state.error != null && state.all.isEmpty() -> item(key = "error") {
                    ListNotice(
                        wordsThen(Res.string.bots_load_failed, state.error).text(),
                        action = stringResource(Res.string.bots_try_again),
                        onAction = onRetry,
                    )
                }
                state.all.isEmpty() -> item(key = "empty") { ListNotice(stringResource(Res.string.bots_none)) }
                state.bots.isEmpty() -> item(key = "all-hidden") {
                    ListNotice(stringResource(Res.string.bots_all_hidden), action = stringResource(Res.string.bots_show_hidden)) { hiddenOpen = true }
                }
            }
            botRows(state.bots, "bots", hidden = false)
            if (state.hidden.isNotEmpty()) {
                item(key = "hidden-label") {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .heightIn(min = MinTouchTarget)
                            .clip(RoundedCornerShape(Theme[radii][radiusMedium]))
                            .handCursor()
                            .clickable(
                                onClickLabel = stringResource(if (hiddenOpen) Res.string.bots_collapse_hidden else Res.string.bots_show_hidden),
                            ) { hiddenOpen = !hiddenOpen }
                            .padding(horizontal = 6.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        UnstyledIcon(
                            if (hiddenOpen) Lucide.ChevronDown else Lucide.ChevronRight,
                            contentDescription = null,
                            tint = Theme[colors][textTertiary],
                            modifier = Modifier.size(14.dp),
                        )
                        Text(stringResource(Res.string.bots_hidden_count, state.hidden.size), style = Theme[typography][caption], color = Theme[colors][textTertiary])
                    }
                }
                if (hiddenOpen) botRows(state.hidden, "hidden", hidden = true)
            }
            // Hosted rooms when the gateway runs them, and Desktop's own read-only copies beside them.
            if (roomsAvailable || desktopRooms.isNotEmpty()) {
                item(key = "rooms-label") {
                    SectionHeader(stringResource(Res.string.rooms_section), top = 10.dp) {
                        // Only a gateway that hosts rooms can make one; Desktop's are made on Desktop.
                        if (roomsAvailable) IconButton(Lucide.Plus, contentDescription = stringResource(Res.string.rooms_new_room), onClick = onNewRoom, tint = Theme[colors][textTertiary])
                    }
                }
                if (roomsAvailable) {
                    roomsNotice?.let { message ->
                        item(key = "rooms-notice") { MessageBanner(message.text(), onDismiss = onDismissRoomsNotice, modifier = Modifier.padding(vertical = 4.dp)) }
                    }
                    if (rooms.isEmpty()) {
                        // With Desktop rooms below, the page does have rooms to show; only say "none" when there are none.
                        if (desktopRooms.isEmpty()) item(key = "rooms-empty") { ListNotice(stringResource(Res.string.rooms_none, 2, 6)) }
                    } else {
                        items(rooms, key = { "room:${it.roomId}" }) { room ->
                            RoomRow(
                                room,
                                roomFaces,
                                unread = room.roomId in unreadRooms,
                                onClick = { onOpenRoom(room) },
                                onRename = { roomAsk = RoomAsk.Rename(room) },
                                onDelete = { roomAsk = RoomAsk.Delete(room) },
                            )
                        }
                    }
                }
                if (desktopRooms.isNotEmpty()) {
                    item(key = "desktop-rooms-label") { SectionHeader(stringResource(Res.string.rooms_desktop_status), top = 10.dp) {} }
                    items(desktopRooms, key = { "desktop-room:${it.key}" }) { room ->
                        DesktopRoomRow(room, roomFaces, onClick = { onOpenDesktopRoom(room) })
                    }
                }
            }
        }
        VerticalScrollbar(list, Modifier.align(Alignment.TopEnd).fillMaxHeight().padding(top = 2.dp, bottom = LocalFooterInset.current, end = 1.dp))
        state.notice?.let { message ->
            MessageBanner(message.text(), onDismiss = onDismissNotice, modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = LocalFooterInset.current - 8.dp))
        }
    }
    StartOverDialog(startOver, onDismiss = { startOver = null }, onConfirm = actions::startFresh)
    DeleteBotDialog(deleting, onDismiss = { deleting = null }, onConfirm = actions::delete)
}

/** A section's small capitals, with its action (a +) at the other end. */
@Composable
private fun SectionHeader(title: String, top: Dp, action: @Composable () -> Unit) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = MinTouchTarget).padding(start = 6.dp, top = top),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            title.uppercase(),
            style = Theme[typography][eyebrow],
            color = Theme[colors][textTertiary],
            modifier = Modifier.weight(1f).semantics {
                heading()
                contentDescription = title
            },
        )
        action()
    }
}

@Composable
private fun DeleteBotDialog(bot: Bot?, onDismiss: () -> Unit, onConfirm: (Bot) -> Unit) {
    var shown by remember { mutableStateOf(bot) }
    if (bot != null) shown = bot
    val b = shown ?: return
    Dialog(
        visible = bot != null,
        onDismissRequest = onDismiss,
        title = stringResource(Res.string.bots_delete_title, b.label),
        message = stringResource(Res.string.bots_delete_detail, b.name),
        actions = {
            Button(stringResource(Res.string.common_cancel), onClick = onDismiss, variant = ButtonVariant.Ghost, size = ButtonSize.Small)
            Button(stringResource(Res.string.bots_delete), onClick = { onDismiss(); onConfirm(b) }, variant = ButtonVariant.Danger, size = ButtonSize.Small)
        },
    )
}

/** How a bot stands, for its row's indicator and second line. */
private enum class BotTone { Active, Attention, Idle }

/** A bot's face, name, status and latest activity in one compact row. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun BotCard(
    bot: Bot,
    picture: ByteArray?,
    selected: Boolean,
    unread: Boolean,
    thinking: Boolean,
    working: Boolean,
    opening: Boolean,
    hidden: Boolean,
    showHandle: Boolean,
    trouble: BotTrouble?,
    failingRoutine: CronJob?,
    /** Its chat is held up on the user. */
    waiting: Waiting?,
    actions: BotActions,
    onStartOver: () -> Unit,
    onDelete: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val shape = RoundedCornerShape(Theme[radii][radiusLarge])
    val haptics = LocalHapticFeedback.current
    var menuOpen by remember { mutableStateOf(false) }
    val pinned = bot.meta.pinned
    // Only a conversation that isn't the Bot Chat is worth opening as "recent".
    val recent = bot.lastSession?.id?.takeIf { it != bot.canonicalSession?.id && it != bot.canonicalSession?.openId }
    val tone = when {
        waiting != null || trouble != null || failingRoutine != null -> BotTone.Attention
        working || thinking -> BotTone.Active
        else -> BotTone.Idle
    }
    val preview = bot.rosterPreview()
    val (line, italic) = when {
        // Held up on the user beats everything: nothing moves until they answer.
        waiting != null -> waiting.label to false
        trouble != null -> trouble.problem.hint to false
        failingRoutine != null -> stringResource(Res.string.bots_routine_failed, failingRoutine.displayName) to false
        thinking -> stringResource(Res.string.bots_thinking) to false
        working -> stringResource(Res.string.bots_working) to false
        preview?.fromBot != null -> "${preview.fromBot}: ${preview.text}" to true
        preview != null -> preview.text to false
        else -> (bot.description?.takeIf { it.isNotBlank() } ?: stringResource(Res.string.bots_say_hello)) to false
    }
    var contextMenuOpen by remember { mutableStateOf(false) }
    // Said here, where the language is known: the menu's own lambda isn't composed.
    val checkAgain = stringResource(Res.string.common_check_again)
    val pinLabel = stringResource(if (pinned) Res.string.bots_unpin else Res.string.bots_pin)
    val hideLabel = stringResource(if (hidden) Res.string.bots_unhide else Res.string.bots_hide)
    val openRecent = stringResource(Res.string.bots_open_recent)
    val browse = stringResource(Res.string.bots_browse)
    val newChat = stringResource(Res.string.bots_new_chat_with, bot.label)
    val routines = stringResource(Res.string.bots_routines)
    val startFresh = stringResource(Res.string.bots_start_fresh)
    val edit = stringResource(Res.string.bots_edit)
    val duplicate = stringResource(Res.string.bots_duplicate)
    val delete = stringResource(Res.string.bots_delete)
    val menuItems = {
        listOfNotNull(
            RowMenuItem(checkAgain, Lucide.RefreshCw) { actions.checkAgain(bot) }.takeIf { trouble != null },
            RowMenuItem(pinLabel, if (pinned) Lucide.PinOff else Lucide.Pin) { actions.setPinned(bot, !pinned) },
            RowMenuItem(hideLabel, if (hidden) Lucide.Eye else Lucide.EyeOff) { actions.setHidden(bot, !hidden) },
            RowMenuItem(openRecent, Lucide.History) { actions.openRecent(bot) }.takeIf { recent != null },
            RowMenuItem(browse, Lucide.MessagesSquare) { actions.browse(bot) },
            RowMenuItem(newChat, Lucide.MessageSquarePlus) { actions.newChat(bot) },
            RowMenuItem(routines, Lucide.CalendarClock) { actions.routines(bot) },
            RowMenuItem(startFresh, Lucide.RotateCcw, run = onStartOver).takeIf { bot.canonicalSession != null },
            RowMenuItem(edit, Lucide.Pencil) { actions.edit(bot) },
            RowMenuItem(duplicate, Lucide.Copy) { actions.duplicate(bot) },
            // The gateway keeps its primary profile.
            RowMenuItem(delete, Lucide.Trash2, destructive = true, run = onDelete).takeIf { bot.name != Bot.DEFAULT },
        )
    }
    DropdownMenu(
        expanded = menuOpen,
        onExpandedChange = { menuOpen = it },
        modifier = modifier,
        items = { menuItems().forEach { item -> MenuAction(item.label, item.icon, { menuOpen = false; item.run() }) } },
    ) {
        // A desktop's way to the same actions: a right-click, with the menu at the pointer.
        RowContextMenu(contextMenuOpen, onDismiss = { contextMenuOpen = false }, items = menuItems)
        val warningColor = Theme[colors][warning]
        Row(
            Modifier
                .fillMaxWidth()
                .heightIn(min = MinTouchTarget)
                .clip(shape)
                .background(if (selected) Theme[colors][accentSoft] else Color.Transparent)
                .drawBehind {
                    if (selected && tone == BotTone.Attention) {
                        val edge = 3.dp.toPx()
                        val start = if (layoutDirection == LayoutDirection.Ltr) 0f else size.width - edge
                        drawRect(warningColor, topLeft = Offset(start, 0f), size = Size(edge, size.height))
                    }
                }
                // Lit as under the pointer while its right-click menu is open, so it's clear which bot that is.
                .then(if (contextMenuOpen) Modifier.background(Theme[colors][text].copy(alpha = 0.08f)) else Modifier)
                .handCursor()
                .combinedClickable(
                    onClick = { actions.open(bot) },
                    onClickLabel = stringResource(Res.string.bots_open_chat_of, bot.label),
                    onLongClick = {
                        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                        menuOpen = true
                    },
                    onLongClickLabel = stringResource(Res.string.bots_actions_of, bot.label),
                    interactionSource = null,
                    indication = rememberHoverIndication(Theme[colors][text]),
                )
                .then(if (isDesktop) Modifier.onSecondaryPress { contextMenuOpen = true } else Modifier)
                .semantics { this.selected = selected }
                .alpha(if (hidden) 0.6f else 1f)
                .padding(horizontal = 8.dp, vertical = 7.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            BotAvatar(bot, picture, size = 32.dp)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(5.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (pinned) UnstyledIcon(Lucide.Pin, contentDescription = stringResource(Res.string.bots_pinned), tint = Theme[colors][textTertiary], modifier = Modifier.size(12.dp))
                    Text(
                        bot.label,
                        style = Theme[typography][body].copy(fontSize = 15.sp, fontWeight = if (unread) FontWeight.Bold else FontWeight.SemiBold),
                        color = Theme[colors][text],
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                }
                if (showHandle) {
                    Text("@${bot.name}", style = Theme[typography][code].copy(fontSize = 11.5.sp), color = Theme[colors][textTertiary], maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                Text(
                    line,
                    style = Theme[typography][bodySmall].copy(fontSize = 12.5.sp, lineHeight = 17.sp, fontStyle = if (italic) FontStyle.Italic else FontStyle.Normal),
                    color = when (tone) {
                        BotTone.Attention -> Theme[colors][textSecondary]
                        BotTone.Active -> Theme[colors][accentText]
                        BotTone.Idle -> Theme[colors][textTertiary]
                    },
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (opening) Spinner(Modifier.size(14.dp)) else BotStatus(tone, unread)
        }
    }
}

/** A warning when the bot needs help, or a dot for its activity and unread state. */
@Composable
private fun BotStatus(tone: BotTone, unread: Boolean) {
    val unreadLabel = stringResource(Res.string.bots_unread)
    if (tone == BotTone.Attention) {
        Box(Modifier.semantics { if (unread) contentDescription = unreadLabel }) {
            UnstyledIcon(
                Lucide.TriangleAlert,
                contentDescription = stringResource(Res.string.bots_needs_attention),
                tint = Theme[colors][warning],
                modifier = Modifier.size(14.dp),
            )
        }
        return
    }
    val (dot, ring) = when {
        tone == BotTone.Active -> Theme[colors][accent] to Theme[colors][accentSoft]
        unread -> Theme[colors][accent] to Color.Transparent
        else -> Theme[colors][textMuted].copy(alpha = 0.5f) to Color.Transparent
    }
    Box(
        Modifier
            .size(14.dp)
            .background(ring, CircleShape)
            .clearAndSetSemantics { if (unread) contentDescription = unreadLabel },
        contentAlignment = Alignment.Center,
    ) {
        Box(Modifier.size(8.dp).background(dot, CircleShape))
    }
}

/** A shortcut to the bot's chat or to the routine that needs attention. */
@Composable
private fun NeedsYouCard(
    item: NeedsYou,
    picture: ByteArray?,
    onClick: () -> Unit,
    onDismiss: (() -> Unit)?,
    modifier: Modifier = Modifier,
) {
    val shape = RoundedCornerShape(Theme[radii][radiusMedium])
    Row(
        modifier
            .fillMaxWidth()
            .heightIn(min = MinTouchTarget)
            .clip(shape)
            .handCursor()
            .clickable(
                onClickLabel = stringResource(
                    if (item is NeedsYou.Routine) Res.string.bots_open_routines_of else Res.string.bots_open_chat_of,
                    item.bot.label,
                ),
                onClick = onClick,
            )
            .padding(horizontal = 10.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(9.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box {
            BotAvatar(item.bot, picture, size = 30.dp)
            Box(
                Modifier.align(Alignment.BottomEnd).size(14.dp).background(Theme[colors][surface], CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                UnstyledIcon(Lucide.TriangleAlert, contentDescription = null, tint = Theme[colors][warning], modifier = Modifier.size(11.dp))
            }
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
            Text(
                stringResource(Res.string.bots_needs_you, item.bot.label),
                style = Theme[typography][body].copy(fontSize = 14.sp, fontWeight = FontWeight.SemiBold),
                color = Theme[colors][text],
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Text(item.reason.text(), style = Theme[typography][bodySmall].copy(fontSize = 12.5.sp), color = Theme[colors][textSecondary], maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        UnstyledIcon(Lucide.ChevronRight, contentDescription = null, tint = Theme[colors][textTertiary], modifier = Modifier.size(16.dp))
        if (onDismiss != null) {
            IconButton(Lucide.X, contentDescription = stringResource(Res.string.bots_dismiss_routine_failure), onClick = onDismiss)
        }
    }
}

/** Asks before starting [bot]'s chat over; shown while [bot] is set. */
@Composable
internal fun StartOverDialog(bot: Bot?, onDismiss: () -> Unit, onConfirm: (Bot) -> Unit) {
    var shown by remember { mutableStateOf(bot) }
    if (bot != null) shown = bot
    val b = shown ?: return
    Dialog(
        visible = bot != null,
        onDismissRequest = onDismiss,
        title = stringResource(Res.string.bots_start_fresh_title, b.label),
        message = stringResource(Res.string.bots_start_fresh_detail, b.label),
        actions = {
            Button(stringResource(Res.string.common_cancel), onClick = onDismiss, variant = ButtonVariant.Ghost, size = ButtonSize.Small)
            Button(stringResource(Res.string.bots_start_fresh), onClick = { onDismiss(); onConfirm(b) }, variant = ButtonVariant.Primary, size = ButtonSize.Small)
        },
    )
}

/**
 * One hosted room: its members' faces, its name, who's in it, and when it last moved. A long press
 * opens its actions, as a bot's card does.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun RoomRow(room: Room, faces: BotFaces, unread: Boolean, onClick: () -> Unit, onRename: () -> Unit, onDelete: () -> Unit) {
    val haptics = LocalHapticFeedback.current
    var menuOpen by remember { mutableStateOf(false) }
    var contextMenuOpen by remember { mutableStateOf(false) }
    DropdownMenu(
        expanded = menuOpen,
        onExpandedChange = { menuOpen = it },
        items = {
            RoomMenuActions(
                onRename = { menuOpen = false; onRename() },
                onDelete = { menuOpen = false; onDelete() },
            )
        },
    ) {
        RoomRowContent(
            room,
            faces,
            unread,
            Modifier.handCursor().combinedClickable(
                onClick = onClick,
                onClickLabel = stringResource(Res.string.rooms_open_named, room.name),
                onLongClick = {
                    haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                    menuOpen = true
                },
                onLongClickLabel = stringResource(Res.string.bots_actions_of, room.name),
                interactionSource = null,
                indication = rememberHoverIndication(Theme[colors][text]),
            ).then(if (isDesktop) Modifier.onSecondaryPress { contextMenuOpen = true } else Modifier),
        )
        // A desktop's way to the same actions: a right-click, with the menu at the pointer.
        val rename = stringResource(Res.string.rooms_rename)
        val deleteRoom = stringResource(Res.string.rooms_delete_room)
        RowContextMenu(contextMenuOpen, onDismiss = { contextMenuOpen = false }) {
            listOf(
                RowMenuItem(rename, Lucide.Pencil, run = onRename),
                RowMenuItem(deleteRoom, Lucide.Trash2, destructive = true, run = onDelete),
            )
        }
    }
}

@Composable
private fun RoomRowContent(room: Room, faces: BotFaces, unread: Boolean, clicks: Modifier) {
    // New lines since the user last looked: bold and a dot, as a bot's card shows them.
    val subtitle = if (room.members.isEmpty()) stringResource(Res.string.rooms_no_members) else roomSubtitle(room)
    RoomRowLayout(room.members, room.name, subtitle, room.updatedAt, faces, marked = unread, clicks = clicks)
}

/** A room's ringed card, hosted or Desktop's: faces, the name (bold with a dot when [marked]), a subtitle and its time. */
@Composable
private fun RoomRowLayout(
    members: List<RoomMember>,
    name: String,
    subtitle: String,
    updatedAt: Double?,
    faces: BotFaces,
    marked: Boolean,
    clicks: Modifier,
) {
    val shape = RoundedCornerShape(Theme[radii][radiusLarge])
    Row(
        Modifier
            .fillMaxWidth()
            .padding(bottom = 6.dp)
            .heightIn(min = MinTouchTarget)
            .clip(shape)
            .background(Theme[colors][surface])
            .border(1.dp, Theme[colors][stroke], shape)
            .then(clicks)
            .padding(horizontal = 14.dp, vertical = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RoomFaces(members, faces, size = 28.dp, max = 3, ring = Theme[colors][surface])
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    name,
                    style = Theme[typography][body].copy(fontSize = 14.5.sp, fontWeight = if (marked) FontWeight.SemiBold else FontWeight.Medium),
                    color = Theme[colors][text],
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                if (marked) Box(Modifier.size(7.dp).background(Theme[colors][accent], CircleShape))
            }
            Text(
                subtitle,
                style = Theme[typography][bodySmall].copy(fontSize = 12.5.sp),
                color = Theme[colors][textTertiary],
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        val last = relativeTime(updatedAt)
        if (last.isNotBlank()) {
            Text(last, style = Theme[typography][code].copy(fontSize = 11.5.sp), color = Theme[colors][textMuted], maxLines = 1)
        }
    }
}

/** "Ops, Scribe, Cadence": the faces show how many, the names say who. */
private fun roomSubtitle(room: Room): String = room.members.joinToString(", ") { it.label }

/**
 * One Desktop room: the mirror's copy, read-only — no room menu, since the room belongs to Desktop and
 * continuing happens there. Its newest line is the second line, and a dot marks one whose newest member
 * line asks for the user (`@user`), Desktop's own needs-you rule.
 */
@Composable
private fun DesktopRoomRow(room: DesktopRoom, faces: BotFaces, onClick: () -> Unit) {
    val members = remember(room.members) { room.roomMembers() }
    val subtitle = remember(room, faces) { room.rowSubtitle(faces) }
    RoomRowLayout(
        members,
        room.name,
        subtitle.text(),
        // The mirror's times are epoch millis; rows read seconds like every other row.
        room.updatedAt?.div(1000.0),
        faces,
        marked = room.needsYou,
        clicks = Modifier.handCursor().clickable(onClickLabel = stringResource(Res.string.rooms_open_named, room.name)) { onClick() },
    )
}
