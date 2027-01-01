package dev.hermeskotlin.ui.sessions

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.indication
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.shadow.Shadow
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.composables.icons.lucide.Bot
import com.composables.icons.lucide.ChevronRight
import com.composables.icons.lucide.LayoutGrid
import com.composables.icons.lucide.Lucide
import com.composables.icons.lucide.MessagesSquare
import com.composables.icons.lucide.SquarePen
import com.composeunstyled.Text
import com.composeunstyled.UnstyledIcon
import com.composeunstyled.theme.Theme
import dev.hermeskotlin.core.projects.Project
import dev.hermeskotlin.designsystem.accent
import dev.hermeskotlin.designsystem.accentSoft
import dev.hermeskotlin.designsystem.accentText
import dev.hermeskotlin.designsystem.body
import dev.hermeskotlin.designsystem.bodySmall
import dev.hermeskotlin.designsystem.caption
import dev.hermeskotlin.designsystem.code
import dev.hermeskotlin.designsystem.colors
import dev.hermeskotlin.designsystem.components.Chip
import dev.hermeskotlin.designsystem.components.MinTouchTarget
import dev.hermeskotlin.designsystem.components.Spinner
import dev.hermeskotlin.designsystem.components.Tooltip
import dev.hermeskotlin.designsystem.components.glow
import dev.hermeskotlin.designsystem.components.handCursor
import dev.hermeskotlin.designsystem.eyebrow
import dev.hermeskotlin.designsystem.label
import dev.hermeskotlin.designsystem.onAccent
import dev.hermeskotlin.designsystem.radii
import dev.hermeskotlin.designsystem.radiusLarge
import dev.hermeskotlin.designsystem.radiusMedium
import dev.hermeskotlin.designsystem.rememberHoverIndication
import dev.hermeskotlin.designsystem.sidebar as sidebarColor
import dev.hermeskotlin.designsystem.stroke
import dev.hermeskotlin.designsystem.surface2
import dev.hermeskotlin.designsystem.surface3
import dev.hermeskotlin.designsystem.text
import dev.hermeskotlin.designsystem.textMuted
import dev.hermeskotlin.designsystem.textSecondary
import dev.hermeskotlin.designsystem.textTertiary
import dev.hermeskotlin.designsystem.typography
import dev.hermeskotlin.designsystem.warning
import dev.hermeskotlin.designsystem.warningSoft
import dev.hermeskotlin.ui.SidebarPage
import dev.hermeskotlin.ui.arrowFocus
import dev.hermeskotlin.ui.isDesktop
import dev.hermeskotlin.ui.resources.*
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.pluralStringResource
import org.jetbrains.compose.resources.stringResource

/** Primary thumb-zone tabs in the redesigned mobile sidebar. */
internal enum class MobileSidebarTab { Chats, Bots, Hub }

/**
 * Project controls and compact Running / Needs you toggles above the chat list.
 */
@Composable
internal fun MobileContextRow(
    projects: List<Project>,
    selectedProject: Project?,
    onSelectProject: (Project?) -> Unit,
    onNewProject: (() -> Unit)?,
    onProjectOptions: (Project, Rect?) -> Unit,
    attentionFilter: AttentionFilter,
    runningCount: Int,
    needsAttentionCount: Int,
    onSelectAttention: (AttentionFilter) -> Unit,
    projectsAsChips: Boolean = false,
    onMarkAllRead: (() -> Unit)? = null,
) {
    val showProjects = projects.isNotEmpty() || onNewProject != null
    val showNeeds = needsAttentionCount > 0 || attentionFilter == AttentionFilter.NeedsAttention
    val showRunning = runningCount > 0 || attentionFilter == AttentionFilter.Running
    if (!showProjects && !showNeeds && !showRunning) return
    val showStatusPills = showNeeds || showRunning
    // When projects exist alongside status pills, split onto a second compact row so ProjectMenuButton keeps
    // full label width even on 304dp docked foldables and 360dp phones.
    val showDropdown = showProjects && !projectsAsChips
    val splitRows = showDropdown && projects.isNotEmpty() && showStatusPills

    // Keep the action (and its original rows) from the press, not a later recomposition.
    var confirmRead by remember { mutableStateOf<(() -> Unit)?>(null) }
    MarkAllReadDialog(confirmRead) { confirmRead = null }
    val statusPills: @Composable () -> Unit = {
        if (showNeeds) {
            val active = attentionFilter == AttentionFilter.NeedsAttention
            val labelText = stringResource(AttentionFilter.NeedsAttention.label)
            StatusFilterPill(
                count = needsAttentionCount,
                active = active,
                accentColor = Theme[colors][warning],
                activeFill = Theme[colors][warningSoft],
                spokenLabel = if (needsAttentionCount > 0) "$labelText, $needsAttentionCount" else labelText,
                spinning = false,
                onLongClick = onMarkAllRead?.let { action -> { confirmRead = action } },
                onClick = { onSelectAttention(if (active) AttentionFilter.All else AttentionFilter.NeedsAttention) },
            )
        }
        if (showRunning) {
            val active = attentionFilter == AttentionFilter.Running
            val labelText = stringResource(AttentionFilter.Running.label)
            StatusFilterPill(
                count = runningCount,
                active = active,
                accentColor = Theme[colors][accentText],
                activeFill = Theme[colors][accentSoft],
                spokenLabel = if (runningCount > 0) "$labelText, $runningCount" else labelText,
                spinning = true,
                onClick = { onSelectAttention(if (active) AttentionFilter.All else AttentionFilter.Running) },
            )
        }
    }

    Column(
        Modifier
            .fillMaxWidth()
            .padding(start = 6.dp, end = 6.dp, top = 2.dp, bottom = 4.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        if (showProjects && projectsAsChips) {
            ProjectChips(projects, selectedProject, onSelectProject, onNewProject, onProjectOptions)
        }
        if (showDropdown || showStatusPills) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (showDropdown) {
                    if (projects.isEmpty()) {
                        Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                            if (onNewProject != null) {
                                Chip(text = stringResource(Res.string.sessions_new_project), selected = false, onClick = onNewProject)
                            }
                        }
                    } else {
                        ProjectMenuButton(projects, selectedProject, onSelectProject)
                        ProjectActions(selectedProject, onNewProject, onProjectOptions)
                    }
                } else {
                    Spacer(Modifier.weight(1f))
                }
                if (!splitRows) statusPills()
            }
        }
        if (splitRows) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                statusPills()
            }
        }
    }
}

@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
private fun StatusFilterPill(
    count: Int,
    active: Boolean,
    accentColor: Color,
    activeFill: Color,
    spokenLabel: String,
    spinning: Boolean,
    onLongClick: (() -> Unit)? = null,
    onClick: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val shape = CircleShape
    val fill = if (active) activeFill else Theme[colors][surface2]
    val border = if (active) accentColor.copy(alpha = 0.55f) else Theme[colors][stroke]
    Box(
        Modifier
            .widthIn(min = MinTouchTarget)
            .heightIn(min = MinTouchTarget)
            .handCursor()
            .then(if (isDesktop && onLongClick != null) Modifier.onSecondaryPress(onPress = onLongClick) else Modifier)
            .combinedClickable(
                interactionSource = interaction, indication = null, role = Role.Button, onClick = onClick,
                onLongClick = onLongClick,
                onLongClickLabel = if (onLongClick != null) stringResource(Res.string.chat_sessions_mark_all_read_action) else null,
            )
            .semantics {
                selected = active
                contentDescription = spokenLabel
            },
        contentAlignment = Alignment.Center,
    ) {
        Row(
            Modifier
                .heightIn(min = 32.dp)
                .clip(shape)
                .background(fill, shape)
                .border(1.dp, border, shape)
                .indication(interaction, rememberHoverIndication(accentColor))
                .padding(horizontal = 10.dp, vertical = 4.dp)
                .clearAndSetSemantics { },
            horizontalArrangement = Arrangement.spacedBy(5.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (spinning) {
                Spinner(Modifier.size(11.dp), color = accentColor)
            } else {
                Box(Modifier.size(7.dp).background(accentColor, CircleShape))
            }
            Text(
                count.toString(),
                style = Theme[typography][code].copy(fontSize = 12.sp, fontWeight = FontWeight.SemiBold),
                color = if (active) accentColor else Theme[colors][text],
                maxLines = 1,
            )
        }
    }
}

/**
 * Floating bottom dock: a pill housing the primary destinations (Chats, Bots, Hub)
 * beside a circular accent New chat button.
 */
@Composable
internal fun MobileBottomDock(
    tabs: List<MobileSidebarTab>,
    selectedTab: MobileSidebarTab,
    onSelectTab: (MobileSidebarTab) -> Unit,
    botsBadge: Int,
    hubBadge: Int,
    message: Said?,
    onDismissMessage: () -> Unit,
    onNewChat: () -> Unit,
    modifier: Modifier = Modifier,
    tabFocus: Map<MobileSidebarTab, FocusRequester> = remember { MobileSidebarTab.entries.associateWith { FocusRequester() } },
) {
    val ground = Theme[colors][sidebarColor]
    Column(modifier.fillMaxWidth()) {
        Box(Modifier.fillMaxWidth().height(18.dp).background(Brush.verticalGradient(listOf(ground.copy(alpha = 0f), ground))))
        Column(Modifier.fillMaxWidth().background(ground)) {
            if (message != null) {
                MessageBanner(message.text(), onDismiss = onDismissMessage, modifier = Modifier.padding(top = 4.dp, bottom = 8.dp))
            }
            if (tabs.size <= 1) {
                Box(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 6.dp)) {
                    NewChatAccentFab(expanded = true, onClick = onNewChat, modifier = Modifier.fillMaxWidth())
                }
                return@Column
            }
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(start = 12.dp, end = 12.dp, top = 4.dp, bottom = 10.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    Modifier
                        .weight(1f)
                        .height(54.dp)
                        .clip(CircleShape)
                        .background(Theme[colors][surface2], CircleShape)
                        .border(1.dp, Theme[colors][stroke], CircleShape)
                        .padding(3.dp)
                        .onPreviewKeyEvent { event ->
                            if (!isDesktop || event.type != KeyEventType.KeyDown ||
                                event.isAltPressed || event.isCtrlPressed || event.isMetaPressed
                            ) return@onPreviewKeyEvent false
                            val step = when (event.key) {
                                Key.DirectionLeft -> -1
                                Key.DirectionRight -> 1
                                else -> return@onPreviewKeyEvent false
                            }
                            val next = tabs.getOrNull(tabs.indexOf(selectedTab) + step) ?: return@onPreviewKeyEvent false
                            tabFocus.getValue(next).requestFocus()
                            onSelectTab(next)
                            true
                        }
                        .selectableGroup(),
                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    tabs.forEach { tab ->
                        val active = tab == selectedTab
                        val (icon, labelRes, badge, badgeColor) = when (tab) {
                            MobileSidebarTab.Chats -> TabSpec(Lucide.MessagesSquare, Res.string.sessions_mode_chats, 0, Theme[colors][accent])
                            MobileSidebarTab.Bots -> TabSpec(Lucide.Bot, Res.string.sessions_mode_bots, botsBadge, Theme[colors][warning])
                            MobileSidebarTab.Hub -> TabSpec(Lucide.LayoutGrid, Res.string.sessions_tab_hub, hubBadge, Theme[colors][accent])
                        }
                        val label = stringResource(labelRes)
                        var labelClipped by remember(label) { mutableStateOf(false) }
                        Tooltip(label.takeIf { labelClipped }.orEmpty(), Modifier.weight(1f).fillMaxHeight()) {
                            DockTabButton(
                                icon = icon,
                                label = label,
                                active = active,
                                badge = badge,
                                badgeColor = badgeColor,
                                onClick = { onSelectTab(tab) },
                                focus = tabFocus.getValue(tab),
                                onLabelClipped = { labelClipped = it },
                            )
                        }
                    }
                }
                NewChatAccentFab(expanded = false, onClick = onNewChat)
            }
        }
    }
}

private data class TabSpec(
    val icon: ImageVector,
    val labelRes: StringResource,
    val badge: Int,
    val badgeColor: Color,
)

@Composable
private fun DockTabButton(
    icon: ImageVector,
    label: String,
    active: Boolean,
    badge: Int,
    badgeColor: Color,
    onClick: () -> Unit,
    focus: FocusRequester,
    onLabelClipped: (Boolean) -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val fg = Theme[colors][if (active) accentText else textSecondary]
    val pillFill = if (active) Theme[colors][accentSoft] else Color.Transparent
    val spoken = if (badge > 0) "$label, $badge" else label
    Box(
        Modifier
            .fillMaxSize()
            .clip(CircleShape)
            .background(pillFill, CircleShape)
            .handCursor()
            .focusRequester(focus)
            .clickable(interaction, indication = rememberHoverIndication(fg), role = Role.Tab, onClick = onClick)
            .semantics(mergeDescendants = true) {
                selected = active
                contentDescription = spoken
            },
        contentAlignment = Alignment.Center,
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(2.dp, Alignment.CenterVertically),
            modifier = Modifier.clearAndSetSemantics { },
        ) {
            Box(contentAlignment = Alignment.TopEnd) {
                UnstyledIcon(icon, contentDescription = null, tint = fg, modifier = Modifier.size(17.dp))
                if (badge > 0) {
                    Box(
                        Modifier
                            .offset(x = 8.dp, y = (-4).dp)
                            .widthIn(min = 15.dp)
                            .heightIn(min = 15.dp)
                            .background(badgeColor, CircleShape)
                            .padding(horizontal = 4.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            if (badge > 99) "99+" else badge.toString(),
                            style = Theme[typography][code].copy(fontSize = 9.5.sp, fontWeight = FontWeight.Bold),
                            color = Theme[colors][onAccent],
                            maxLines = 1,
                        )
                    }
                }
            }
            Text(
                label,
                style = Theme[typography][caption].copy(
                    fontSize = 10.5.sp,
                    lineHeight = 12.sp,
                    fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium,
                ),
                color = fg,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                onTextLayout = { onLabelClipped(it.isLineEllipsized(0)) },
            )
        }
    }
}

@Composable
private fun NewChatAccentFab(
    expanded: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val interaction = remember { MutableInteractionSource() }
    val fill = Theme[colors][accent]
    val newChatLabel = stringResource(Res.string.sessions_new_chat)
    Box(
        modifier
            .then(if (expanded) Modifier.heightIn(min = MinTouchTarget) else Modifier.size(54.dp))
            .glow(CircleShape, Shadow(radius = 12.dp, color = fill.copy(alpha = 0.38f), offset = DpOffset(0.dp, 3.dp)))
            .clip(CircleShape)
            .background(fill, CircleShape)
            .handCursor()
            .clickable(interaction, indication = rememberHoverIndication(Theme[colors][onAccent]), role = Role.Button, onClick = onClick)
            .semantics { contentDescription = newChatLabel },
        contentAlignment = Alignment.Center,
    ) {
        if (expanded) {
            Row(
                Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                UnstyledIcon(Lucide.SquarePen, contentDescription = null, tint = Theme[colors][onAccent], modifier = Modifier.size(18.dp))
                Text(
                    newChatLabel,
                    style = Theme[typography][body].copy(fontSize = 14.5.sp, fontWeight = FontWeight.SemiBold),
                    color = Theme[colors][onAccent],
                    maxLines = 1,
                )
            }
        } else {
            UnstyledIcon(Lucide.SquarePen, contentDescription = null, tint = Theme[colors][onAccent], modifier = Modifier.size(20.dp))
        }
    }
}

/** One destination row shown on the phone's Hub tab. */
internal data class HubEntry(
    val page: SidebarPage,
    val icon: ImageVector,
    val title: String,
    val subtitle: String,
    val badge: Int = 0,
    val selected: Boolean = false,
    val onClick: () -> Unit,
)

/**
 * Full-height Hub tab for phones: groups sidebar pages into calm Activity and Agent cards so they
 * stop crowding the conversation list while keeping every tool and Inbox unread count one tap away.
 */
@Composable
internal fun MobileHubView(
    entries: List<HubEntry>,
    modifier: Modifier = Modifier,
) {
    val activityPages = setOf(SidebarPage.Inbox, SidebarPage.Scheduled, SidebarPage.Archived)
    val activity = entries.filter { it.page in activityPages }
    val agent = entries.filter { it.page !in activityPages }
    Column(
        modifier
            .fillMaxSize()
            .arrowFocus()
            .verticalScroll(rememberScrollState())
            .padding(start = 14.dp, end = 14.dp, top = 6.dp, bottom = LocalFooterInset.current),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        if (activity.isNotEmpty()) {
            HubGroup(stringResource(Res.string.sessions_hub_activity), activity)
        }
        if (agent.isNotEmpty()) {
            HubGroup(stringResource(Res.string.sessions_hub_agent), agent)
        }
    }
}

@Composable
private fun HubGroup(title: String, entries: List<HubEntry>) {
    val shape = RoundedCornerShape(Theme[radii][radiusLarge])
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(
            title.uppercase(),
            style = Theme[typography][eyebrow],
            color = Theme[colors][textTertiary],
            maxLines = 1,
            modifier = Modifier.padding(start = 6.dp).semantics { heading() },
        )
        Column(
            Modifier
                .fillMaxWidth()
                .clip(shape)
                .background(Theme[colors][surface2], shape)
                .border(1.dp, Theme[colors][stroke], shape),
        ) {
            entries.forEachIndexed { index, entry ->
                HubRow(entry)
                if (index < entries.lastIndex) {
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .padding(start = 60.dp)
                            .height(1.dp)
                            .background(Theme[colors][stroke]),
                    )
                }
            }
        }
    }
}

@Composable
private fun HubRow(entry: HubEntry) {
    val interaction = remember { MutableInteractionSource() }
    val iconShape = RoundedCornerShape(10.dp)
    val highlighted = entry.badge > 0
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 60.dp)
            .background(if (entry.selected) Theme[colors][accentSoft] else Color.Transparent)
            .handCursor()
            .clickable(interaction, indication = rememberHoverIndication(Theme[colors][text]), role = Role.Button, onClick = entry.onClick)
            .semantics { if (entry.selected) selected = true }
            .padding(horizontal = 12.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier
                .size(36.dp)
                .clip(iconShape)
                .background(Theme[colors][if (highlighted) accent else accentSoft], iconShape),
            contentAlignment = Alignment.Center,
        ) {
            UnstyledIcon(
                entry.icon,
                contentDescription = null,
                tint = Theme[colors][if (highlighted) onAccent else accentText],
                modifier = Modifier.size(18.dp),
            )
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
            Text(
                entry.title,
                style = Theme[typography][body].copy(fontSize = 14.5.sp, fontWeight = FontWeight.Medium),
                color = Theme[colors][text],
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                entry.subtitle,
                style = Theme[typography][bodySmall].copy(fontSize = 12.5.sp),
                color = Theme[colors][textTertiary],
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (entry.badge > 0) {
            val unread = pluralStringResource(Res.plurals.sessions_unread_count, entry.badge, entry.badge)
            Text(
                if (entry.badge > 99) "99+" else entry.badge.toString(),
                style = Theme[typography][code].copy(fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold),
                color = Theme[colors][onAccent],
                modifier = Modifier
                    .background(Theme[colors][accent], CircleShape)
                    .padding(horizontal = 7.dp, vertical = 2.dp)
                    .clearAndSetSemantics { contentDescription = unread },
            )
        }
        UnstyledIcon(
            Lucide.ChevronRight,
            contentDescription = null,
            tint = Theme[colors][textMuted],
            modifier = Modifier.size(16.dp),
        )
    }
}

/** Subtitle for each Hub entry, matching the page's purpose in plain words. */
internal fun hubSubtitle(page: SidebarPage): StringResource = when (page) {
    SidebarPage.Inbox -> Res.string.sessions_hub_inbox_detail
    SidebarPage.Scheduled -> Res.string.sessions_hub_scheduled_detail
    SidebarPage.Archived -> Res.string.sessions_hub_archived_detail
    SidebarPage.Capabilities -> Res.string.sessions_hub_capabilities_detail
    SidebarPage.Plugins -> Res.string.sessions_hub_plugins_detail
    SidebarPage.Insights -> Res.string.sessions_hub_insights_detail
    SidebarPage.SubscriptionUsage -> Res.string.sessions_hub_subscription_usage_detail
    SidebarPage.Config -> Res.string.sessions_hub_config_detail
    SidebarPage.Chats -> Res.string.sessions_mode_chats
    SidebarPage.Bots -> Res.string.sessions_mode_bots
}

/** Warm-tinted card that highlights a chat actively waiting on the user at the top of the phone list. */
@Composable
internal fun PriorityWaitingCard(
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    val shape = RoundedCornerShape(Theme[radii][radiusMedium])
    Box(
        modifier
            .fillMaxWidth()
            .padding(vertical = 2.dp)
            .clip(shape)
            .background(Theme[colors][warningSoft], shape)
            .border(1.dp, Theme[colors][warning].copy(alpha = 0.28f), shape),
    ) {
        content()
    }
}
