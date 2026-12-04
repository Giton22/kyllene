package dev.hermeskotlin.ui.components

import dev.hermeskotlin.designsystem.components.handCursor
import dev.hermeskotlin.designsystem.components.OpenModals

import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.ui.draw.clip
import dev.hermeskotlin.designsystem.components.ScrollbarBox
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.geometry.Offset
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import kotlinx.coroutines.launch
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.selection.LocalTextSelectionColors
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.composables.icons.lucide.Lucide
import com.composables.icons.lucide.Search
import com.composables.icons.lucide.X
import com.composeunstyled.DialogPanel
import com.composeunstyled.Scrim
import com.composeunstyled.Text
import com.composeunstyled.TextInput
import com.composeunstyled.UnstyledDialog
import com.composeunstyled.UnstyledIcon
import com.composeunstyled.UnstyledTextField
import com.composeunstyled.theme.Theme
import dev.hermeskotlin.designsystem.accent
import dev.hermeskotlin.designsystem.accentSoft
import dev.hermeskotlin.designsystem.accentText
import dev.hermeskotlin.designsystem.body
import dev.hermeskotlin.designsystem.bodySmall
import dev.hermeskotlin.designsystem.code
import dev.hermeskotlin.designsystem.colors
import dev.hermeskotlin.designsystem.components.SectionLabel
import dev.hermeskotlin.designsystem.radii
import dev.hermeskotlin.designsystem.radiusLarge
import dev.hermeskotlin.designsystem.radiusMedium
import dev.hermeskotlin.designsystem.radiusSmall
import dev.hermeskotlin.designsystem.radiusXSmall
import dev.hermeskotlin.designsystem.rememberHoverIndication
import dev.hermeskotlin.designsystem.stroke
import dev.hermeskotlin.designsystem.surface
import dev.hermeskotlin.designsystem.surface2
import dev.hermeskotlin.designsystem.surfaceElevated
import dev.hermeskotlin.designsystem.text as textColor
import dev.hermeskotlin.designsystem.textSecondary
import dev.hermeskotlin.designsystem.textTertiary
import dev.hermeskotlin.designsystem.typography
import dev.hermeskotlin.ui.resources.*
import org.jetbrains.compose.resources.stringResource

/** One thing the palette can do: [label] under [group], found by it or its [keywords]; [hint] is its shortcut. */
class PaletteItem(
    val group: String,
    val label: String,
    val icon: ImageVector,
    val hint: String? = null,
    val keywords: String = "",
    val run: () -> Unit,
)

/**
 * What [query] finds among [items]: every word of it somewhere in a label or its keywords, ignoring case.
 * Labels that start with the query come first, then ones with a word that does; otherwise the given order
 * stands, so the groups stay together. An empty query finds everything.
 */
fun paletteMatches(query: String, items: List<PaletteItem>): List<PaletteItem> {
    val words = query.trim().lowercase().split(' ').filter { it.isNotEmpty() }
    if (words.isEmpty()) return items
    val q = words.joinToString(" ")
    return items
        .filter { item -> "${item.label} ${item.keywords} ${item.group}".lowercase().let { text -> words.all { it in text } } }
        .sortedBy { item ->
            val label = item.label.lowercase()
            when {
                label.startsWith(q) -> 0
                label.split(' ').any { it.startsWith(words.first()) } -> 1
                else -> 2
            }
        }
}

/**
 * Character ranges in [label] that match any word in [query] (case-insensitive), merged and sorted.
 * Used to highlight matched query terms inside palette rows.
 */
internal fun paletteHighlightRanges(label: String, query: String): List<IntRange> {
    val words = query.trim().lowercase().split(' ').filter { it.isNotEmpty() }.distinct()
    if (words.isEmpty() || label.isEmpty()) return emptyList()
    val lower = label.lowercase()
    // Guard against locale-dependent case folding changing string length.
    if (lower.length != label.length) return emptyList()
    val hits = mutableListOf<IntRange>()
    for (word in words) {
        var from = 0
        while (from < lower.length) {
            val at = lower.indexOf(word, from)
            if (at < 0) break
            hits.add(at until (at + word.length))
            from = at + word.length
        }
    }
    if (hits.isEmpty()) return emptyList()
    hits.sortBy { it.first }
    val merged = mutableListOf(hits.first())
    for (i in 1 until hits.size) {
        val prev = merged.last()
        val cur = hits[i]
        if (cur.first <= prev.last + 1) {
            merged[merged.lastIndex] = prev.first..maxOf(prev.last, cur.last)
        } else {
            merged.add(cur)
        }
    }
    return merged
}

/**
 * Splits a formatted shortcut label into individual keycap tokens:
 * `"Ctrl+Shift+F"` -> `["Ctrl", "Shift", "F"]`, `"⇧⌘F"` -> `["⇧", "⌘", "F"]`, `"Ctrl++"` -> `["Ctrl", "+"]`.
 */
internal fun shortcutKeycaps(hint: String): List<String> {
    val trimmed = hint.trim()
    if (trimmed.isEmpty()) return emptyList()
    if (trimmed == "+") return listOf("+")
    if (trimmed.first() in MAC_MODIFIERS) {
        val result = mutableListOf<String>()
        var i = 0
        while (i < trimmed.length && trimmed[i] in MAC_MODIFIERS) {
            result.add(trimmed[i].toString())
            i++
        }
        val tail = trimmed.substring(i).trim()
        if (tail.isNotEmpty()) result.add(tail)
        return result
    }
    if ('+' in trimmed) {
        val endsWithPlus = trimmed.endsWith("++")
        val body = if (endsWithPlus) trimmed.dropLast(1) else trimmed
        val parts = body.split('+').map { it.trim() }.filter { it.isNotEmpty() }.toMutableList()
        if (endsWithPlus) parts.add("+")
        return parts
    }
    return listOf(trimmed)
}

private val MAC_MODIFIERS = setOf('⌘', '⇧', '⌥', '⌃')

/**
 * Hermes Desktop's Ctrl+K: one field to reach a chat, a page or an action. Up and Down pick, Enter runs,
 * Escape closes. [onSearchAll] adds a last row that searches every chat for what's typed.
 */
@Composable
fun CommandPalette(
    visible: Boolean,
    items: List<PaletteItem>,
    onDismiss: () -> Unit,
    onSearchAll: ((String) -> Unit)? = null,
    /** Starting text in the search field, for previews. */
    initialQuery: String = "",
) {
    val query = remember { TextFieldState(initialQuery) }
    val focus = remember { FocusRequester() }
    var selected by remember { mutableIntStateOf(0) }
    // Whether the arrow keys or typing moved the highlight last: then the pointer takes it back only by moving,
    // not when rows slide under it as the list scrolls or filters.
    var byKeys by remember { mutableStateOf(true) }
    var openedOnce by remember { mutableStateOf(false) }
    LaunchedEffect(visible) {
        if (visible) {
            if (openedOnce) query.clearText()
            openedOnce = true
            selected = 0
            byKeys = true
        }
    }
    // Kept while the panel fades out: its owner passes no items once it's closed.
    var kept by remember { mutableStateOf(items) }
    if (visible) kept = items
    val found by remember(kept) { derivedStateOf { paletteMatches(query.text.toString(), kept) } }
    val typed = query.text.toString().trim()
    val searchGroup = stringResource(Res.string.app_palette_search)
    val searchAll = stringResource(Res.string.app_palette_search_all, typed)
    val rows = if (onSearchAll != null && typed.isNotEmpty()) {
        found + PaletteItem(searchGroup, searchAll, Lucide.Search) { onSearchAll(typed) }
    } else {
        found
    }
    val list = rememberLazyListState()
    // Each new query, and each opening, starts at its best match, at the top of the list.
    LaunchedEffect(typed, visible) {
        // Not on closing: the list holds still while it fades out.
        if (!visible) return@LaunchedEffect
        selected = 0
        byKeys = true
        list.scrollToItem(0)
    }
    // The list can also shrink while it's open (a chat deleted elsewhere): the highlight stays on a row.
    LaunchedEffect(rows.size) { selected = selected.coerceIn(0, (rows.size - 1).coerceAtLeast(0)) }
    val scope = rememberCoroutineScope()
    // The arrow keys bring their row into view, only as far as it takes; the pointer picks what it rests on and never scrolls.
    fun pick(index: Int) {
        selected = index
        byKeys = true
        scope.launch { list.reveal(index) }
    }
    fun run(item: PaletteItem) {
        onDismiss()
        item.run()
    }

    OpenModals.Count(visible)
    UnstyledDialog(
        visible = visible,
        onDismissRequest = onDismiss,
        overlay = { Scrim(scrimColor = Color.Black.copy(alpha = 0.35f), enter = fadeIn(), exit = fadeOut()) },
    ) {
        Box(Modifier.fillMaxSize().padding(horizontal = 24.dp, vertical = 72.dp), contentAlignment = Alignment.TopCenter) {
            DialogPanel(
                paneTitle = stringResource(Res.string.app_palette_title),
                enter = fadeIn() + scaleIn(initialScale = 0.97f),
                exit = fadeOut() + scaleOut(targetScale = 0.97f),
                modifier = Modifier.widthIn(max = 600.dp).fillMaxWidth(),
            ) {
                val shape = RoundedCornerShape(Theme[radii][radiusLarge])
                Column(
                    Modifier
                        .fillMaxWidth()
                        .clip(shape)
                        .background(Theme[colors][surfaceElevated], shape)
                        .border(1.dp, Theme[colors][stroke], shape),
                ) {
                    Row(
                        Modifier.padding(horizontal = 16.dp, vertical = 13.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        UnstyledIcon(
                            Lucide.Search,
                            contentDescription = null,
                            tint = if (typed.isNotEmpty()) Theme[colors][accentText] else Theme[colors][textTertiary],
                            modifier = Modifier.size(18.dp),
                        )
                        LaunchedEffect(visible) { if (visible) focus.requestFocus() }
                        UnstyledTextField(
                            state = query,
                            textStyle = Theme[typography][body],
                            textColor = Theme[colors][textColor],
                            cursorBrush = SolidColor(Theme[colors][accent]),
                            selectionColors = LocalTextSelectionColors.current,
                            lineLimits = TextFieldLineLimits.SingleLine,
                            modifier = Modifier
                                .weight(1f)
                                .focusRequester(focus)
                                .onPreviewKeyEvent { event ->
                                    if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                                    when (event.key) {
                                        Key.DirectionDown -> true.also { if (rows.isNotEmpty()) pick((selected + 1) % rows.size) }
                                        Key.DirectionUp -> true.also { if (rows.isNotEmpty()) pick((selected - 1 + rows.size) % rows.size) }
                                        Key.Enter, Key.NumPadEnter -> true.also { rows.getOrNull(selected)?.let(::run) }
                                        Key.Escape -> true.also { onDismiss() }
                                        else -> false
                                    }
                                },
                        ) {
                            TextInput(placeholder = {
                                Text(
                                    stringResource(Res.string.app_palette_placeholder),
                                    style = Theme[typography][body],
                                    color = Theme[colors][textTertiary],
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            })
                        }
                        if (query.text.isNotEmpty()) {
                            Box(
                                Modifier
                                    .size(22.dp)
                                    .clip(CircleShape)
                                    .background(Theme[colors][surface2])
                                    .handCursor()
                                    .clickable(
                                        interactionSource = remember { MutableInteractionSource() },
                                        indication = rememberHoverIndication(Theme[colors][textSecondary], CircleShape),
                                        role = Role.Button,
                                    ) {
                                        query.clearText()
                                        runCatching { focus.requestFocus() }
                                    },
                                contentAlignment = Alignment.Center,
                            ) {
                                UnstyledIcon(
                                    Lucide.X,
                                    contentDescription = stringResource(Res.string.app_clear),
                                    tint = Theme[colors][textSecondary],
                                    modifier = Modifier.size(12.dp),
                                )
                            }
                        }
                        Keycap(
                            text = "Esc",
                            emphasized = false,
                            onClick = onDismiss,
                            contentDescription = stringResource(Res.string.app_dismiss),
                        )
                    }
                    Box(Modifier.fillMaxWidth().height(1.dp).background(Theme[colors][stroke]))
                    if (rows.isEmpty()) {
                        Column(
                            Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 32.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Box(
                                Modifier
                                    .size(36.dp)
                                    .background(Theme[colors][surface2], RoundedCornerShape(Theme[radii][radiusMedium])),
                                contentAlignment = Alignment.Center,
                            ) {
                                UnstyledIcon(Lucide.Search, contentDescription = null, tint = Theme[colors][textTertiary], modifier = Modifier.size(16.dp))
                            }
                            Text(
                                stringResource(Res.string.app_palette_nothing),
                                style = Theme[typography][bodySmall],
                                color = Theme[colors][textTertiary],
                            )
                        }
                    } else {
                        ScrollbarBox(
                            list,
                            // The panel doesn't scroll, so a new place on it is the pointer really moving.
                            Modifier
                                .fillMaxWidth()
                                .weight(1f, fill = false)
                                .pointerInput(Unit) {
                                var last: Offset? = null
                                awaitPointerEventScope {
                                    while (true) {
                                        val at = awaitPointerEvent(PointerEventPass.Initial).changes.firstOrNull()?.position ?: continue
                                        if (last != null && at != last) byKeys = false
                                        last = at
                                    }
                                }
                            },
                        ) {
                            LazyColumn(
                                Modifier.fillMaxWidth().heightIn(max = 420.dp),
                                state = list,
                                contentPadding = PaddingValues(start = 8.dp, end = 14.dp, top = 6.dp, bottom = 8.dp),
                            ) {
                                itemsIndexed(rows) { index, item ->
                                    val newGroup = index == 0 || rows[index - 1].group != item.group
                                    if (newGroup) {
                                        if (index > 0) {
                                            Box(
                                                Modifier
                                                    .fillMaxWidth()
                                                    .padding(start = 8.dp, end = 8.dp, top = 8.dp, bottom = 4.dp)
                                                    .height(1.dp)
                                                    .background(Theme[colors][stroke]),
                                            )
                                        }
                                        SectionLabel(
                                            item.group,
                                            Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                                        )
                                    }
                                    PaletteRow(
                                        item = item,
                                        query = typed,
                                        selected = index == selected,
                                        onHover = { if (!byKeys) selected = index },
                                        onClick = { run(item) },
                                    )
                                }
                            }
                        }
                    }
                    Box(Modifier.fillMaxWidth().height(1.dp).background(Theme[colors][stroke]))
                    PaletteFooter(
                        matchedCount = found.size,
                        totalCount = kept.size,
                        filtering = typed.isNotEmpty(),
                    )
                }
            }
        }
    }
}

@Composable
private fun PaletteRow(
    item: PaletteItem,
    query: String,
    selected: Boolean,
    onHover: () -> Unit,
    onClick: () -> Unit,
) {
    val shape = RoundedCornerShape(Theme[radii][radiusMedium])
    val hover by rememberUpdatedState(onHover)
    val accentColor = Theme[colors][accentText]
    val highlightedLabel = remember(item.label, query, accentColor) {
        val ranges = paletteHighlightRanges(item.label, query)
        if (ranges.isEmpty()) {
            AnnotatedString(item.label)
        } else {
            buildAnnotatedString {
                append(item.label)
                for (range in ranges) {
                    addStyle(SpanStyle(color = accentColor, fontWeight = FontWeight.SemiBold), range.first, range.last + 1)
                }
            }
        }
    }
    Row(
        Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(if (selected) Theme[colors][accentSoft] else Color.Transparent, shape)
            // One highlight, wherever it came from: the row under the mouse becomes the one Enter runs.
            .pointerInput(Unit) {
                awaitPointerEventScope {
                    while (true) {
                        val event = awaitPointerEvent()
                        if (event.type == PointerEventType.Enter || event.type == PointerEventType.Move) hover()
                    }
                }
            }
            .handCursor()
            .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null, onClick = onClick)
            .semantics { this.selected = selected }
            .padding(horizontal = 8.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Box(
            Modifier
                .size(28.dp)
                .background(
                    if (selected) Theme[colors][accent].copy(alpha = 0.16f) else Theme[colors][surface2],
                    RoundedCornerShape(Theme[radii][radiusSmall]),
                ),
            contentAlignment = Alignment.Center,
        ) {
            UnstyledIcon(
                item.icon,
                contentDescription = null,
                tint = if (selected) Theme[colors][accentText] else Theme[colors][textSecondary],
                modifier = Modifier.size(15.dp),
            )
        }
        Text(
            highlightedLabel,
            style = Theme[typography][body].copy(fontWeight = if (selected) FontWeight.Medium else FontWeight.Normal),
            color = Theme[colors][textColor],
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        item.hint?.let { hint ->
            val keys = remember(hint) { shortcutKeycaps(hint) }
            if (keys.isNotEmpty()) {
                CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
                        keys.forEach { key -> Keycap(key, emphasized = selected) }
                    }
                }
            }
        }
    }
}

/** A compact monospace keycap pill for keyboard shortcuts and footer hints. */
@Composable
private fun Keycap(
    text: String,
    emphasized: Boolean,
    modifier: Modifier = Modifier,
    onClick: (() -> Unit)? = null,
    contentDescription: String? = null,
) {
    val shape = RoundedCornerShape(Theme[radii][radiusXSmall])
    val interactive = if (onClick != null) {
        Modifier
            .handCursor()
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = rememberHoverIndication(Theme[colors][textTertiary], shape),
                role = Role.Button,
                onClick = onClick,
            )
            .then(if (contentDescription != null) Modifier.semantics { this.contentDescription = contentDescription } else Modifier)
    } else {
        Modifier
    }
    Box(
        modifier
            .heightIn(min = 21.dp)
            .clip(shape)
            .background(if (emphasized) Theme[colors][surfaceElevated] else Theme[colors][surface2], shape)
            .border(1.dp, Theme[colors][stroke], shape)
            .then(interactive)
            .padding(horizontal = 6.dp, vertical = 2.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text,
            style = Theme[typography][code].copy(fontSize = 11.sp, fontWeight = FontWeight.Medium),
            color = if (emphasized) Theme[colors][textSecondary] else Theme[colors][textTertiary],
            maxLines = 1,
        )
    }
}

/** Quiet bottom strip with keyboard navigation keycaps and a compact match count. */
@Composable
private fun PaletteFooter(matchedCount: Int, totalCount: Int, filtering: Boolean) {
    Row(
        Modifier
            .fillMaxWidth()
            .background(Theme[colors][surface])
            .padding(horizontal = 14.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Row(
            Modifier.clearAndSetSemantics {},
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(3.dp), verticalAlignment = Alignment.CenterVertically) {
                Keycap("↑", emphasized = false)
                Keycap("↓", emphasized = false)
            }
            Keycap("↵", emphasized = false)
        }
        if (totalCount > 0) {
            Text(
                if (filtering) "$matchedCount / $totalCount" else "$totalCount",
                style = Theme[typography][code].copy(fontSize = 11.sp),
                color = Theme[colors][textTertiary],
            )
        }
    }
}

/** Scrolls the least that shows the item at [index] whole: up to its top when above, or its bottom to the end when below. */
private suspend fun LazyListState.reveal(index: Int) {
    // How far the item's bottom reaches past the list's end; negative while it shows whole.
    fun overhang(): Int? = layoutInfo.let { info ->
        info.visibleItemsInfo.firstOrNull { it.index == index }
            ?.let { it.offset + it.size - info.viewportEndOffset + info.afterContentPadding }
    }
    val info = layoutInfo
    val item = info.visibleItemsInfo.firstOrNull { it.index == index }
    when {
        // Out of sight below, as the next row down is: it comes in on the bottom edge, not the top.
        item == null && index > (info.visibleItemsInfo.lastOrNull()?.index ?: Int.MAX_VALUE) -> {
            scrollToItem(index)
            overhang()?.let { scrollBy(it.toFloat()) }
        }
        item == null || item.offset < info.viewportStartOffset -> scrollToItem(index)
        else -> overhang()?.takeIf { it > 0 }?.let { scrollBy(it.toFloat()) }
    }
}
