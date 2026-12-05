package dev.hermeskotlin.ui.sessions

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.composables.icons.lucide.Check
import com.composables.icons.lucide.ChevronRight
import com.composables.icons.lucide.CloudOff
import com.composables.icons.lucide.FileCode
import com.composables.icons.lucide.FileText
import com.composables.icons.lucide.Lucide
import com.composables.icons.lucide.RefreshCw
import com.composables.icons.lucide.Search
import com.composables.icons.lucide.ShieldAlert
import com.composables.icons.lucide.ShieldCheck
import com.composables.icons.lucide.TriangleAlert
import com.composeunstyled.Text
import com.composeunstyled.UnstyledIcon
import com.composeunstyled.theme.Theme
import dev.hermeskotlin.core.capabilities.HubFinding
import dev.hermeskotlin.core.capabilities.HubScan
import dev.hermeskotlin.core.capabilities.HubSkill
import dev.hermeskotlin.core.gateway.SavedGateway
import dev.hermeskotlin.designsystem.accentSoft
import dev.hermeskotlin.designsystem.accentText
import dev.hermeskotlin.designsystem.bodySmall
import dev.hermeskotlin.designsystem.caption
import dev.hermeskotlin.designsystem.code
import dev.hermeskotlin.designsystem.colors
import dev.hermeskotlin.designsystem.components.BottomSheet
import dev.hermeskotlin.designsystem.components.Button
import dev.hermeskotlin.designsystem.components.ButtonSize
import dev.hermeskotlin.designsystem.components.ButtonVariant
import dev.hermeskotlin.designsystem.components.MarkdownText
import dev.hermeskotlin.designsystem.components.ScrollbarBox
import dev.hermeskotlin.designsystem.components.SheetHeader
import dev.hermeskotlin.designsystem.components.TextField
import dev.hermeskotlin.designsystem.components.handCursor
import dev.hermeskotlin.designsystem.components.verticalScrollWithBar
import dev.hermeskotlin.designsystem.danger
import dev.hermeskotlin.designsystem.dangerSoft
import dev.hermeskotlin.designsystem.eyebrow
import dev.hermeskotlin.designsystem.label
import dev.hermeskotlin.designsystem.radii
import dev.hermeskotlin.designsystem.radiusLarge
import dev.hermeskotlin.designsystem.radiusMedium
import dev.hermeskotlin.designsystem.radiusSmall
import dev.hermeskotlin.designsystem.radiusXSmall
import dev.hermeskotlin.designsystem.stroke
import dev.hermeskotlin.designsystem.success
import dev.hermeskotlin.designsystem.successSoft
import dev.hermeskotlin.designsystem.surface
import dev.hermeskotlin.designsystem.surface2
import dev.hermeskotlin.designsystem.surface3
import dev.hermeskotlin.designsystem.text
import dev.hermeskotlin.designsystem.textSecondary
import dev.hermeskotlin.designsystem.textTertiary
import dev.hermeskotlin.designsystem.typography
import dev.hermeskotlin.designsystem.warning
import dev.hermeskotlin.designsystem.warningSoft
import dev.hermeskotlin.ui.CopyableOnDesktop
import dev.hermeskotlin.ui.PageRowHeight
import dev.hermeskotlin.ui.PlatformBackHandler
import dev.hermeskotlin.ui.components.EmptyState
import dev.hermeskotlin.ui.components.ListSkeleton
import dev.hermeskotlin.ui.resources.*
import org.jetbrains.compose.resources.stringResource

/** Browse, search and install skills from the hub, into [profile]'s skills; [profileLabel] is how the subtitle names it. */
@Composable
internal fun SkillsHubPage(
    gateway: SavedGateway,
    profile: String?,
    profileLabel: String?,
    onBack: () -> Unit,
    onSessionExpired: () -> Unit,
    viewModel: SkillsHubViewModel,
) {
    val state = viewModel.state.collectAsStateWithLifecycle().value
    // CapabilitiesPage binds the view model and wires onSkillsChanged; bind again only so the
    // load below never runs ahead of a binding change (it does nothing when already bound).
    LaunchedEffect(gateway, profile) {
        viewModel.bind(gateway, profile)
        viewModel.openHub()
    }
    // Back leaves an open skill for the lists before it leaves the hub.
    PlatformBackHandler(enabled = state.detail != null) { viewModel.closeDetail() }
    // The search field stays composed under an open skill; it must not keep the keyboard and the typing.
    val focus = LocalFocusManager.current
    val detailOpen = state.detail != null
    LaunchedEffect(detailOpen) { if (detailOpen) focus.clearFocus() }
    // Whichever way the page leaves, its sheets go with it.
    DisposableEffect(viewModel) { onDispose { viewModel.closeHub() } }
    // The view model debounces; the page only reports what was typed.
    LaunchedEffect(viewModel) { snapshotFlow { viewModel.query.text.toString() }.collect { viewModel.search(it) } }
    LaunchedEffect(state.sessionExpired) {
        if (state.sessionExpired) {
            viewModel.consumeSessionExpired()
            onSessionExpired()
        }
    }
    val into = profileLabel ?: profile
    SkillsHubView(
        state,
        viewModel.query,
        viewModel,
        onBack,
        subtitle = if (into != null) stringResource(Res.string.sessions_hub_installs_into, into) else stringResource(Res.string.sessions_hub_installs_into_main),
    )
}

@Composable
internal fun SkillsHubView(
    state: SkillsHubUiState,
    query: TextFieldState,
    actions: SkillsHubActions,
    onBack: () -> Unit,
    subtitle: String,
) {
    Column(Modifier.fillMaxSize()) {
        Box(Modifier.weight(1f).fillMaxWidth()) {
            // An open skill is a page over the lists; they stay composed (hidden) so they keep their scroll.
            HubBrowse(state, query, actions, onBack, subtitle, Modifier.fillMaxSize().then(if (state.detail != null) Modifier.alpha(0f).clearAndSetSemantics { } else Modifier))
            // Swallows taps on its gaps, so none reaches the hidden lists.
            state.detail?.let { HubDetailPage(it, state, actions, Modifier.fillMaxSize().pointerInput(Unit) { detectTapGestures { } }) }
        }
        // Above the sidebar's New chat button, as on the Capabilities page.
        state.message?.let { MessageBanner(it.text(), onDismiss = actions::dismissMessage, modifier = Modifier.padding(bottom = 96.dp)) }
    }
    HubConfirmSheet(state.confirm, actions)
}

/** The hub's header, search and lists. */
@Composable
private fun HubBrowse(state: SkillsHubUiState, query: TextFieldState, actions: SkillsHubActions, onBack: () -> Unit, subtitle: String, modifier: Modifier) {
    Column(modifier) {
        SubpageHeader(
            stringResource(Res.string.sessions_hub_title),
            onBack = onBack,
            subtitle = subtitle,
            actions = {
                if (!state.unsupported) {
                    Button(
                        stringResource(Res.string.sessions_hub_update_all),
                        onClick = actions::updateAll,
                        variant = ButtonVariant.Ghost,
                        size = ButtonSize.Small,
                        loading = UPDATE_ALL in state.running,
                    )
                }
            },
        )
        Box(Modifier.weight(1f).fillMaxWidth()) {
            when {
                state.unsupported -> Box(Modifier.fillMaxSize().padding(12.dp)) { ListNotice(stringResource(Res.string.sessions_hub_unsupported)) }
                else -> Column(Modifier.fillMaxSize()) {
                    TextField(
                        state = query,
                        placeholder = stringResource(Res.string.sessions_hub_search),
                        leadingIcon = Lucide.Search,
                        clearable = true,
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                        modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 8.dp),
                    )
                    Box(Modifier.weight(1f).fillMaxWidth()) { HubLists(state, actions) }
                }
            }
        }
    }
}

@Composable
private fun HubLists(state: SkillsHubUiState, actions: SkillsHubActions) {
    val results = state.results
    when {
        results != null -> {
            val found = results.items
            when {
                found == null && results.error != null -> HubError(results.error, actions::refresh)
                found == null -> ListSkeleton()
                else -> {
                    val listState = rememberLazyListState()
                    ScrollbarBox(listState, Modifier.fillMaxSize()) {
                        LazyColumn(Modifier.fillMaxSize(), state = listState, contentPadding = HubPadding) {
                            if (state.timedOut.isNotEmpty()) item(key = "timeout") { Hint(stringResource(Res.string.sessions_hub_timed_out, state.timedOut.joinToString())) }
                            if (found.isEmpty()) item(key = "none") { Hint(stringResource(Res.string.sessions_hub_no_match)) }
                            else item(key = "results") { HubRows(found, state, actions) }
                        }
                    }
                }
            }
        }
        state.featured.items == null && state.official.items == null ->
            if (state.featured.error != null && state.official.error != null) HubError(state.featured.error, actions::refresh) else ListSkeleton()
        else -> {
            val listState = rememberLazyListState()
            ScrollbarBox(listState, Modifier.fillMaxSize()) {
                LazyColumn(Modifier.fillMaxSize(), state = listState, contentPadding = HubPadding) {
                    val featured = state.featured.items.orEmpty()
                    if (featured.isNotEmpty()) {
                        item(key = "h-featured") { HubHeading(stringResource(Res.string.sessions_hub_featured), count = featured.size) }
                        item(key = "featured") { HubRows(featured, state, actions) }
                    } else if (state.featured.error != null) {
                        item(key = "h-featured") { HubHeading(stringResource(Res.string.sessions_hub_featured)) }
                        item(key = "featured-error") { Hint(state.featured.error) }
                        item(key = "featured-retry") {
                            Button(stringResource(Res.string.sessions_try_again), onClick = actions::refresh, variant = ButtonVariant.Secondary, size = ButtonSize.Small, leadingIcon = Lucide.RefreshCw, modifier = Modifier.padding(start = 2.dp, bottom = 8.dp))
                        }
                    }
                    val official = state.official.items
                    item(key = "h-official") { HubHeading(stringResource(Res.string.sessions_hub_official), count = official?.size?.takeIf { it > 0 }) }
                    when {
                        official == null && state.official.error != null -> {
                            item(key = "official-error") { Hint(state.official.error) }
                            item(key = "official-retry") {
                                Button(stringResource(Res.string.sessions_try_again), onClick = actions::refresh, variant = ButtonVariant.Secondary, size = ButtonSize.Small, leadingIcon = Lucide.RefreshCw, modifier = Modifier.padding(start = 2.dp, bottom = 8.dp))
                            }
                        }
                        official == null -> item(key = "official-loading") { Hint(stringResource(Res.string.sessions_loading)) }
                        official.isEmpty() -> item(key = "official-none") { Hint(stringResource(Res.string.sessions_hub_official_empty)) }
                        else -> officialGroups(official).forEach { (category, inGroup) ->
                            item(key = "c-$category") {
                                HubSubheading(
                                    label = if (category == OTHER_CATEGORY) stringResource(Res.string.sessions_skills_other) else category.replaceFirstChar { it.uppercase() },
                                    count = inGroup.size,
                                )
                            }
                            item(key = "g-$category") { HubRows(inGroup, state, actions) }
                        }
                    }
                }
            }
        }
    }
}

/** The official catalog by category, uncategorised ones last as "other". */
internal fun officialGroups(skills: List<HubSkill>): Map<String, List<HubSkill>> =
    skills
        .groupBy { it.category?.trim()?.lowercase()?.takeIf(String::isNotEmpty) ?: OTHER_CATEGORY }
        .toSortedMap(compareBy<String> { it == OTHER_CATEGORY }.thenBy { it })

private val HubPadding = PaddingValues(start = 14.dp, end = 14.dp, top = 4.dp, bottom = 32.dp)

@Composable
private fun HubError(message: String, onRetry: () -> Unit) =
    EmptyState(Lucide.CloudOff, stringResource(Res.string.sessions_couldnt_load), message, error = true) {
        Button(stringResource(Res.string.sessions_try_again), onClick = onRetry, variant = ButtonVariant.Secondary, leadingIcon = Lucide.RefreshCw)
    }

/** A top-level section's heading with an optional count pill and trailing hairline, read as written. */
@Composable
private fun HubHeading(label: String, count: Int? = null) {
    Row(
        Modifier
            .fillMaxWidth()
            .padding(start = 4.dp, end = 4.dp, top = 16.dp, bottom = 6.dp)
            .semantics(mergeDescendants = true) {
                heading()
                contentDescription = label
            },
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            label.uppercase(),
            style = Theme[typography][eyebrow],
            color = Theme[colors][textTertiary],
        )
        if (count != null) {
            Text(
                count.toString(),
                style = Theme[typography][code].copy(fontSize = 10.5.sp, fontWeight = FontWeight.Medium),
                color = Theme[colors][textSecondary],
                modifier = Modifier
                    .background(Theme[colors][surface3], CircleShape)
                    .padding(horizontal = 6.dp, vertical = 1.dp),
            )
        }
        Box(Modifier.weight(1f).height(1.dp).background(Theme[colors][stroke]))
    }
}

/** A category sub-heading under Official: quieter than [HubHeading] so the two levels stay distinct. */
@Composable
private fun HubSubheading(label: String, count: Int) {
    Row(
        Modifier
            .fillMaxWidth()
            .padding(start = 6.dp, end = 6.dp, top = 8.dp, bottom = 5.dp)
            .semantics(mergeDescendants = true) {
                heading()
                contentDescription = label
            },
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            label,
            style = Theme[typography][bodySmall].copy(fontSize = 12.5.sp, fontWeight = FontWeight.Medium),
            color = Theme[colors][textSecondary],
        )
        Text(
            count.toString(),
            style = Theme[typography][code].copy(fontSize = 11.sp),
            color = Theme[colors][textTertiary],
        )
    }
}

@Composable
private fun HubRows(skills: List<HubSkill>, state: SkillsHubUiState, actions: SkillsHubActions) {
    RowCard(skills, key = { it.installKey }) { skill ->
        val installed = skill.installKey in state.installed
        Row(
            Modifier
                .fillMaxWidth()
                .heightIn(min = PageRowHeight)
                .handCursor()
                .clickable { actions.open(skill) }
                .padding(start = 14.dp, end = 12.dp, top = 12.dp, bottom = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                    itemVerticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        skill.name,
                        style = Theme[typography][code].copy(fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold),
                        color = Theme[colors][text],
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    skill.trustLevel.takeIf { it.isNotBlank() }?.let { TrustTag(it) }
                    if (installed) InstalledTag()
                }
                if (skill.description.isNotBlank()) {
                    Text(
                        skill.description,
                        style = Theme[typography][bodySmall].copy(fontSize = 12.5.sp, lineHeight = 17.5.sp),
                        color = Theme[colors][textTertiary],
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            UnstyledIcon(
                Lucide.ChevronRight,
                contentDescription = null,
                tint = Theme[colors][textTertiary],
                modifier = Modifier.size(15.dp),
            )
        }
    }
}

/** Semantic pill for a skill's trust tier: official/trusted/builtin get a soft green tint; community stays quiet. */
@Composable
private fun TrustTag(level: String) {
    val trusted = level.lowercase() in setOf("trusted", "builtin", "official", "verified")
    val bg = Theme[colors][if (trusted) successSoft else surface3]
    val fg = Theme[colors][if (trusted) success else textSecondary]
    Text(
        level,
        style = Theme[typography][caption].copy(fontSize = 10.5.sp, fontWeight = FontWeight.SemiBold),
        color = fg,
        maxLines = 1,
        modifier = Modifier
            .background(bg, CircleShape)
            .padding(horizontal = 7.dp, vertical = 1.dp),
    )
}

/** Accent pill with a check mark for skills already installed in this profile. */
@Composable
private fun InstalledTag() {
    Row(
        Modifier
            .background(Theme[colors][accentSoft], CircleShape)
            .padding(horizontal = 7.dp, vertical = 1.dp),
        horizontalArrangement = Arrangement.spacedBy(3.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        UnstyledIcon(Lucide.Check, contentDescription = null, tint = Theme[colors][accentText], modifier = Modifier.size(10.dp))
        Text(
            stringResource(Res.string.sessions_hub_installed_tag),
            style = Theme[typography][caption].copy(fontSize = 10.5.sp, fontWeight = FontWeight.SemiBold),
            color = Theme[colors][accentText],
            maxLines = 1,
        )
    }
}

/** A skill's page in the hub: its install button, scan, SKILL.md and files. */
@Composable
private fun HubDetailPage(d: HubDetail, state: SkillsHubUiState, actions: SkillsHubActions, modifier: Modifier = Modifier) {
    val skill = d.skill
    val id = skill.installKey
    val installed = id in state.installed
    val blocked = d.scan?.policy == "block"
    Column(modifier) {
        SubpageHeader(
            skill.name,
            onBack = actions::closeDetail,
            subtitle = listOfNotNull(skill.trustLevel.takeIf { it.isNotBlank() }, skill.source.takeIf { it.isNotBlank() }).joinToString(" · ").ifBlank { null },
            actions = {
                when {
                    installed -> Button(
                        stringResource(Res.string.sessions_hub_installed_tag),
                        onClick = {},
                        enabled = false,
                        variant = ButtonVariant.Secondary,
                        size = ButtonSize.Small,
                        leadingIcon = Lucide.Check,
                    )
                    else -> Button(
                        stringResource(Res.string.common_install),
                        onClick = { actions.install(skill) },
                        enabled = !blocked,
                        loading = id in state.running,
                        size = ButtonSize.Small,
                    )
                }
            },
        )
        // Each skill opens at its top.
        key(id) {
            Column(
                Modifier.weight(1f).fillMaxWidth().verticalScrollWithBar().padding(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 32.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                val description = d.preview?.description?.takeIf { it.isNotBlank() } ?: skill.description.takeIf { it.isNotBlank() }
                val tags = d.preview?.tags?.ifEmpty { null } ?: skill.tags
                if (description != null || skill.repo != null || tags.isNotEmpty()) {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        description?.let {
                            Text(it, style = Theme[typography][bodySmall].copy(lineHeight = 19.sp), color = Theme[colors][textSecondary])
                        }
                        skill.repo?.takeIf { it.isNotBlank() }?.let { repo ->
                            Row(
                                Modifier
                                    .clip(RoundedCornerShape(Theme[radii][radiusSmall]))
                                    .background(Theme[colors][surface2])
                                    .border(1.dp, Theme[colors][stroke], RoundedCornerShape(Theme[radii][radiusSmall]))
                                    .padding(horizontal = 8.dp, vertical = 4.dp),
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                UnstyledIcon(Lucide.FileCode, contentDescription = null, tint = Theme[colors][textTertiary], modifier = Modifier.size(12.dp))
                                CopyableOnDesktop {
                                    Text(
                                        repo,
                                        style = Theme[typography][code].copy(fontSize = 11.5.sp),
                                        color = Theme[colors][textSecondary],
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        }
                        if (tags.isNotEmpty()) {
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                tags.forEach { Tag(it, accent = false) }
                            }
                        }
                    }
                }
                if (blocked) {
                    HubCallout(
                        icon = Lucide.ShieldAlert,
                        tone = Theme[colors][danger],
                        soft = Theme[colors][dangerSoft],
                        text = stringResource(Res.string.sessions_hub_blocked_by_scan),
                    )
                }
                d.error?.let {
                    HubCallout(
                        icon = Lucide.TriangleAlert,
                        tone = Theme[colors][danger],
                        soft = Theme[colors][dangerSoft],
                        text = it,
                    )
                }
                d.scanError?.let {
                    HubCallout(
                        icon = Lucide.TriangleAlert,
                        tone = Theme[colors][danger],
                        soft = Theme[colors][dangerSoft],
                        text = it.text(),
                    )
                }
                d.scan?.let { ScanFindings(it, expanded = blocked) }
                when {
                    d.preview != null -> {
                        Box(Modifier.fillMaxWidth().height(1.dp).background(Theme[colors][stroke]))
                        MarkdownText(d.preview.body)
                        if (d.preview.files.isNotEmpty()) {
                            FilesCard(d.preview.files)
                        }
                    }
                    d.error != null -> Unit
                    else -> Text(stringResource(Res.string.sessions_loading), style = Theme[typography][bodySmall], color = Theme[colors][textTertiary])
                }
            }
        }
    }
}

/** Semantic left-accent callout for blocked status or load/scan errors. */
@Composable
private fun HubCallout(icon: ImageVector, tone: Color, soft: Color, text: String) {
    val shape = RoundedCornerShape(Theme[radii][radiusMedium])
    Row(
        Modifier
            .fillMaxWidth()
            .height(IntrinsicSize.Min)
            .clip(shape)
            .background(soft)
            .border(1.dp, tone.copy(alpha = 0.25f), shape),
    ) {
        Box(Modifier.width(3.dp).fillMaxHeight().background(tone))
        Row(
            Modifier.weight(1f).padding(horizontal = 12.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            UnstyledIcon(icon, contentDescription = null, tint = tone, modifier = Modifier.size(15.dp))
            Text(text, style = Theme[typography][bodySmall].copy(fontWeight = FontWeight.Medium), color = tone)
        }
    }
}

private enum class ScanTone { Safe, Caution, Danger }

private fun HubScan.tone(): ScanTone = when {
    policy.equals("block", ignoreCase = true) || verdict.lowercase() in setOf("dangerous", "malicious", "blocked", "unsafe") -> ScanTone.Danger
    verdict.equals("safe", ignoreCase = true) -> ScanTone.Safe
    else -> ScanTone.Caution
}

/** The scan's verdict on a bordered semantic card, with structured findings underneath. */
@Composable
private fun ScanFindings(scan: HubScan, expanded: Boolean) {
    var open by remember(scan) { mutableStateOf(expanded) }
    val toneKind = scan.tone()
    val tone = when (toneKind) {
        ScanTone.Safe -> Theme[colors][success]
        ScanTone.Caution -> Theme[colors][warning]
        ScanTone.Danger -> Theme[colors][danger]
    }
    val soft = when (toneKind) {
        ScanTone.Safe -> Theme[colors][successSoft]
        ScanTone.Caution -> Theme[colors][warningSoft]
        ScanTone.Danger -> Theme[colors][dangerSoft]
    }
    val icon = if (toneKind == ScanTone.Safe) Lucide.ShieldCheck else Lucide.ShieldAlert
    val shape = RoundedCornerShape(Theme[radii][radiusLarge])
    Column(
        Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(Theme[colors][surface])
            .border(1.dp, if (toneKind == ScanTone.Safe) Theme[colors][stroke] else tone.copy(alpha = 0.35f), shape),
    ) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                Modifier.size(28.dp).background(soft, RoundedCornerShape(Theme[radii][radiusSmall])),
                contentAlignment = Alignment.Center,
            ) {
                UnstyledIcon(icon, contentDescription = null, tint = tone, modifier = Modifier.size(15.dp))
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                    itemVerticalAlignment = Alignment.CenterVertically,
                ) {
                    if (scan.verdict.isNotBlank()) {
                        Text(
                            scan.verdict.uppercase(),
                            style = Theme[typography][caption].copy(fontSize = 10.sp, fontWeight = FontWeight.SemiBold),
                            color = tone,
                            modifier = Modifier
                                .background(soft, CircleShape)
                                .padding(horizontal = 7.dp, vertical = 1.dp),
                        )
                    }
                    if (scan.summary.isNotBlank()) {
                        Text(
                            scan.summary,
                            style = Theme[typography][bodySmall].copy(fontSize = 12.5.sp),
                            color = Theme[colors][textSecondary],
                        )
                    }
                }
            }
            if (!open && scan.findings.isNotEmpty()) {
                Button(
                    stringResource(Res.string.sessions_hub_view_scan),
                    onClick = { open = true },
                    variant = ButtonVariant.Outline,
                    size = ButtonSize.Small,
                )
            }
        }
        if (open && scan.findings.isNotEmpty()) {
            Box(Modifier.fillMaxWidth().height(1.dp).background(Theme[colors][stroke]))
            FindingsList(scan.findings)
        }
    }
}

/** Included skill files grouped on a quiet recessed card with mono paths. */
@Composable
private fun FilesCard(files: List<String>) {
    val shape = RoundedCornerShape(Theme[radii][radiusMedium])
    Column(
        Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(Theme[colors][surface2])
            .border(1.dp, Theme[colors][stroke], shape),
    ) {
        files.forEachIndexed { index, path ->
            if (index > 0) Box(Modifier.fillMaxWidth().height(1.dp).background(Theme[colors][stroke]))
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                UnstyledIcon(Lucide.FileText, contentDescription = null, tint = Theme[colors][textTertiary], modifier = Modifier.size(13.dp))
                CopyableOnDesktop {
                    Text(
                        path,
                        style = Theme[typography][code].copy(fontSize = 11.5.sp),
                        color = Theme[colors][textSecondary],
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

/** A community skill the scan didn't clear outright: its findings, and the user's yes or no. */
@Composable
internal fun HubConfirmSheet(scan: HubScan?, actions: SkillsHubActions) {
    var kept by remember { mutableStateOf(scan) }
    if (scan != null) kept = scan
    BottomSheet(visible = scan != null, onDismiss = actions::cancelConfirm) {
        val s = kept ?: return@BottomSheet
        val toneKind = s.tone()
        val tone = if (toneKind == ScanTone.Danger) Theme[colors][danger] else Theme[colors][warning]
        val soft = if (toneKind == ScanTone.Danger) Theme[colors][dangerSoft] else Theme[colors][warningSoft]
        Column(Modifier.heightIn(max = 600.dp).verticalScrollWithBar()) {
            SheetHeader(stringResource(Res.string.sessions_hub_scan_title, s.verdict.replaceFirstChar { it.uppercase() }), s.name.ifBlank { null })
            Column(Modifier.padding(horizontal = 18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                val summaryLines = listOf(s.summary, s.policyReason).filter { it.isNotBlank() }
                if (summaryLines.isNotEmpty()) {
                    HubCallout(
                        icon = Lucide.ShieldAlert,
                        tone = tone,
                        soft = soft,
                        text = summaryLines.joinToString("\n"),
                    )
                }
                if (s.findings.isNotEmpty()) {
                    val shape = RoundedCornerShape(Theme[radii][radiusLarge])
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .clip(shape)
                            .background(Theme[colors][surface2])
                            .border(1.dp, Theme[colors][stroke], shape),
                    ) {
                        FindingsList(s.findings)
                    }
                }
                Box(Modifier.fillMaxWidth().height(1.dp).background(Theme[colors][stroke]))
                Row(Modifier.fillMaxWidth().padding(bottom = 4.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Button(
                        stringResource(Res.string.common_cancel),
                        onClick = actions::cancelConfirm,
                        variant = ButtonVariant.Secondary,
                        modifier = Modifier.weight(1f),
                    )
                    Button(
                        stringResource(Res.string.sessions_hub_install_anyway),
                        onClick = actions::confirmInstall,
                        variant = ButtonVariant.Danger,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
    }
}

@Composable
private fun FindingsList(findings: List<HubFinding>) {
    Column(Modifier.fillMaxWidth()) {
        findings.forEachIndexed { index, finding ->
            if (index > 0) Box(Modifier.fillMaxWidth().height(1.dp).background(Theme[colors][stroke]))
            FindingRow(finding)
        }
    }
}

@Composable
private fun FindingRow(f: HubFinding) {
    val sev = f.severity.lowercase()
    val (bg, fg) = when (sev) {
        "high", "critical", "severe" -> Theme[colors][dangerSoft] to Theme[colors][danger]
        "medium", "moderate", "warn", "warning" -> Theme[colors][warningSoft] to Theme[colors][warning]
        else -> Theme[colors][surface3] to Theme[colors][textSecondary]
    }
    Column(
        Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
            itemVerticalAlignment = Alignment.CenterVertically,
        ) {
            if (f.severity.isNotBlank()) {
                Text(
                    f.severity.uppercase(),
                    style = Theme[typography][caption].copy(fontSize = 10.sp, fontWeight = FontWeight.SemiBold),
                    color = fg,
                    modifier = Modifier
                        .background(bg, CircleShape)
                        .padding(horizontal = 6.dp, vertical = 1.dp),
                )
            }
            if (f.file.isNotBlank()) {
                val loc = if (f.line > 0) "${f.file}:${f.line}" else f.file
                CopyableOnDesktop {
                    Text(
                        loc,
                        style = Theme[typography][code].copy(fontSize = 11.sp),
                        color = Theme[colors][textSecondary],
                        modifier = Modifier
                            .background(Theme[colors][surface3], RoundedCornerShape(Theme[radii][radiusXSmall]))
                            .padding(horizontal = 6.dp, vertical = 1.dp),
                    )
                }
            }
        }
        if (f.description.isNotBlank()) {
            Text(
                f.description,
                style = Theme[typography][bodySmall].copy(fontSize = 12.5.sp, lineHeight = 17.5.sp),
                color = Theme[colors][text],
            )
        }
    }
}
