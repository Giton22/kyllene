package dev.hermeskotlin.ui.sessions

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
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
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.input.pointer.isAltPressed
import androidx.compose.ui.input.pointer.isCtrlPressed
import androidx.compose.ui.input.pointer.isMetaPressed
import androidx.compose.ui.input.pointer.isShiftPressed
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.composables.icons.lucide.AppWindow
import com.composables.icons.lucide.Archive
import com.composables.icons.lucide.ArchiveRestore
import com.composables.icons.lucide.Check
import com.composables.icons.lucide.CircleDot
import com.composables.icons.lucide.FolderInput
import com.composables.icons.lucide.Lucide
import com.composables.icons.lucide.Pencil
import com.composables.icons.lucide.Pin
import com.composables.icons.lucide.PinOff
import com.composables.icons.lucide.SearchX
import com.composables.icons.lucide.Trash2
import com.composables.icons.lucide.Users
import com.composeunstyled.AnchorAlignment
import com.composeunstyled.DropdownMenuPanelScope
import com.composeunstyled.Text
import com.composeunstyled.UnstyledIcon
import com.composeunstyled.theme.Theme
import dev.hermeskotlin.core.bots.Bot
import dev.hermeskotlin.core.bots.showsPicture
import dev.hermeskotlin.core.sessions.KnownProfile
import dev.hermeskotlin.core.sessions.SessionListFilter
import dev.hermeskotlin.core.sessions.SessionSummary
import dev.hermeskotlin.designsystem.bodySmall
import dev.hermeskotlin.designsystem.caption
import dev.hermeskotlin.designsystem.colors
import dev.hermeskotlin.designsystem.components.BottomSheet
import dev.hermeskotlin.designsystem.components.Button
import dev.hermeskotlin.designsystem.components.ButtonVariant
import dev.hermeskotlin.designsystem.components.Chip
import dev.hermeskotlin.designsystem.components.DropdownMenu
import dev.hermeskotlin.designsystem.components.MenuChoice
import dev.hermeskotlin.designsystem.components.MinTouchTarget
import dev.hermeskotlin.designsystem.components.SegmentedControl
import dev.hermeskotlin.designsystem.components.SheetHeader
import dev.hermeskotlin.designsystem.components.VerticalScrollbar
import dev.hermeskotlin.designsystem.components.handCursor
import dev.hermeskotlin.designsystem.components.verticalScrollWithBar
import dev.hermeskotlin.designsystem.danger
import dev.hermeskotlin.designsystem.label
import dev.hermeskotlin.designsystem.radii
import dev.hermeskotlin.designsystem.radiusMedium
import dev.hermeskotlin.designsystem.radiusSmall
import dev.hermeskotlin.designsystem.textSecondary
import dev.hermeskotlin.designsystem.textTertiary
import dev.hermeskotlin.designsystem.typography
import dev.hermeskotlin.ui.RowClick
import dev.hermeskotlin.ui.arrowFocus
import dev.hermeskotlin.ui.bots.AVATAR_EDGE
import dev.hermeskotlin.ui.bots.DecodedBotAvatar
import dev.hermeskotlin.ui.chat.rememberImageBitmap
import dev.hermeskotlin.ui.components.EmptyState
import dev.hermeskotlin.ui.components.ListSkeleton
import dev.hermeskotlin.ui.isDesktop
import dev.hermeskotlin.ui.resources.*
import dev.hermeskotlin.ui.rowClick
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import org.jetbrains.compose.resources.stringResource

/** Which groups of the list of all profiles are [folded], and which show all of their chats ([whole]), by id. */
@Stable
internal class GroupFolds(folded: Set<String> = emptySet(), whole: Set<String> = emptySet()) {
    private var folded by mutableStateOf(folded)
    private var whole by mutableStateOf(whole)

    fun isFolded(section: ChatSection): Boolean = section.id in folded

    fun toggle(section: ChatSection) {
        folded = if (section.id in folded) folded - section.id else folded + section.id
    }

    fun showWhole(section: ChatSection) {
        whole = whole + section.id
    }

    /** The chats of [section] that show under its label. */
    fun rows(section: ChatSection): List<OwnedChat> = if (isFolded(section)) emptyList() else section.shown(section.id in whole)

    companion object {
        val Saver = listSaver<GroupFolds, List<String>>(
            save = { listOf(it.folded.toList(), it.whole.toList()) },
            restore = { (folded, whole) -> GroupFolds(folded.toSet(), whole.toSet()) },
        )
    }
}

/** The profiles' faces, as the Bots tab draws them, each picture decoded once for all of its profile's rows. */
internal class ProfileFaces(private val bots: Map<String, Bot>, private val pictures: Map<String, ImageBitmap>) {
    @Composable
    fun Face(profile: KnownProfile, size: Dp) {
        DecodedBotAvatar(bots[profile.name] ?: Bot(profile.name), pictures[profile.name], size = size)
    }
}

@Composable
internal fun rememberProfileFaces(profiles: List<KnownProfile>, bots: List<Bot>, avatars: Map<String, ByteArray>): ProfileFaces {
    val pictures = buildMap {
        profiles.forEach { profile ->
            val bot = bots.firstOrNull { it.name == profile.name } ?: return@forEach
            val picture = avatars[profile.name]?.takeIf { showsPicture(bot, it) } ?: return@forEach
            key(profile.name) { rememberImageBitmap(picture, maxEdge = AVATAR_EDGE)?.let { put(profile.name, it) } }
        }
    }
    return remember(bots, pictures) { ProfileFaces(bots.associateBy { it.name }, pictures) }
}

/** A chat a sheet or dialog is about. It stays known while that closes, since what was picked runs after. */
@Stable
private class About {
    var open by mutableStateOf<OwnedChat?>(null)
        private set
    private var last: OwnedChat? = null

    fun show(chat: OwnedChat) {
        last = chat
        open = chat
    }

    fun close() {
        open = null
    }

    /** Runs [block] on the chat it was shown for. */
    fun act(block: (OwnedChat) -> Unit) {
        last?.let(block)
    }
}

/**
 * The chats of all profiles, in groups ([sections]) or as the search found them. Each row wears its profile's face, and
 * everything done from here goes to the chat's own profile.
 */
@Composable
internal fun AllChatsPane(
    all: AllChatsViewModel,
    state: AllChatsUiState,
    sections: List<ChatSection>,
    folds: GroupFolds,
    faces: ProfileFaces,
    /** The chat that is marked as the open one. */
    isSelected: (OwnedChat) -> Boolean,
    /** A chat being read, here or in a window of its own, which can't be marked unread. */
    isBeingRead: (OwnedChat) -> Boolean,
    onOpen: (OwnedChat) -> Unit,
    /** Opens the chat in a window of its own, on the desktop. */
    onPopOut: (OwnedChat) -> Unit,
    /** A chat was deleted from here; called before it goes, so that what comes after it can still be told. */
    onDelete: (OwnedChat) -> Unit,
    /** The gateway took a new title for a chat. */
    onRenamed: (OwnedChat, String?) -> Unit,
    /** The list stays open beside the chat, rather than being closed once a chat is picked. */
    staysOpen: Boolean,
    searchOpen: Boolean,
    /** Given a way to focus the first chat listed, for the search box above. */
    focus: ListFocus,
) {
    val acting = remember { About() }
    val renaming = remember { About() }
    val moving = remember { About() }
    val deleting = remember { About() }
    val pinWord = stringResource(Res.string.sessions_pin)
    val unpinWord = stringResource(Res.string.sessions_unpin)
    val archiveWord = stringResource(Res.string.sessions_archive)
    val unarchiveWord = stringResource(Res.string.sessions_unarchive)
    val markReadWord = stringResource(Res.string.sessions_mark_read)
    val markUnreadWord = stringResource(Res.string.sessions_mark_unread)
    val renameWord = stringResource(Res.string.sessions_rename)
    val moveWord = stringResource(Res.string.sessions_move_to_project)
    val deleteWord = stringResource(Res.string.sessions_delete)
    val windowWord = stringResource(Res.string.sessions_open_in_new_window)
    val pin = { chat: OwnedChat -> all.listOf(chat)?.togglePinned(chat.session) }
    val archive = { chat: OwnedChat -> all.listOf(chat)?.toggleArchived(chat.session) }
    val projectsOf = { chat: OwnedChat -> all.listOf(chat)?.state?.value?.projects.orEmpty() }
    // Only chats are marked unread: a run never counts as a new reply.
    val readMarkOf = { chat: OwnedChat -> if (chat.filter == SessionListFilter.Chats) chat.status.readMark(open = isBeingRead(chat)) else null }
    val menu: ((OwnedChat) -> List<RowMenuItem>)? = if (!isDesktop) null else { chat ->
        val s = chat.session
        listOfNotNull(
            RowMenuItem(windowWord, Lucide.AppWindow) { onPopOut(chat) }.takeIf { !s.archived },
            RowMenuItem(if (s.pinned) unpinWord else pinWord, if (s.pinned) Lucide.PinOff else Lucide.Pin) { pin(chat) }
                .takeIf { canTogglePinned(s) },
            readMarkOf(chat)?.let { unread ->
                RowMenuItem(if (unread) markUnreadWord else markReadWord, if (unread) Lucide.CircleDot else Lucide.Check) {
                    all.listOf(chat)?.setUnread(s, unread)
                }
            },
            RowMenuItem(renameWord, Lucide.Pencil, key = Key.F2) { renaming.show(chat) },
            RowMenuItem(moveWord, Lucide.FolderInput) { moving.show(chat) }.takeIf { canMoveSessionToProject(s, projectsOf(chat)) },
            RowMenuItem(if (s.archived) unarchiveWord else archiveWord, if (s.archived) Lucide.ArchiveRestore else Lucide.Archive) { archive(chat) },
            RowMenuItem(deleteWord, Lucide.Trash2, destructive = true, key = Key.Delete) { deleting.show(chat) },
        )
    }
    // A click with keys held, on the desktop, as in the list of one profile.
    val windowInfo = LocalWindowInfo.current
    val click: (OwnedChat) -> Unit = click@{ chat ->
        if (!isDesktop) return@click onOpen(chat)
        val keys = windowInfo.keyboardModifiers
        when (rowClick(shift = keys.isShiftPressed, primary = keys.isCtrlPressed || keys.isMetaPressed, alt = keys.isAltPressed)) {
            RowClick.Open -> onOpen(chat)
            RowClick.Pin -> pin(chat)
            RowClick.Archive -> archive(chat)
            RowClick.NewWindow -> onPopOut(chat)
        }
    }
    val results = state.results
    val first = if (searchOpen && results != null) results.firstOrNull() else sections.firstNotNullOfOrNull { folds.rows(it).firstOrNull() }
    val firstRow = remember { FocusRequester() }
    val inputMode = LocalInputModeManager.current
    DisposableEffect(focus) {
        val step = {
            inputMode.requestInputMode(InputMode.Keyboard)
            // It isn't there to focus while the list is empty or scrolled away from its top.
            runCatching { firstRow.requestFocus() }.isSuccess
        }
        focus.first = step
        onDispose { if (focus.first === step) focus.first = null }
    }
    val row: @Composable (OwnedChat, ChatGrouping?) -> Unit = { chat, by ->
        val s = chat.session
        SwipeRow(
            start = SwipeAction(if (s.pinned) unpinWord else pinWord, if (s.pinned) Lucide.PinOff else Lucide.Pin, SwipeKind.Pin) { pin(chat) },
            end = SwipeAction(
                if (s.archived) unarchiveWord else archiveWord,
                if (s.archived) Lucide.ArchiveRestore else Lucide.Archive,
                SwipeKind.Archive,
            ) { archive(chat) },
            shape = RoundedCornerShape(Theme[radii][radiusMedium]),
        ) { swipeActions ->
            AllChatsRow(
                chat, by, faces,
                selected = isSelected(chat),
                onClick = { click(chat) },
                onActions = { acting.show(chat) },
                menu = menu?.let { items -> { items(chat) } },
                modifier = if (chat.key == first?.key) swipeActions.focusRequester(firstRow) else swipeActions,
            )
        }
    }

    when {
        // On a desktop the list stays in view until a word is typed; a phone keeps the field alone.
        searchOpen && results == null && !isDesktop -> Unit
        searchOpen && results != null -> when {
            results.isNotEmpty() -> ChatRows(results) { row(it, null) }
            state.searching -> CenteredSpinner()
            else -> EmptyState(Lucide.SearchX, stringResource(Res.string.sessions_no_matches), stringResource(Res.string.sessions_no_matches_detail))
        }
        else -> AllChatsList(
            state, sections, folds, faces,
            row = { chat -> row(chat, state.groupBy) },
            onGroupBy = all::setGroupBy,
            onPick = all::pick,
            onLoadMore = all::loadMore,
            onRetry = all::refresh,
            onReorder = if (staysOpen) all::reorder else null,
        )
    }

    SessionActionsSheet(
        session = acting.open?.session,
        onDismiss = acting::close,
        onTogglePinned = { acting.act { pin(it) } },
        onSetUnread = { _, unread -> acting.act { all.listOf(it)?.setUnread(it.session, unread) } },
        readMark = acting.open?.let(readMarkOf),
        onRename = { acting.act(renaming::show) },
        onToggleArchived = { acting.act { archive(it) } },
        onDelete = { acting.act(deleting::show) },
        onMoveToProject = moveToProjectActionFor(acting.open?.session, acting.open?.let(projectsOf).orEmpty()) { acting.act(moving::show) },
    )
    MoveToProjectSheet(
        session = moving.open?.session,
        projects = moving.open?.let(projectsOf).orEmpty(),
        onMove = { session, project -> moving.act { all.listOf(it)?.moveToProject(session, project) } },
        onDismiss = moving::close,
    )
    RenameDialog(renaming.open?.session, onDismiss = renaming::close, onRename = { session, title ->
        renaming.act { chat -> all.listOf(chat)?.rename(session, title) { onRenamed(chat, title.trim().ifBlank { null }) } }
    })
    DeleteDialog(deleting.open?.session, onDismiss = deleting::close, onDelete = { session ->
        deleting.act { chat ->
            onDelete(chat)
            all.listOf(chat)?.delete(session)
        }
    })
}

/** The list itself: how it is grouped and which profiles it is narrowed to, then the groups. */
@Composable
internal fun AllChatsList(
    state: AllChatsUiState,
    sections: List<ChatSection>,
    folds: GroupFolds,
    faces: ProfileFaces,
    row: @Composable (OwnedChat) -> Unit,
    onGroupBy: (ChatGrouping) -> Unit,
    /** It was tapped in the menu of profiles; null for all profiles. */
    onPick: (KnownProfile?) -> Unit,
    onLoadMore: () -> Unit,
    onRetry: () -> Unit,
    /** Puts the rows in order again; null for a list that is closed often enough, and in order as it opens. */
    onReorder: (() -> Unit)? = null,
) {
    // Grouped another way it is another list, from its top.
    val listState = rememberSaveable(state.groupBy, saver = LazyListState.Saver) { LazyListState() }
    if (onReorder != null) {
        val reorder by rememberUpdatedState(onReorder)
        LaunchedEffect(listState) {
            while (true) {
                delay(REORDER_EVERY_MS)
                // Scrolled down, the reader would lose their place.
                snapshotFlow { listState.firstVisibleItemIndex == 0 }.first { it }
                reorder()
            }
        }
    }
    val nearEnd by remember(listState) {
        derivedStateOf {
            val info = listState.layoutInfo
            info.totalItemsCount > 0 && (info.visibleItemsInfo.lastOrNull()?.index ?: 0) >= info.totalItemsCount - 5
        }
    }
    // Older pages only add to the oldest day's group. Folded, it would keep the end in view, and all of them be read.
    val endFolded = sections.lastOrNull()?.let { it.id == sectionId(SessionDateBucket.Older) && folds.isFolded(it) } == true
    // After a page that failed the next try waits until the end is scrolled to again.
    var askedAt by remember(listState) { mutableIntStateOf(-1) }
    LaunchedEffect(nearEnd, endFolded, state.canLoadMore, state.rowsRead, state.loadingMore) {
        if (!nearEnd || endFolded) {
            askedAt = -1
        } else if (state.canLoadMore && !state.loadingMore && askedAt != state.rowsRead) {
            askedAt = state.rowsRead
            onLoadMore()
        }
    }
    ScrolledList(listState) {
        item(key = "group-by") {
            BoxWithConstraints(Modifier.fillMaxWidth().padding(horizontal = 6.dp)) {
                val named = maxWidth >= GROUP_BY_NAMED_FROM
                val labels = ChatGrouping.entries.associateWith { stringResource(it.label) }
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (named) {
                        Text(stringResource(Res.string.sessions_group_by), style = Theme[typography][caption], color = Theme[colors][textTertiary], maxLines = 1)
                    }
                    SegmentedControl(
                        ChatGrouping.entries,
                        selected = state.groupBy,
                        onSelect = onGroupBy,
                        optionLabel = { labels.getValue(it) },
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
        item(key = "profiles") {
            Box(Modifier.padding(horizontal = 6.dp)) { ProfileFilter(state, faces, onPick) }
        }
        if (state.savedCopyAt != null || state.unreadable.isNotEmpty()) {
            item(key = "unreadable") {
                ListNotice(
                    state.savedCopyAt?.let { stringResource(Res.string.sessions_saved_copy_unreachable, savedCopyText(it)) }
                        ?: stringResource(Res.string.sessions_profiles_unreadable, state.unreadable.joinToString { it.label }),
                    action = stringResource(Res.string.sessions_try_again),
                    onAction = onRetry,
                )
            }
        }
        sections.forEach { section ->
            item(key = section.id, contentType = "label") {
                SectionToggle(
                    section.title.text(),
                    section.count,
                    collapsed = folds.isFolded(section),
                    show = stringResource(Res.string.sessions_show_group),
                    hide = stringResource(Res.string.sessions_hide_group),
                    onToggle = { folds.toggle(section) },
                    leading = section.profile?.let { profile -> { faces.Face(profile, 16.dp) } },
                )
            }
            val rows = folds.rows(section)
            items(rows, key = { it.key }, contentType = { "chat" }) { row(it) }
            if (rows.isNotEmpty() && rows.size < section.chats.size) {
                item(key = "more:${section.id}", contentType = "more") {
                    ListLink(stringResource(Res.string.sessions_show_more_count, section.chats.size - rows.size)) { folds.showWhole(section) }
                }
            }
        }
        when {
            state.loading -> item(key = "loading") { ListSkeleton() }
            state.error != null -> item(key = "error") {
                ListNotice(
                    stringResource(Res.string.sessions_load_failed_detail, state.error),
                    action = stringResource(Res.string.sessions_try_again),
                    onAction = onRetry,
                )
            }
            sections.isEmpty() -> item(key = "empty") { ListNotice(stringResource(Res.string.sessions_empty)) }
        }
        if (state.loadingMore) item(key = "loading-more") { ListSpinner() }
        if (state.olderByDate && !state.loading) {
            item(key = "older") { ListLink(stringResource(Res.string.sessions_older_by_date)) { onGroupBy(ChatGrouping.Date) } }
        }
    }
}

/** The profiles the list is narrowed to, as the button that opens the menu of them. It stays open: several can be picked. */
@Composable
private fun ProfileFilter(state: AllChatsUiState, faces: ProfileFaces, onPick: (KnownProfile?) -> Unit) {
    var open by remember { mutableStateOf(false) }
    val allWord = stringResource(Res.string.sessions_all_profiles)
    // The counts are of what the list goes back to; by date that is as far as it was read so far, which says nothing.
    val counts = remember(state.chats, state.groupBy) {
        if (state.groupBy == ChatGrouping.Date) emptyMap() else state.chats.groupingBy { it.owner.profile.name }.eachCount()
    }
    DropdownMenu(
        expanded = open,
        onExpandedChange = { open = it },
        alignment = AnchorAlignment.Start,
        maxHeight = PROJECT_MENU_MAX_HEIGHT,
        items = {
            MenuChoice(
                allWord,
                Lucide.Users,
                selected = state.picked.isEmpty(),
                onClick = { onPick(null) },
                count = state.chats.size.takeIf { counts.isNotEmpty() && state.partlyRead.isEmpty() },
            )
            ProfileChoices(
                state.shown,
                face = { profile, size -> faces.Face(profile, size) },
                isPicked = { it.name in state.picked },
                onPick = onPick,
                closes = false,
                count = { profile -> counts[profile.name].takeUnless { profile.name in state.partlyRead } },
            )
        },
    ) {
        val picked = state.shown.filter { it.name in state.picked }
        MenuPill(
            picked.joinToString { it.label }.ifEmpty { allWord },
            open,
            onClickLabel = stringResource(Res.string.sessions_choose_profiles),
            onClick = { open = !open },
        ) { tint ->
            val only = picked.singleOrNull()
            if (only != null) faces.Face(only, 16.dp)
            else UnstyledIcon(Lucide.Users, contentDescription = null, tint = tint, modifier = Modifier.size(14.dp))
        }
    }
}

/** [profiles] as choices of a menu, each with its face. */
@Composable
internal fun DropdownMenuPanelScope.ProfileChoices(
    profiles: List<KnownProfile>,
    face: @Composable (KnownProfile, Dp) -> Unit,
    isPicked: (KnownProfile) -> Boolean,
    onPick: (KnownProfile) -> Unit,
    closes: Boolean = true,
    count: (KnownProfile) -> Int? = { null },
) = profiles.forEach { profile ->
    MenuChoice(
        profile.label,
        leading = { size -> face(profile, size) },
        selected = isPicked(profile),
        onClick = { onPick(profile) },
        count = count(profile),
        closes = closes,
    )
}

/** The list drawn from [initial] alone, for previews and tests: it groups, narrows and folds for real. */
@Composable
internal fun AllChatsSample(initial: AllChatsUiState, nowMillis: Long, isSelected: (OwnedChat) -> Boolean = { false }) {
    var state by remember(initial) { mutableStateOf(initial) }
    val faces = rememberProfileFaces(state.profiles, emptyList(), emptyMap())
    AllChatsList(
        state,
        sections = remember(state) { sectionsOf(state.narrowed, state.groupBy, nowMillis, state.partlyRead) },
        folds = remember { GroupFolds() },
        faces = faces,
        row = { chat -> AllChatsRow(chat, state.groupBy, faces, selected = isSelected(chat), onClick = {}, onActions = {}) },
        onGroupBy = { state = state.copy(groupBy = it) },
        onPick = { state = state.copy(picked = state.picked.picking(it, state.shown)) },
        onLoadMore = {},
        onRetry = {},
    )
}

/** One chat, with its profile's face; under that profile's own label ([by] is by profile) it needs none. */
@Composable
private fun AllChatsRow(
    chat: OwnedChat,
    by: ChatGrouping?,
    faces: ProfileFaces,
    selected: Boolean,
    onClick: () -> Unit,
    onActions: () -> Unit,
    menu: (() -> List<RowMenuItem>)? = null,
    modifier: Modifier = Modifier,
) = SessionRow(
    chat.session,
    selected = selected,
    // A search's results, which aren't grouped, show what was found.
    showSnippet = by == null,
    status = chat.status,
    draft = chat.draft,
    onClick = onClick,
    onActions = onActions,
    menu = menu,
    modifier = modifier,
    face = if (by == ChatGrouping.Profile) null else ({ faces.Face(chat.owner.profile, if (isDesktop) 20.dp else 26.dp) }),
    place = chat.place(by),
)

@Composable
private fun ChatRows(chats: List<OwnedChat>, row: @Composable (OwnedChat) -> Unit) {
    ScrolledList(remember(chats.firstOrNull()?.key) { LazyListState() }) {
        items(chats, key = { it.key }, contentType = { "chat" }) { row(it) }
    }
}

@Composable
private fun ScrolledList(state: LazyListState, content: LazyListScope.() -> Unit) {
    Box(Modifier.fillMaxSize()) {
        LazyColumn(
            state = state,
            modifier = Modifier.fillMaxSize().arrowFocus(),
            // Room to scroll the last rows out from under the floating footer.
            contentPadding = PaddingValues(start = 8.dp, end = 8.dp, bottom = LocalFooterInset.current),
            content = content,
        )
        VerticalScrollbar(state, Modifier.align(Alignment.TopEnd).fillMaxHeight().padding(top = 2.dp, bottom = LocalFooterInset.current, end = 1.dp))
    }
}

/** A line of the list that leads to more chats. */
@Composable
private fun ListLink(text: String, onClick: () -> Unit) {
    Box(
        Modifier
            .fillMaxWidth()
            .heightIn(min = MinTouchTarget)
            .clip(RoundedCornerShape(Theme[radii][radiusSmall]))
            .handCursor()
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 10.dp),
        contentAlignment = Alignment.CenterStart,
    ) {
        Text(text, style = Theme[typography][label], color = Theme[colors][textSecondary])
    }
}

/** How often a list that stays open puts its rows in order again. */
private const val REORDER_EVERY_MS = 60_000L

/** From this width on there is room to name the choice beside its four options. */
private val GROUP_BY_NAMED_FROM = 330.dp

/** How the list of all profiles is ordered, the runs it shows besides the chats, and which profiles are in it. */
@Composable
internal fun AllChatsSheet(
    visible: Boolean,
    state: AllChatsUiState,
    faces: ProfileFaces,
    /** Whether [KnownProfile]s can be hidden: the gateway has to have said which ones are. */
    canHide: Boolean,
    /** Why a profile couldn't be hidden, or shown again. */
    problem: String?,
    onDismiss: () -> Unit,
    onSort: (ChatSort) -> Unit,
    onRuns: (SessionListFilter, Boolean) -> Unit,
    onHide: (KnownProfile, Boolean) -> Unit,
    onReset: () -> Unit,
) {
    BottomSheet(visible = visible, onDismiss = onDismiss) {
        SheetHeader(stringResource(Res.string.sessions_filter_sort))
        // Above what scrolls, as the switch it is about can be anywhere in a long list.
        problem?.let {
            Text(it, style = Theme[typography][bodySmall], color = Theme[colors][danger], modifier = Modifier.padding(horizontal = 18.dp).padding(bottom = 8.dp))
        }
        Column(Modifier.weight(1f, fill = false).verticalScrollWithBar().padding(horizontal = 18.dp).padding(bottom = 12.dp)) {
            FilterGroup(stringResource(Res.string.sessions_sort_by)) {
                ChatSort.entries.forEach { option -> Chip(stringResource(option.label), selected = state.sort == option, onClick = { onSort(option) }) }
            }
            SheetGroup(stringResource(Res.string.sessions_also_show)) {
                RUN_FILTERS.forEach { filter ->
                    FilterSwitch(stringResource(filter.runsLabel), filter in state.runs, { onRuns(filter, it) })
                }
            }
            if (canHide) {
                SheetGroup(stringResource(Res.string.sessions_profiles_in_list), stringResource(Res.string.sessions_profiles_in_list_detail)) {
                    state.profiles.forEach { profile ->
                        FilterSwitch(profile.label, !profile.hidden, { onHide(profile, !it) }, leading = { faces.Face(profile, 22.dp) })
                    }
                }
            }
            if (state.sort != ChatSort.Recent || state.runs.isNotEmpty()) {
                Button(
                    stringResource(Res.string.sessions_filter_reset),
                    onClick = onReset,
                    variant = ButtonVariant.Secondary,
                    modifier = Modifier.padding(top = 8.dp),
                )
            }
        }
    }
}

@Composable
private fun SheetGroup(title: String, detail: String? = null, content: @Composable () -> Unit) {
    Column(Modifier.fillMaxWidth().padding(top = 14.dp)) {
        Text(title, style = Theme[typography][caption], color = Theme[colors][textSecondary])
        detail?.let { Text(it, style = Theme[typography][caption], color = Theme[colors][textTertiary], modifier = Modifier.padding(top = 2.dp)) }
        content()
    }
}

private val SessionListFilter.runsLabel
    get() = when (this) {
        SessionListFilter.ScheduledRuns -> Res.string.sessions_runs_scheduled
        SessionListFilter.WebhookRuns -> Res.string.sessions_runs_webhook
        SessionListFilter.KanbanRuns -> Res.string.sessions_runs_kanban
        else -> Res.string.sessions_runs_agent
    }
