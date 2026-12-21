package dev.hermeskotlin.ui.rooms

import dev.hermeskotlin.designsystem.components.ScrollbarBox

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.selection.LocalTextSelectionColors
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.ui.semantics.isTraversalGroup
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.traversalIndex
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.runtime.key
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.withFrameNanos
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.Stable
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import dev.hermeskotlin.ui.chat.ComposerKey
import dev.hermeskotlin.ui.chat.ContinueLists
import dev.hermeskotlin.designsystem.components.commitComposingOnEnter
import dev.hermeskotlin.ui.chat.composerKey
import dev.hermeskotlin.ui.chat.isPickKey
import dev.hermeskotlin.ui.chat.moveHighlight
import dev.hermeskotlin.ui.chat.suggestionStep
import dev.hermeskotlin.core.bots.Bot
import dev.hermeskotlin.core.bots.mentionQuery
import dev.hermeskotlin.core.rooms.mentionable
import dev.hermeskotlin.core.rooms.mentionsEveryone
import dev.hermeskotlin.core.rooms.roomRecipients
import dev.hermeskotlin.core.rooms.RoomMember
import dev.hermeskotlin.core.rooms.RoomCommand
import dev.hermeskotlin.core.rooms.RoomTurn
import dev.hermeskotlin.core.chat.compactCount
import dev.hermeskotlin.core.slash.SlashSuggestion
import dev.hermeskotlin.designsystem.components.verticalScrollWithBar
import dev.hermeskotlin.ui.chat.SlashSuggestions
import dev.hermeskotlin.ui.chat.usd
import dev.hermeskotlin.ui.inbox.Words
import dev.hermeskotlin.ui.inbox.text
import dev.hermeskotlin.ui.inbox.words
import dev.hermeskotlin.ui.resources.*
import org.jetbrains.compose.resources.getString
import org.jetbrains.compose.resources.stringResource
import dev.hermeskotlin.ui.chat.MentionChoice
import dev.hermeskotlin.ui.chat.MentionSuggestions
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.text.input.placeCursorAtEnd
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.unit.sp
import com.composables.icons.lucide.AtSign
import com.composables.icons.lucide.Ellipsis
import dev.hermeskotlin.designsystem.stroke
import com.composables.icons.lucide.Lucide
import com.composables.icons.lucide.X
import com.composeunstyled.Text
import com.composeunstyled.TextInput
import com.composeunstyled.UnstyledTextField
import com.composeunstyled.theme.Theme
import androidx.compose.foundation.text.input.TextFieldState
import dev.hermeskotlin.core.chat.OutgoingAttachment
import dev.hermeskotlin.core.chat.ShownAttachment
import dev.hermeskotlin.core.chat.AttachmentKind
import dev.hermeskotlin.core.rooms.RoomAttachment
import dev.hermeskotlin.ui.chat.rememberAttachmentPicker
import dev.hermeskotlin.ui.chat.AttachSheet
import dev.hermeskotlin.ui.chat.ComposerTray
import dev.hermeskotlin.ui.chat.SentAttachments
import dev.hermeskotlin.ui.LocalFocusHeld
import dev.hermeskotlin.ui.Shortcut
import dev.hermeskotlin.ui.ShortcutHandler
import dev.hermeskotlin.ui.isDesktop
import com.composables.icons.lucide.Paperclip
import dev.hermeskotlin.core.chat.linkFileUris
import dev.hermeskotlin.core.gateway.GatewayUrl
import dev.hermeskotlin.core.media.GatewayFile
import dev.hermeskotlin.core.media.MediaApi
import dev.hermeskotlin.core.rooms.Room
import dev.hermeskotlin.core.rooms.RoomLine
import dev.hermeskotlin.core.rooms.RoomNote
import dev.hermeskotlin.core.rooms.RoomPendingAction
import dev.hermeskotlin.designsystem.accent
import dev.hermeskotlin.designsystem.background
import dev.hermeskotlin.designsystem.body
import dev.hermeskotlin.designsystem.bodySmall
import dev.hermeskotlin.designsystem.caption
import dev.hermeskotlin.designsystem.colors
import dev.hermeskotlin.designsystem.components.Button
import dev.hermeskotlin.designsystem.components.ButtonSize
import dev.hermeskotlin.designsystem.components.ButtonVariant
import dev.hermeskotlin.designsystem.components.CopyButton
import dev.hermeskotlin.designsystem.components.DropdownMenu
import dev.hermeskotlin.designsystem.components.MarkdownText
import dev.hermeskotlin.designsystem.components.LocalFileLinks
import dev.hermeskotlin.designsystem.components.Spinner
import dev.hermeskotlin.designsystem.components.Surface
import dev.hermeskotlin.designsystem.radii
import dev.hermeskotlin.designsystem.radiusLarge
import dev.hermeskotlin.designsystem.radiusMedium
import dev.hermeskotlin.designsystem.onUserBubble
import dev.hermeskotlin.designsystem.strokeStrong
import dev.hermeskotlin.designsystem.surface
import dev.hermeskotlin.designsystem.text
import dev.hermeskotlin.designsystem.textSecondary
import dev.hermeskotlin.designsystem.textTertiary
import dev.hermeskotlin.designsystem.typography
import dev.hermeskotlin.designsystem.userBubble
import dev.hermeskotlin.designsystem.userBubbleStroke
import dev.hermeskotlin.designsystem.warning
import dev.hermeskotlin.ui.bots.BotFaces
import dev.hermeskotlin.ui.bots.LocalBotFaces
import dev.hermeskotlin.ui.chat.BarButton
import dev.hermeskotlin.ui.chat.MessageTimeLabel
import dev.hermeskotlin.ui.chat.FileLoad
import dev.hermeskotlin.ui.chat.FileDownload
import dev.hermeskotlin.ui.chat.fileDownload
import dev.hermeskotlin.ui.chat.fileLoad
import dev.hermeskotlin.ui.chat.SendButton
import dev.hermeskotlin.ui.chat.BarStatus
import dev.hermeskotlin.ui.chat.SendIcon
import dev.hermeskotlin.ui.chat.StatusTone
import dev.hermeskotlin.ui.chat.TopBar
import dev.hermeskotlin.ui.sessions.ListNotice
import dev.hermeskotlin.ui.sessions.ListSpinner
import dev.hermeskotlin.ui.sessions.MessageBanner
import org.koin.compose.viewmodel.koinViewModel

/**
 * One hosted room, open, laid out like a chat: the chat's top bar with the members' faces, the
 * transcript from the gateway's log with each bot in its own color and face, and the chat's composer.
 * The room keeps running on the gateway with nobody watching.
 */
@Composable
fun RoomScreen(
    viewModel: RoomsViewModel = koinViewModel(),
    onOpenSidebar: () -> Unit,
    onBack: () -> Unit,
    onOpenFile: (String?, GatewayFile) -> Unit = { _, _ -> },
    /** `/model @member` was sent: opens the model picker of that member's bot. */
    onPickModel: (RoomMember) -> Unit = {},
    /** Off while a page covers the room (Settings, the bot editor, a plugin), so its keys don't type in it unseen. */
    keysEnabled: Boolean = true,
) {
    val open by viewModel.opened.collectAsStateWithLifecycle()
    val room = open ?: return
    RoomView(room, viewModel, LocalBotFaces.current, onOpenSidebar = onOpenSidebar, onBack = onBack, onOpenFile = onOpenFile,
        onPickModel = onPickModel, keysEnabled = keysEnabled)
}

/** What an open room can ask for; [RoomsViewModel] does it all, previews nothing. */
interface RoomActions {
    /** What the user is typing to the room. */
    val composer: TextFieldState
    fun addAttachments(picked: List<OutgoingAttachment>, draftKey: Int) {}
    fun removeAttachment(id: String) {}
    fun attachmentError(message: Words, draftKey: Int) {}
    fun send()
    fun stop()
    fun loadEarlier()
    fun approve(action: RoomPendingAction, choice: String)
    fun retry(action: RoomPendingAction)
    fun renameRoom(room: Room, name: String)
    fun deleteRoom(room: Room)
    fun dismissRoomNotice()
    /** The model picker `/model` asked for is up: [OpenRoom.pickModelFor] goes back to null. */
    fun modelPickerShown() {}
    fun closeStatus() {}
}

/** An open room's layout, apart from the view model, so previews can draw it from sample data. */
@Composable
internal fun RoomView(
    room: OpenRoom,
    viewModel: RoomActions,
    faces: BotFaces,
    onOpenSidebar: () -> Unit,
    onBack: () -> Unit,
    onOpenFile: (String?, GatewayFile) -> Unit = { _, _ -> },
    onPickModel: (RoomMember) -> Unit = {},
    keysEnabled: Boolean = true,
) {
    var ask by remember { mutableStateOf<RoomAsk?>(null) }
    val pickModel by rememberUpdatedState(onPickModel)
    LaunchedEffect(room.pickModelFor) {
        val member = room.pickModelFor ?: return@LaunchedEffect
        pickModel(member)
        viewModel.modelPickerShown()
    }
    RoomAskDialogs(ask, onDismiss = { ask = null }, onRename = viewModel::renameRoom, onDelete = viewModel::deleteRoom)
    Box(
        Modifier
            .fillMaxSize()
            .background(Theme[colors][background])
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal)),
        contentAlignment = Alignment.TopCenter,
    ) {
        BoxWithConstraints(Modifier.widthIn(max = 760.dp).fillMaxSize().imePadding()) {
            val statusMaxHeight = (maxHeight - 260.dp - if (room.notice != null) 56.dp else 0.dp).coerceIn(56.dp, 220.dp)
            Column(Modifier.fillMaxSize()) {
                val members = room.room.members
                TopBar(
                    // A room opened from a notification without its name has none until the first read.
                    title = room.room.name.ifBlank { stringResource(Res.string.rooms_room) },
                    titleFace = members.takeIf { it.isNotEmpty() }?.let { { RoomFaces(it, faces, size = 20.dp, max = 3) } },
                    // Who's in it, unless the room waits on the user.
                    status = when {
                        room.pendingActions.isNotEmpty() -> BarStatus(stringResource(Res.string.rooms_waiting_on_you), StatusTone.Waiting)
                        members.isNotEmpty() -> BarStatus(members.joinToString(", ") { it.label }, StatusTone.Neutral)
                        else -> null
                    },
                    onOpenSidebar = onOpenSidebar,
                    onNewChat = null,
                    onOpenMenu = null,
                    trailing = {
                        var menuOpen by remember { mutableStateOf(false) }
                        val options = stringResource(Res.string.rooms_options)
                        DropdownMenu(
                            expanded = menuOpen,
                            onExpandedChange = { menuOpen = it },
                            items = {
                                RoomMenuActions(
                                    onRename = { menuOpen = false; ask = RoomAsk.Rename(room.room) },
                                    onDelete = { menuOpen = false; ask = RoomAsk.Delete(room.room) },
                                )
                            },
                        ) {
                            BarButton(Lucide.Ellipsis, options, onClick = { menuOpen = true })
                        }
                        BarButton(Lucide.X, stringResource(Res.string.rooms_close), onClick = onBack)
                    },
                )
                Box(Modifier.weight(1f).fillMaxWidth()) {
                    // One transcript per room: another room's place and first jump don't carry over to this one.
                    key(room.room.roomId) {
                        Transcript(room, faces, onLoadEarlier = viewModel::loadEarlier, onOpenFile = onOpenFile)
                    }
                }
                // A failed read in full, above whatever waits on the user; the loop keeps trying.
                room.error?.let { ListNotice(it.text()) }
                PendingActions(room, onApprove = viewModel::approve, onRetry = viewModel::retry)
                if (room.working && room.pendingActions.isEmpty()) {
                    Row(
                        Modifier.padding(start = 24.dp, end = 24.dp, top = 6.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Spinner(Modifier.size(14.dp))
                        // Who's replying to the user's message; past its first round, bots answering each other.
                        Text(
                            waitingLine(room.waiting) ?: stringResource(Res.string.rooms_talking_it_over),
                            style = Theme[typography][caption],
                            color = Theme[colors][textTertiary],
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                room.notice?.let { message ->
                    MessageBanner(
                        message.text(),
                        onDismiss = viewModel::dismissRoomNotice,
                        modifier = Modifier.padding(vertical = 4.dp),
                    )
                }
                room.status?.let { rows -> StatusCard(rows, faces, onClose = viewModel::closeStatus, maxListHeight = statusMaxHeight) }
                val mentions = rememberRoomMentions(room, viewModel, faces)
                val commands = rememberRoomCommands(room, viewModel)
                RoomMentions(room, mentions)
                RoomCommands(room, commands)
                RoomComposer(room, viewModel, mentions, commands, keysEnabled)
            }
        }
    }
}

/**
 * The transcript: messages, system lines, and nothing of the room's machinery. Reaching its top reads
 * the lines before it, while the log goes back further.
 */
@Composable
private fun Transcript(room: OpenRoom, faces: BotFaces, onLoadEarlier: () -> Unit, onOpenFile: (String?, GatewayFile) -> Unit) {
    val lines = room.lines
    // Opened at the end of the newest line, also when that's a reply taller than the screen. The room is on
    // screen before its log is read, so the list is made again when the first lines come in, and its first
    // frame is already at the end.
    val listState = rememberSaveable(lines.isEmpty(), saver = LazyListState.Saver) {
        LazyListState(lines.lastIndex.coerceAtLeast(0), if (lines.isEmpty()) 0 else LIST_END)
    }
    // A newer line brings the end of the conversation into view; older ones read in above don't move the reader.
    val newest = lines.lastOrNull()?.seq
    // Whether the first jump to the end is done. That one is a snap, not a scroll down through the whole log;
    // only lines that come in later scroll into view.
    var atEndOnce by remember { mutableStateOf(false) }
    LaunchedEffect(newest) {
        if (newest == null) return@LaunchedEffect
        if (atEndOnce) listState.animateScrollToItem(lines.size - 1) else listState.scrollToItem(lines.size - 1, LIST_END)
        atEndOnce = true
    }
    // The line the reader is on when older lines are asked for, and how far down it sits, to put them back there.
    var anchor by remember { mutableStateOf<Pair<Int, Int>?>(null) }
    LaunchedEffect(room.loadingEarlier) {
        if (room.loadingEarlier) {
            anchor = lines.getOrNull(listState.firstVisibleItemIndex)?.let { it.seq to listState.firstVisibleItemScrollOffset }
        }
    }
    val oldest = lines.firstOrNull()?.seq
    LaunchedEffect(oldest) {
        val (seq, offset) = anchor ?: return@LaunchedEffect
        anchor = null
        val index = lines.indexOfFirst { it.seq == seq }
        if (index > 0) listState.scrollToItem(index, offset)
    }
    // At the top (or with nothing to show yet), read further back while there's more. Once older lines are
    // in, the reader is back on their line, off the top, so the next read waits for them to scroll up again.
    val atTop by remember(listState) { derivedStateOf { listState.firstVisibleItemIndex == 0 } }
    LaunchedEffect(atTop, atEndOnce, lines.isEmpty(), room.canLoadEarlier, room.loadingEarlier, room.loading) {
        val wanted = lines.isEmpty() || (atTop && atEndOnce)
        if (wanted && room.canLoadEarlier && !room.loadingEarlier && !room.loading) onLoadEarlier()
    }
    when {
        (room.loading || room.loadingEarlier || room.canLoadEarlier) && lines.isEmpty() -> ListSpinner()
        lines.isEmpty() -> ListNotice(stringResource(Res.string.rooms_quiet))
        else -> Box(Modifier.fillMaxSize()) {
            TranscriptList(lines, listState, faces, onOpenFile)
            // Over the list, not in it: a row on top would hold the scroll there and pull the reader up.
            if (room.loadingEarlier) {
                Spinner(Modifier.align(Alignment.TopCenter).padding(top = 8.dp).size(18.dp))
            }
        }
    }
}

/** The transcript's lines, keyed by seq. */
@Composable
private fun TranscriptList(lines: List<RoomLine>, listState: LazyListState, faces: BotFaces, onOpenFile: (String?, GatewayFile) -> Unit) = ScrollbarBox(listState, Modifier.fillMaxSize()) {
    LazyColumn(
        state = listState,
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        itemsIndexed(lines, key = { _, line -> line.seq }) { index, line ->
            when (line) {
                is RoomLine.Message -> if (line.fromUser) {
                    UserLine(line)
                } else {
                    // A bot that goes on talking keeps its face and name from its first line.
                    val previous = lines.getOrNull(index - 1) as? RoomLine.Message
                    val continued = previous != null && !previous.fromUser &&
                        previous.profile == line.profile && previous.speaker == line.speaker
                    MemberLine(line, continued, faces, onOpenFile)
                }
                is RoomLine.System -> SystemLine(line)
            }
        }
    }
}

/**
 * The user's message: a bubble on the right, its corner toward the user tucked in. Shared with the
 * Desktop room's read-only copy.
 */
@Composable
internal fun UserLine(line: RoomLine.Message) {
    val shape = RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp, bottomEnd = 6.dp, bottomStart = 20.dp)
    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        if (line.attachments.isNotEmpty()) SentAttachments(remember(line.attachments) {
            line.attachments.map { file -> ShownAttachment(file.attachmentId, file.name, when (file.kind) {
                "image" -> AttachmentKind.Image
                "pdf" -> AttachmentKind.Pdf
                else -> AttachmentKind.File
            }) }
        })
        // Copy sits beside the bubble, at its foot, so it takes no height of its own. A screen reader still
        // reads the message first, as on a bot's line. Files sent alone have no bubble.
        if (line.text.isNotBlank()) Row(
            Modifier.fillMaxWidth(0.84f).semantics { isTraversalGroup = true },
            horizontalArrangement = Arrangement.spacedBy(2.dp, Alignment.End),
            verticalAlignment = Alignment.Bottom,
        ) {
            if (copyable(line.text)) {
                CopyButton(line.text, Modifier.semantics { traversalIndex = 1f }, label = copyLabel(null).text())
            }
            Box(
                Modifier
                    .weight(1f, fill = false)
                    .clip(shape)
                    .background(Theme[colors][userBubble], shape)
                    .border(1.dp, Theme[colors][userBubbleStroke], shape)
                    .padding(horizontal = 14.dp, vertical = 9.dp),
            ) {
                SelectionContainer {
                    Text(line.text, style = Theme[typography][body], color = Theme[colors][onUserBubble])
                }
            }
        }
        MessageTimeLabel(line.createdAt)
    }
}

/**
 * A bot's message: its face, its name in its own color, then what it said in a ringed bubble, the corner
 * toward its face tucked in.
 */
@Composable
internal fun MemberLine(line: RoomLine.Message, continued: Boolean, faces: BotFaces, onOpenFile: (String?, GatewayFile) -> Unit = { _, _ -> }) {
    val bot = remember(line.profile, faces) { faces.roomBot(line.profile) }
    val tint = bot.roomColor()
    val name = line.speaker ?: bot.label
    // Kept across recompositions: a new handler would redraw the whole message each time the room updates.
    val open by rememberUpdatedState(onOpenFile)
    val fileLinks = remember(line.profile) { { link: String -> roomFileLink(link, line.profile, open) } }
    val shape = RoundedCornerShape(topStart = 6.dp, topEnd = 20.dp, bottomEnd = 20.dp, bottomStart = 20.dp)
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Box(Modifier.size(FACE)) {
            if (!continued) RoomMemberFace(bot, faces, FACE)
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            if (!continued) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        name,
                        style = Theme[typography][caption].copy(fontSize = 12.sp, fontWeight = FontWeight.SemiBold),
                        // The bot's own color, drawn toward the text color so it reads on either theme: further on a
                        // light one, where a yellow or cyan name would wash out.
                        color = lerp(tint, Theme[colors][text], if (Theme[colors][background].luminance() > 0.5f) 0.6f else 0.25f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    MessageTimeLabel(line.createdAt)
                }
            }
            // Copy sits beside the bubble, at its foot, so a bot's run of lines stays packed.
            Row(horizontalArrangement = Arrangement.spacedBy(2.dp), verticalAlignment = Alignment.Bottom) {
                Box(
                    Modifier
                        .weight(1f, fill = false)
                        .clip(shape)
                        .background(Theme[colors][surface], shape)
                        .border(1.dp, Theme[colors][stroke], shape)
                        .padding(horizontal = 13.dp, vertical = 9.dp),
                ) {
                    SelectionContainer {
                        CompositionLocalProvider(LocalFileLinks provides fileLinks) {
                            MarkdownText(remember(line.text) { linkFileUris(line.text) })
                        }
                    }
                }
                // Copy keeps the message as the bot wrote it, not with its paths turned into links.
                if (copyable(line.text)) CopyButton(line.text, label = copyLabel(name).text())
            }
        }
    }
}

/** Whether a line has text worth a Copy button. */
internal fun copyable(text: String): Boolean = text.isNotBlank()

/** What a screen reader hears for a line's Copy: whose message it copies, the user's when [speaker] is null. */
internal fun copyLabel(speaker: String?): Words =
    if (speaker == null) words(Res.string.rooms_copy_your_message) else words(Res.string.rooms_copy_their_message, speaker)

/**
 * Who the room waits on for the user's newest message: the one replying now, then the rest in turn order. Null
 * while no one is.
 */
@Composable
private fun waitingLine(waiting: List<RoomMember>): String? {
    val now = waiting.firstOrNull() ?: return null
    val next = waiting.drop(1)
    return if (next.isEmpty()) {
        stringResource(Res.string.rooms_replying, now.label)
    } else {
        stringResource(Res.string.rooms_replying_then, now.label, next.joinToString(", ") { it.label })
    }
}

/** [note] in the app's language; the gateway's own reasons and names stay as it wrote them. */
@Composable
internal fun roomNoteText(note: RoomNote): String {
    val someone = stringResource(Res.string.rooms_note_member)
    return when (note) {
        is RoomNote.TurnFailed -> stringResource(
            Res.string.rooms_note_turn_failed,
            note.member ?: someone,
            note.error ?: stringResource(Res.string.rooms_note_unknown_error),
        )
        is RoomNote.TurnStopped -> note.reason
            ?.let { stringResource(Res.string.rooms_note_turn_stopped_reason, it) }
            ?: stringResource(Res.string.rooms_note_turn_stopped)
        is RoomNote.Passed -> stringResource(Res.string.rooms_note_passed, note.member ?: someone)
        RoomNote.StopRequested -> stringResource(Res.string.rooms_note_stop_requested)
        is RoomNote.Renamed -> stringResource(Res.string.rooms_note_renamed, note.name)
    }
}

/** A line the gateway wrote: centred and quiet between the messages. */
@Composable
private fun SystemLine(line: RoomLine.System) {
    Text(
        roomNoteText(line.note),
        modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
        style = Theme[typography][caption],
        color = Theme[colors][textTertiary],
        textAlign = TextAlign.Center,
    )
}

/** Approvals and retries the room waits on the user for, right above the composer. */
@Composable
private fun PendingActions(room: OpenRoom, onApprove: (RoomPendingAction, String) -> Unit, onRetry: (RoomPendingAction) -> Unit) {
    if (room.pendingActions.isEmpty()) return
    Column(
        Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        room.pendingActions.forEach { action ->
            Surface(Modifier.fillMaxWidth(), elevated = true) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    val who = room.room.member(action.memberId)?.label
                    if (action.kind == "approval") {
                        Text(
                            if (who == null) stringResource(Res.string.rooms_member_needs_approval) else stringResource(Res.string.rooms_needs_approval, who),
                            style = Theme[typography][bodySmall],
                            color = Theme[colors][warning],
                        )
                        action.approvalSummary?.let {
                            Text(it, style = Theme[typography][caption], color = Theme[colors][textSecondary])
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(stringResource(Res.string.common_deny), onClick = { onApprove(action, "deny") }, variant = ButtonVariant.Ghost, size = ButtonSize.Small)
                            Button(stringResource(Res.string.rooms_approve_once), onClick = { onApprove(action, "once") }, variant = ButtonVariant.Primary, size = ButtonSize.Small)
                        }
                    } else {
                        Text(
                            if (who == null) stringResource(Res.string.rooms_member_turn_failed) else stringResource(Res.string.rooms_turn_failed, who),
                            style = Theme[typography][bodySmall],
                            color = Theme[colors][warning],
                        )
                        Button(stringResource(Res.string.rooms_retry), onClick = { onRetry(action) }, variant = ButtonVariant.Secondary, size = ButtonSize.Small)
                    }
                }
            }
        }
    }
}

/**
 * The chat's composer as a room needs it: the same frosted box and field, who's listening where the
 * model sits in a chat, and Send, or Stop while the room works (with Send beside it for a message
 * typed meanwhile).
 */
@Composable
private fun RoomComposer(room: OpenRoom, viewModel: RoomActions, mentions: RoomMentionList, commands: RoomCommandList, keysEnabled: Boolean) {
    val hasText = viewModel.composer.text.isNotBlank() || room.attachments.isNotEmpty()
    var attachOpen by remember(room.draftKey) { mutableStateOf(false) }
    // A file read belongs to this opening, even if another room opens while it finishes.
    val picker = key(viewModel, room.draftKey) {
        val draftKey = room.draftKey
        rememberAttachmentPicker(
            onPicked = { viewModel.addAttachments(it, draftKey) },
            onError = { viewModel.attachmentError(Words.Raw(it), draftKey) },
        )
    }
    AttachSheet(attachOpen, onDismiss = { attachOpen = false }, picker = picker,
        subtitle = stringResource(
            Res.string.rooms_attachment_limits,
            RoomAttachment.MAX_COUNT,
            RoomAttachment.MAX_BYTES / 1_000_000,
            RoomAttachment.MAX_TOTAL_BYTES / 1_000_000,
        ))
    val shape = RoundedCornerShape(Theme[radii][radiusLarge])
    var focused by remember { mutableStateOf(false) }
    val focus = remember { FocusRequester() }
    // The desktop's keys, as the chat's composer has them: an opened room takes the keyboard unless something else
    // holds it, Ctrl+L comes back to it, and typing or a paste with nothing focused lands in it.
    val focusHeld = LocalFocusHeld.current
    LaunchedEffect(room.draftKey) {
        if (!isDesktop || !keysEnabled) return@LaunchedEffect
        withFrameNanos {}
        if (!focusHeld.value) focus.requestFocus()
    }
    ShortcutHandler(enabled = isDesktop && keysEnabled && !room.attachmentRetry) { shortcut ->
        fun write(text: String) {
            focus.requestFocus()
            viewModel.composer.edit {
                append(text)
                placeCursorAtEnd()
            }
        }
        when (shortcut) {
            Shortcut.FocusComposer -> true.also { focus.requestFocus() }
            is Shortcut.Type -> true.also { write(shortcut.text) }
            Shortcut.Paste -> when {
                room.attachmentsSupported && picker.pasteAttachments() -> true
                else -> picker.clipboardText()?.let { write(it) } != null
            }
            else -> false
        }
    }
    Column(
        Modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .padding(start = 12.dp, end = 12.dp, top = 6.dp, bottom = 10.dp)
            .clip(shape)
            .background(Theme[colors][surface].copy(alpha = 0.55f))
            .border(1.dp, if (focused) Theme[colors][textTertiary] else Theme[colors][strokeStrong], shape)
            .onFocusChanged { focused = it.hasFocus }
            .padding(start = 4.dp, end = 6.dp, top = 14.dp, bottom = 6.dp),
    ) {
        if (room.attachments.isNotEmpty()) ComposerTray(room.attachments, onRemove = viewModel::removeAttachment)
        if (room.attachmentRetry) Text(
            if (room.retryText.isBlank()) stringResource(Res.string.rooms_send_again)
            else stringResource(Res.string.rooms_send_again_quoted, room.retryText), style = Theme[typography][caption], color = Theme[colors][textTertiary])
        UnstyledTextField(
            state = viewModel.composer,
            enabled = !room.attachmentRetry,
            textStyle = Theme[typography][body],
            textColor = Theme[colors][text],
            cursorBrush = SolidColor(Theme[colors][accent]),
            // UnstyledTextField defaults to unspecified colors, which hides the selection and its handles.
            selectionColors = LocalTextSelectionColors.current,
            lineLimits = TextFieldLineLimits.MultiLine(maxHeightInLines = 8),
            keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
            // Lists go on as in the chat's composer.
            inputTransformation = ContinueLists,
            modifier = Modifier.fillMaxWidth().heightIn(min = 28.dp).padding(horizontal = 12.dp).focusRequester(focus).then(
                // The desktop's keys, as the chat's composer has them: Enter sends, Shift+Enter starts a line,
                // and with the `@` or `/` list up, Up and Down mark a row and Enter or Tab takes it.
                if (!isDesktop) {
                    Modifier.commitComposingOnEnter(viewModel.composer, ContinueLists)
                } else {
                    Modifier.onPreviewKeyEvent { event ->
                        mentions.onKey(event) || commands.onKey(event) || (composerKey(event) == ComposerKey.Send).also { send ->
                            if (send && hasText && !room.sending) viewModel.send()
                        }
                    }
                },
            ),
        ) {
            TextInput(
                placeholder = {
                    Text(stringResource(Res.string.rooms_message_placeholder), style = Theme[typography][body], color = Theme[colors][textTertiary])
                },
            )
        }
        Row(Modifier.fillMaxWidth().padding(top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            BarButton(Lucide.Paperclip, stringResource(Res.string.rooms_add_files), onClick = {
                // A desktop has no camera, and its file dialog picks photos as well: it opens straight away.
                if (room.attachmentsSupported) { if (isDesktop) picker.pickFiles() else attachOpen = true }
                else viewModel.attachmentError(words(Res.string.rooms_attachments_unsupported), room.draftKey)
            }, enabled = !room.sending && !room.attachmentRetry && room.attachments.size < RoomAttachment.MAX_COUNT)
            // Who answers first, by the gateway's own @ rule: everyone, unless the message names someone.
            val members = room.room.members
            val recipients by remember(members) { derivedStateOf { roomRecipients(viewModel.composer.text.toString(), members) } }
            // Starts an @ where the cursor is, which brings up the members to pick from.
            BarButton(Lucide.AtSign, stringResource(Res.string.rooms_mention), onClick = {
                viewModel.composer.edit {
                    val at = selection
                    val previous = asCharSequence().getOrNull(at.start - 1)
                    // A second tap doesn't start another @.
                    if (at.collapsed && previous == '@') return@edit
                    val before = if (previous != null && !previous.isWhitespace()) " @" else "@"
                    replace(at.start, at.end, before)
                    // Over a selection, the cursor goes after the @ rather than selecting it.
                    placeCursorBeforeCharAt(at.start + before.length)
                }
            }, enabled = !room.attachmentRetry)
            Text(
                if (recipients.size == members.size) members.joinToString(" · ") { it.label }
                else stringResource(Res.string.rooms_to, recipients.joinToString(", ") { it.label }),
                style = Theme[typography][caption],
                color = Theme[colors][textTertiary],
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f).padding(start = 4.dp, end = 8.dp),
            )
            if (room.working) {
                if (hasText) SendButton(SendIcon.Send, onClick = viewModel::send, enabled = !room.sending)
                SendButton(SendIcon.Stop, onClick = viewModel::stop, enabled = true)
            } else {
                SendButton(SendIcon.Send, onClick = viewModel::send, enabled = hasText && !room.sending)
            }
        }
    }
}

/**
 * The `@` list over the room's composer: "Everyone" and the members that what's typed after `@` can mean.
 * A pick puts the member's room handle in, which is what the gateway matches (not the chat's `@hermes`).
 */
@Composable
private fun RoomMentions(room: OpenRoom, mentions: RoomMentionList) {
    val choices = mentions.choices
    AnimatedVisibility(visible = !room.attachmentRetry && choices.isNotEmpty(), enter = fadeIn(), exit = fadeOut()) {
        // Kept through the fade-out, so the list doesn't empty before it leaves.
        var shown by remember { mutableStateOf(choices) }
        if (choices.isNotEmpty()) shown = choices
        MentionSuggestions(shown, hazeState = null, marked = if (isDesktop) mentions.marked.coerceAtLeast(0) else -1, onPick = mentions::pick)
    }
}

/** The members what's typed after `@` can mean, the one Up and Down have marked on the desktop, and the pick. */
@Stable
private class RoomMentionList(val choices: List<MentionChoice>, private val pickAt: (MentionChoice) -> Unit) {
    var marked by mutableIntStateOf(-1)

    fun pick(choice: MentionChoice) = pickAt(choice)

    /** The desktop's keys in the composer while the list shows: Up and Down mark, Enter or Tab takes the marked one. */
    fun onKey(event: KeyEvent): Boolean {
        if (choices.isEmpty()) return false
        suggestionStep(event)?.let { step -> return true.also { marked = moveHighlight(marked, step, choices.size) } }
        if (!isPickKey(event)) return false
        pick(choices[marked.coerceIn(choices.indices)])
        return true
    }
}

@Composable
private fun rememberRoomMentions(room: OpenRoom, viewModel: RoomActions, faces: BotFaces): RoomMentionList {
    val members = room.room.members
    val mention by remember(viewModel) {
        derivedStateOf { viewModel.composer.let { mentionQuery(it.text.toString(), it.selection.end) } }
    }
    val retry = room.attachmentRetry
    val everyoneLabel = stringResource(Res.string.rooms_everyone)
    return remember(mention, members, faces, retry, everyoneLabel) {
        val typed = mention
        val everyone = MentionChoice(everyoneLabel, "all", bot = null).takeIf { typed != null && mentionsEveryone(typed.query) }
        val choices = if (typed == null || retry) emptyList() else listOfNotNull(everyone) + members.mentionable(typed.query).mapNotNull { member ->
            member.handle?.let { MentionChoice(member.label, it, faces.roomBot(member.profile ?: member.memberId)) }
        }
        RoomMentionList(choices) { choice ->
            if (!retry && typed != null) viewModel.composer.edit { replace(typed.start, typed.end, "@${choice.handle} ") }
        }
    }
}

/**
 * The `/` list over the room's composer: the commands a room takes ([RoomCommand]), while what's typed is a
 * command's name and nothing after it.
 */
@Composable
private fun RoomCommands(room: OpenRoom, commands: RoomCommandList) {
    val choices = commands.choices
    AnimatedVisibility(visible = !room.attachmentRetry && choices.isNotEmpty(), enter = fadeIn(), exit = fadeOut()) {
        // Kept through the fade-out, so the list doesn't empty before it leaves.
        var shown by remember { mutableStateOf(choices) }
        if (choices.isNotEmpty()) shown = choices
        SlashSuggestions(
            shown,
            hazeState = null,
            marked = if (isDesktop) commands.marked else -1,
            onPick = commands::pick,
            onMark = if (isDesktop) ({ commands.marked = it }) else null,
        )
    }
}

/** The room commands what's typed can mean, the one Up and Down have marked on the desktop, and the pick. */
@Stable
private class RoomCommandList(val choices: List<SlashSuggestion>, private val pickAt: (SlashSuggestion) -> Unit) {
    var marked by mutableIntStateOf(-1)

    fun pick(choice: SlashSuggestion) = pickAt(choice)

    fun onKey(event: KeyEvent): Boolean {
        if (choices.isEmpty()) return false
        suggestionStep(event)?.let { step -> return true.also { marked = moveHighlight(marked, step, choices.size) } }
        if (!isPickKey(event)) return false
        // Enter takes a `/` suggestion only once one is marked, so Enter still sends `/status` or `/new`; Tab takes the first too.
        if (marked !in choices.indices && event.key != Key.Tab) return false
        pick(choices[marked.coerceIn(choices.indices)])
        return true
    }
}

@Composable
private fun rememberRoomCommands(room: OpenRoom, viewModel: RoomActions): RoomCommandList {
    // Only a command's name so far: `/`, then letters, nothing after them.
    val typed by remember(viewModel) {
        derivedStateOf { viewModel.composer.text.toString().takeIf { ROOM_COMMAND_NAME.matches(it) }?.drop(1)?.lowercase() }
    }
    val retry = room.attachmentRetry || room.attachments.isNotEmpty()
    val status = stringResource(Res.string.rooms_slash_status)
    val model = stringResource(Res.string.rooms_slash_model)
    val new = stringResource(Res.string.rooms_slash_new)
    return remember(typed, retry, status, model, new) {
        val query = typed
        val choices = if (query == null || retry) emptyList() else RoomCommand.NAMES.filter { it.startsWith(query) }.map { name ->
            SlashSuggestion(text = "/$name ", label = "/$name", description = when (name) {
                "status" -> status
                "model" -> model
                else -> new
            })
        }
        RoomCommandList(choices) { choice -> viewModel.composer.setTextAndPlaceCursorAtEnd(choice.text) }
    }
}

private val ROOM_COMMAND_NAME = Regex("/[A-Za-z]*")

/**
 * What `/status` found, over the composer until it's closed: each member's face and name, where it stands, its
 * model, and what its turns in this room have used. Scrolls within a short window's height.
 */
@Composable
private fun StatusCard(rows: List<RoomMemberStatus>, faces: BotFaces, onClose: () -> Unit, maxListHeight: Dp = 220.dp) {
    Surface(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp), elevated = true) {
        Column(Modifier.padding(start = 12.dp, end = 4.dp, top = 4.dp, bottom = 10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    stringResource(Res.string.rooms_status_title),
                    style = Theme[typography][bodySmall].copy(fontWeight = FontWeight.SemiBold),
                    color = Theme[colors][text],
                    modifier = Modifier.weight(1f),
                )
                BarButton(Lucide.X, stringResource(Res.string.rooms_status_close), onClick = onClose)
            }
            Column(
                Modifier.fillMaxWidth().heightIn(max = maxListHeight).verticalScrollWithBar().padding(end = 8.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                rows.forEach { row -> StatusRow(row, faces) }
            }
        }
    }
}

@Composable
private fun StatusRow(row: RoomMemberStatus, faces: BotFaces) {
    val bot = remember(row.member, faces) { faces.roomBot(row.member.profile ?: row.member.memberId) }
    val quiet = Theme[typography][caption]
    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        RoomMemberFace(bot, faces, 24.dp)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                listOfNotNull(row.member.label, when (val turn = row.turn) {
                    RoomTurn.Replying -> stringResource(Res.string.rooms_status_replying)
                    is RoomTurn.Queued -> stringResource(Res.string.rooms_status_queued, turn.ahead)
                    RoomTurn.Idle -> stringResource(Res.string.rooms_status_idle)
                }).joinToString(" · "),
                style = Theme[typography][bodySmall],
                color = Theme[colors][text],
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (row.waitingOnYou > 0) Text(stringResource(Res.string.rooms_status_waiting_on_you), style = quiet, color = Theme[colors][warning])
            // The model its newest turn ran, else the one its bot is set to.
            (row.usage?.model ?: bot.model)?.takeIf { it.isNotBlank() }?.let { model ->
                Text(model, style = quiet, color = Theme[colors][textSecondary], maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            val usage = row.usage
            when {
                row.usageLoading -> Text(stringResource(Res.string.rooms_status_reading), style = quiet, color = Theme[colors][textTertiary])
                row.usageError != null -> Text(row.usageError.text(), style = quiet, color = Theme[colors][textTertiary])
                usage == null -> Text(stringResource(Res.string.rooms_status_no_turns), style = quiet, color = Theme[colors][textTertiary])
                else -> {
                    val tokens = stringResource(
                        Res.string.rooms_status_tokens,
                        compactCount(usage.inputTokens),
                        compactCount(usage.outputTokens),
                        compactCount(usage.cacheReadTokens),
                    )
                    val amount = usage.costUsd
                    val cost = when {
                        usage.costIncluded -> stringResource(Res.string.chat_usage_included)
                        amount != null -> if (usage.costIsEstimate) stringResource(Res.string.rooms_status_cost_estimate, usd(amount)) else usd(amount)
                        else -> null
                    }
                    Text(listOfNotNull(tokens, cost).joinToString(" · "), style = quiet, color = Theme[colors][textSecondary])
                    row.contextEstimate?.let { context ->
                        Text(stringResource(Res.string.rooms_status_context, compactCount(context)), style = quiet, color = Theme[colors][textSecondary])
                    }
                }
            }
            row.lastTurn?.takeIf { it.failed }?.let { last ->
                Text(
                    stringResource(Res.string.rooms_status_last_failed, last.error ?: stringResource(Res.string.rooms_note_unknown_error)),
                    style = quiet,
                    color = Theme[colors][warning],
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

/** How big a member's face is beside its lines. */
private val FACE = 30.dp

/** A scroll offset past any line: the list stops it at the end of the last one. */
private const val LIST_END = 1_000_000

/** Opens the gateway file [link] points at as one of [profile]'s; a web link or anything else is left alone. */
internal fun roomFileLink(link: String, profile: String?, open: (String?, GatewayFile) -> Unit) {
    GatewayFile.fromLink(link)?.let { open(profile, it) }
}

/**
 * A room file keeps the gateway, the room and the speaking bot that own it, including for links inside its
 * preview. In a Desktop room [profile] is the member's name, and [shownIn] decides whether it is a bot here.
 */
internal data class RoomFileLink(val gateway: GatewayUrl, val room: String, val profile: String?, val file: GatewayFile) {
    /**
     * The link as the open [openRoom] shows it, or null when another room (or none) is open: a file saved
     * across process death can come back before its room does. A Desktop member's owner is looked up in
     * [bots] each time, so a tap made while the roster was still loading finds it once the roster arrives.
     */
    fun shownIn(openRoom: String?, bots: List<Bot>): RoomFileLink? = when {
        room != openRoom -> null
        room.startsWith(DESKTOP) -> copy(profile = desktopFileOwner(profile, bots))
        else -> this
    }

    suspend fun preview(media: MediaApi, linked: GatewayFile = file): FileLoad =
        if (profile.isNullOrBlank()) FileLoad.Failed(noOwner()) else media.fileLoad(gateway, linked, profile)

    suspend fun download(media: MediaApi, linked: GatewayFile = file): FileDownload =
        if (profile.isNullOrBlank()) FileDownload.Failed(noOwner()) else media.fileDownload(gateway, linked, profile)

    companion object {
        /** No request goes out without an owner: another profile's file at the same path is not this one. */
        private suspend fun noOwner(): String = getString(Res.string.rooms_file_no_owner)

        private const val HOSTED = "hosted:"
        private const val DESKTOP = "desktop:"

        /** The key [room] takes for the open room: a hosted room by its id, a Desktop room by its mirror key. */
        fun roomKey(hostedRoomId: String?, desktopRoomKey: String?): String? =
            hostedRoomId?.let { HOSTED + it } ?: desktopRoomKey?.let { DESKTOP + it }

        /** Kept across rotation and a folding screen, so an open file stays open. */
        val Saver = Saver<RoomFileLink?, List<Any>>(
            save = { link -> link?.let { arrayListOf(it.gateway.value, it.room, it.profile.orEmpty(), it.file.path, it.file.line ?: 0) } },
            restore = { saved ->
                GatewayUrl.parseOrNull(saved[0] as String)?.let { gateway ->
                    val file = GatewayFile(saved[3] as String, (saved[4] as Int).takeIf { it > 0 })
                    RoomFileLink(gateway, saved[1] as String, (saved[2] as String).ifEmpty { null }, file)
                }
            },
        )
    }
}
