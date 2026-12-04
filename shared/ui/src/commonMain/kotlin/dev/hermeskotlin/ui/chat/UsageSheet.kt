package dev.hermeskotlin.ui.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.TextAutoSize
import dev.hermeskotlin.designsystem.components.verticalScrollWithBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.composables.icons.lucide.FileText
import com.composables.icons.lucide.Lucide
import com.composeunstyled.Text
import com.composeunstyled.UnstyledIcon
import com.composeunstyled.theme.Theme
import dev.hermeskotlin.core.chat.ChatSession
import dev.hermeskotlin.core.chat.ContextBreakdown
import dev.hermeskotlin.core.chat.ContextFile
import dev.hermeskotlin.core.chat.SessionUsage
import dev.hermeskotlin.core.chat.compactCount
import dev.hermeskotlin.core.gateway.GatewayUrl
import dev.hermeskotlin.core.network.ApiResult
import dev.hermeskotlin.core.network.errorMessage
import dev.hermeskotlin.core.sessions.SessionTotals
import dev.hermeskotlin.core.sessions.SessionsApi
import dev.hermeskotlin.designsystem.accent
import dev.hermeskotlin.designsystem.background
import dev.hermeskotlin.designsystem.bodySmall
import dev.hermeskotlin.designsystem.caption
import dev.hermeskotlin.designsystem.code
import dev.hermeskotlin.designsystem.colors
import dev.hermeskotlin.designsystem.components.BottomSheet
import dev.hermeskotlin.designsystem.components.Spinner
import dev.hermeskotlin.designsystem.display
import dev.hermeskotlin.designsystem.eyebrow
import dev.hermeskotlin.designsystem.heading as headingStyle
import dev.hermeskotlin.designsystem.radii
import dev.hermeskotlin.designsystem.radiusMedium
import dev.hermeskotlin.designsystem.radiusSmall
import dev.hermeskotlin.designsystem.stroke
import dev.hermeskotlin.designsystem.surface2
import dev.hermeskotlin.designsystem.surface3
import dev.hermeskotlin.designsystem.text
import dev.hermeskotlin.designsystem.textSecondary
import dev.hermeskotlin.designsystem.textTertiary
import dev.hermeskotlin.designsystem.typography
import dev.hermeskotlin.designsystem.warning
import dev.hermeskotlin.designsystem.warningSoft
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlin.math.roundToLong
import dev.hermeskotlin.ui.resources.*
import org.jetbrains.compose.resources.pluralStringResource
import org.jetbrains.compose.resources.stringResource

data class UsageSheetState(
    val totals: SessionTotals? = null,
    /** The provider account's limits and credits, as the gateway words them. */
    val limits: List<String> = emptyList(),
    /** What fills the context window, by category; null for a chat whose agent hasn't started. */
    val breakdown: ContextBreakdown? = null,
    val loading: Boolean = false,
    val error: String? = null,
)

/** What the open chat has used: the stored session's totals and cost, and the account's limits. */
class UsageController(private val sessions: SessionsApi, private val scope: CoroutineScope) {

    private val _state = MutableStateFlow(UsageSheetState())
    val state: StateFlow<UsageSheetState> = _state.asStateFlow()

    private var chat: ChatSession? = null
    private var refresh: Job? = null
    private var load: Job? = null
    private var generation = 0

    fun load(gateway: GatewayUrl, sessionId: String?, profile: String?, chat: ChatSession?) {
        this.chat = chat
        val current = ++generation
        load?.cancel()
        refresh?.cancel()
        _state.value = UsageSheetState(loading = true)
        load = scope.launch {
            val limits = async { chat?.accountLimits().orEmpty() }
            val breakdown = async { chat?.contextBreakdown()?.takeUnless { it.isEmpty } }
            // A new chat has no stored row until its first prompt.
            val totals = sessionId?.let { sessions.totals(gateway, it, profile) }
            val accountLines = limits.await()
            val split = breakdown.await()
            if (generation != current) return@launch
            _state.value = UsageSheetState(
                totals = (totals as? ApiResult.Success)?.value,
                limits = accountLines,
                breakdown = split,
                // Empty when the gateway gave no reason; the sheet then says it in the app's words.
                error = totals?.takeIf { it !is ApiResult.Success }?.let { it.errorMessage.orEmpty() },
            )
        }
    }

    /** Fetches the context split again, as a turn moves on, so an open sheet doesn't show an old one. */
    fun refreshBreakdown() {
        val chat = chat ?: return
        if (_state.value.loading) return
        refresh?.cancel()
        val current = generation
        refresh = scope.launch {
            val breakdown = chat.contextBreakdown()?.takeUnless { it.isEmpty } ?: return@launch
            _state.update { if (it.loading || generation != current) it else it.copy(breakdown = breakdown) }
        }
    }
}

@Composable
fun UsageSheet(visible: Boolean, controller: UsageController, live: SessionUsage?, onLoad: () -> Unit, onDismiss: () -> Unit) {
    LaunchedEffect(visible) { if (visible) onLoad() }
    // The context split is fetched, not streamed; follow the live count so it keeps up with the turn.
    LaunchedEffect(visible, live?.contextUsed) { if (visible) controller.refreshBreakdown() }
    UsageSheetView(visible, controller.state.collectAsStateWithLifecycle().value, live, onDismiss)
}

/** The usage sheet's layout, apart from its controller, so previews can draw it from sample data. */
@Composable
internal fun UsageSheetView(visible: Boolean, state: UsageSheetState, live: SessionUsage?, onDismiss: () -> Unit) {
    BottomSheet(visible = visible, onDismiss = onDismiss) {
        Column(
            Modifier
                // Large text or many files can outgrow the screen; the sheet then scrolls rather than cutting them off.
                .weight(1f, fill = false)
                .fillMaxWidth()
                .verticalScrollWithBar()
                .padding(start = 20.dp, end = 20.dp, top = 4.dp, bottom = 8.dp),
            verticalArrangement = Arrangement.spacedBy(18.dp),
        ) {
            when {
                state.loading -> {
                    WhoseUsage(model = null)
                    Box(Modifier.fillMaxWidth().padding(vertical = 24.dp), contentAlignment = Alignment.Center) { Spinner() }
                }
                else -> {
                    val totals = state.totals
                    if (totals != null) Totals(totals) else WhoseUsage(model = null)
                    state.error?.let { Text(it.ifEmpty { stringResource(Res.string.chat_usage_load_failed) }, style = Theme[typography][bodySmall], color = Theme[colors][textSecondary]) }
                    val hasContext = state.breakdown != null || (live?.contextMax != null && live.contextUsed != null)
                    if (totals != null && hasContext) HairlineDivider()
                    when {
                        state.breakdown != null -> ContextSplit(state.breakdown)
                        else -> live?.takeIf { it.contextMax != null && it.contextUsed != null }?.let { Context(it) }
                    }
                    if (state.limits.isNotEmpty()) Limits(state.limits)
                    if (state.totals == null && state.error == null && live == null && state.limits.isEmpty()) {
                        Text(stringResource(Res.string.chat_usage_nothing), style = Theme[typography][bodySmall], color = Theme[colors][textSecondary])
                    }
                }
            }
        }
    }
}

/** Whose usage this is: the sheet's heading, with the model in a mono pill when known. It's read as "Usage, …". */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun WhoseUsage(model: String?) {
    val spoken = if (model != null) stringResource(Res.string.chat_usage_heading_model, model) else stringResource(Res.string.chat_usage_heading)
    val thisChat = stringResource(Res.string.chat_usage_this_chat)
    FlowRow(
        Modifier.clearAndSetSemantics {
            heading()
            contentDescription = spoken
        },
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
        itemVerticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            thisChat,
            style = Theme[typography][bodySmall].copy(fontSize = 13.sp),
            color = Theme[colors][textTertiary],
        )
        if (model != null) {
            val pillShape = RoundedCornerShape(Theme[radii][radiusSmall])
            Text(
                model,
                style = Theme[typography][code].copy(fontSize = 11.5.sp),
                color = Theme[colors][textSecondary],
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier
                    .clip(pillShape)
                    .background(Theme[colors][surface2])
                    .border(1.dp, Theme[colors][stroke], pillShape)
                    .padding(horizontal = 7.dp, vertical = 2.dp),
            )
        }
    }
}

/** The cost large, how it was worked out, the model calls beside it, then the tokens on tiles. */
@Composable
private fun Totals(totals: SessionTotals) {
    Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
        val cost = totals.costUsd
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            WhoseUsage(totals.model?.takeIf { it.isNotBlank() })
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    val unpriced = cost == null || totals.costStatus == "unknown"
                    val amount = when {
                        totals.costStatus == "included" -> stringResource(Res.string.chat_usage_included)
                        unpriced -> stringResource(Res.string.chat_usage_not_priced)
                        else -> usd(cost)
                    }
                    val costLabel = stringResource(Res.string.chat_usage_cost, amount)
                    // One line, however large the text: it shrinks to fit rather than breaking inside the number. Words
                    // in place of an amount are smaller and quieter, so they don't read as a figure.
                    val top = if (unpriced) 28.sp else 38.sp
                    BasicText(
                        amount,
                        style = Theme[typography][display].copy(
                            fontSize = top,
                            lineHeight = 1.05.em,
                            fontWeight = FontWeight.SemiBold,
                            color = if (unpriced) Theme[colors][textSecondary] else Theme[colors][text],
                        ),
                        maxLines = 1,
                        autoSize = TextAutoSize.StepBased(minFontSize = 20.sp, maxFontSize = top),
                        modifier = Modifier.semantics { contentDescription = costLabel },
                    )
                    Text(
                        stringResource(
                            when {
                                totals.costStatus == "included" -> Res.string.chat_usage_cost_included
                                unpriced -> Res.string.chat_usage_cost_unpriced
                                totals.costIsEstimate -> Res.string.chat_usage_cost_estimated
                                else -> Res.string.chat_usage_cost_billed
                            },
                        ),
                        style = Theme[typography][bodySmall].copy(fontSize = 12.5.sp),
                        color = Theme[colors][textTertiary],
                    )
                }
                totals.apiCalls?.takeIf { it > 0 }?.let { calls ->
                    val badgeShape = RoundedCornerShape(Theme[radii][radiusMedium])
                    Column(
                        Modifier
                            .widthIn(min = 84.dp, max = 140.dp)
                            .clip(badgeShape)
                            .background(Theme[colors][surface2])
                            .border(1.dp, Theme[colors][stroke], badgeShape)
                            .padding(horizontal = 12.dp, vertical = 8.dp)
                            .semantics(mergeDescendants = true) { },
                        horizontalAlignment = Alignment.End,
                        verticalArrangement = Arrangement.spacedBy(1.dp),
                    ) {
                        Text(compactCount(calls), style = Theme[typography][code].copy(fontSize = 18.sp, fontWeight = FontWeight.SemiBold), color = Theme[colors][text])
                        Text(
                            pluralStringResource(Res.plurals.chat_usage_model_calls, calls.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()),
                            style = Theme[typography][caption].copy(fontSize = 11.5.sp),
                            color = Theme[colors][textTertiary],
                            textAlign = TextAlign.End,
                        )
                    }
                }
            }
        }
        // Name on the tile, then what a screen reader says.
        val stats = buildList {
            add(Triple(Res.string.chat_tool_input, Res.string.chat_tool_input, totals.inputTokens ?: 0))
            add(Triple(Res.string.chat_tool_output, Res.string.chat_tool_output, totals.outputTokens ?: 0))
            // The rest only when the model used them.
            totals.reasoningTokens?.takeIf { it > 0 }?.let { add(Triple(Res.string.chat_usage_reasoning, Res.string.chat_usage_reasoning, it)) }
            totals.cacheReadTokens?.takeIf { it > 0 }?.let { add(Triple(Res.string.chat_usage_from_cache, Res.string.chat_usage_read_from_cache, it)) }
            totals.cacheWriteTokens?.takeIf { it > 0 }?.let { add(Triple(Res.string.chat_usage_to_cache, Res.string.chat_usage_written_to_cache, it)) }
        }
        // Two across on narrow phones or scaled text so localized labels like "From cache" never wrap awkwardly;
        // up to four across on wider viewports, avoiding a lonely 4+1 orphan row when five stats appear.
        val fontScale = LocalDensity.current.fontScale
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val maxPerRow = statGridMaxPerRow(maxWidth, fontScale)
            val rows = splitStatRows(stats, maxPerRow)
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                rows.forEach { row ->
                    val columns = if (rows.size > 1 && row.size < maxPerRow && !(stats.size == 5 && maxPerRow == 4)) maxPerRow else row.size
                    Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        row.forEach { (name, spoken, value) -> StatTile(stringResource(name), stringResource(spoken), value, Modifier.weight(1f).fillMaxHeight()) }
                        repeat(columns - row.size) { Spacer(Modifier.weight(1f)) }
                    }
                }
            }
        }
    }
}

/** Two columns on narrow viewports or scaled text so localized stat labels fit; four when roomy. */
internal fun statGridMaxPerRow(maxWidth: Dp, fontScale: Float): Int =
    if (fontScale > 1.3f || maxWidth < 460.dp * fontScale.coerceAtLeast(1f)) 2 else 4

/** Splits stat tiles into balanced rows: e.g. 5 tiles at max 4/row become 3 + 2 instead of 4 + 1. */
internal fun <T> splitStatRows(items: List<T>, maxPerRow: Int): List<List<T>> {
    if (items.size == 5 && maxPerRow == 4) return listOf(items.take(3), items.drop(3))
    return items.chunked(maxPerRow.coerceAtLeast(1))
}

/** A token count in mono over what it counts, on a bordered tile; read as "Input, 184k tokens". */
@Composable
private fun StatTile(name: String, spoken: String, value: Long, modifier: Modifier) {
    val said = stringResource(Res.string.chat_usage_tokens_spoken, spoken, compactCount(value))
    val shape = RoundedCornerShape(Theme[radii][radiusMedium])
    Column(
        modifier
            .clip(shape)
            .background(Theme[colors][surface2])
            .border(1.dp, Theme[colors][stroke], shape)
            .padding(horizontal = 12.dp, vertical = 10.dp)
            .clearAndSetSemantics { contentDescription = said },
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        // Shrinks to fit the tile rather than losing its last letter: "184k" must never read as "184".
        BasicText(
            compactCount(value),
            style = Theme[typography][code].copy(fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = Theme[colors][text]),
            maxLines = 1,
            autoSize = TextAutoSize.StepBased(minFontSize = 10.sp, maxFontSize = 15.sp),
        )
        Text(
            name,
            style = Theme[typography][caption].copy(fontSize = 11.5.sp),
            color = Theme[colors][textTertiary],
        )
    }
}

/**
 * "Context window" and how full it is, with the percentage in a compact pill (warning-tinted near capacity).
 * [spoken] is the amount in words, so "/" isn't read out.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ContextHeader(ratio: String, percent: Int, nearLimit: Boolean, spoken: String) {
    FlowRow(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalArrangement = Arrangement.spacedBy(4.dp),
        itemVerticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            stringResource(Res.string.chat_usage_context_window),
            style = Theme[typography][headingStyle],
            color = Theme[colors][text],
            modifier = Modifier.padding(end = 12.dp).semantics { heading() },
        )
        Row(
            Modifier.clearAndSetSemantics { contentDescription = spoken },
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                ratio,
                style = Theme[typography][code].copy(fontSize = 12.sp),
                color = Theme[colors][textSecondary],
            )
            val pillShape = CircleShape
            Text(
                "$percent%",
                style = Theme[typography][code].copy(fontSize = 11.sp, fontWeight = FontWeight.SemiBold),
                color = Theme[colors][if (nearLimit) warning else textSecondary],
                modifier = Modifier
                    .clip(pillShape)
                    .background(Theme[colors][if (nearLimit) warningSoft else surface2])
                    .then(if (nearLimit) Modifier else Modifier.border(1.dp, Theme[colors][stroke], pillShape))
                    .padding(horizontal = 7.dp, vertical = 2.dp),
            )
        }
    }
}

/** How full the model's context window is now; compression frees it up. */
@Composable
private fun Context(live: SessionUsage) {
    val used = live.contextUsed ?: return
    val max = live.contextMax ?: return
    val fraction = (used.toFloat() / max).coerceIn(0f, 1f)
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        val percent = live.contextPercent ?: (fraction * 100).toInt()
        ContextHeader(
            ratio = "${compactCount(used)} / ${compactCount(max)}",
            percent = percent,
            nearLimit = fraction >= CONTEXT_WARNING,
            spoken = stringResource(Res.string.chat_usage_context_spoken, compactCount(used), compactCount(max), percent),
        )
        Box(Modifier.fillMaxWidth().height(10.dp).clip(CircleShape).background(Theme[colors][surface3])) {
            Box(
                Modifier.fillMaxWidth(fraction).fillMaxHeight().clip(CircleShape)
                    .background(if (fraction >= CONTEXT_WARNING) Theme[colors][warning] else Theme[colors][accent]),
            )
        }
        live.cacheHitPercent?.let {
            Text(stringResource(Res.string.chat_usage_cache_hit, it), style = Theme[typography][bodySmall], color = Theme[colors][textTertiary])
        }
    }
}

/**
 * The context window split by what fills it, as `/context` shows it: one bar in segments, then each
 * category with its tokens, and the files the agent read in.
 */
@Composable
private fun ContextSplit(breakdown: ContextBreakdown) {
    val max = breakdown.max.takeIf { it > 0 } ?: breakdown.used.coerceAtLeast(1)
    val shown = breakdown.categories.filter { it.tokens > 0 }
    val total = shown.sumOf { it.tokens }.coerceAtLeast(1)
    // The categories are estimates and the total may be measured; scale them to fill the used share.
    val usedFraction = (breakdown.used.toFloat() / max).coerceIn(0f, 1f)
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        val percent = (usedFraction * 100).toInt()
        ContextHeader(
            ratio = "${if (breakdown.estimated) "~" else ""}${compactCount(breakdown.used)} / ${compactCount(max)}",
            percent = percent,
            nearLimit = usedFraction >= CONTEXT_WARNING,
            spoken = stringResource(
                if (breakdown.estimated) Res.string.chat_usage_context_spoken_about else Res.string.chat_usage_context_spoken,
                compactCount(breakdown.used),
                compactCount(max),
                percent,
            ),
        )
        Row(Modifier.fillMaxWidth().height(10.dp).clip(CircleShape).background(Theme[colors][surface3]), horizontalArrangement = Arrangement.spacedBy(2.dp)) {
            shown.forEach { category ->
                val weight = usedFraction * category.tokens / total
                if (weight > 0f) Box(Modifier.weight(weight).fillMaxHeight().background(contextColor(category.id)))
            }
            if (usedFraction < 1f) Box(Modifier.weight(1f - usedFraction))
        }
        // The legend in two columns, each category with its swatch and tokens; one column at large text, so
        // the labels don't break inside words.
        val columns = if (LocalDensity.current.fontScale > 1.3f) 1 else 2
        Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
            shown.chunked(columns).forEach { group ->
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                    group.forEach { category -> LegendItem(category.label, category.tokens, contextColor(category.id), Modifier.weight(1f)) }
                    repeat(columns - group.size) { Spacer(Modifier.weight(1f)) }
                }
            }
        }
    }
    val files = breakdown.files.filter { it.tokens > 0 || !it.loaded }
    if (files.isNotEmpty()) FilesReadIn(files)
}

@Composable
private fun LegendItem(label: String, tokens: Long, color: Color, modifier: Modifier) {
    Row(
        modifier.semantics(mergeDescendants = true) { },
        horizontalArrangement = Arrangement.spacedBy(7.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(8.dp).clip(RoundedCornerShape(3.dp)).background(color))
        Text(
            label,
            style = Theme[typography][bodySmall].copy(fontSize = 12.5.sp),
            color = Theme[colors][textSecondary],
            modifier = Modifier.weight(1f),
        )
        Text(compactCount(tokens), style = Theme[typography][code].copy(fontSize = 11.5.sp), color = Theme[colors][textTertiary])
    }
}

/** The files the agent read in, on a bordered card: each in mono with its tokens, or that it was skipped. */
@Composable
private fun FilesReadIn(files: List<ContextFile>) {
    val shape = RoundedCornerShape(Theme[radii][radiusMedium])
    Column(
        Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(Theme[colors][surface2])
            .border(1.dp, Theme[colors][stroke], shape)
            .padding(horizontal = 12.dp, vertical = 6.dp),
    ) {
        val title = stringResource(Res.string.chat_usage_files_read_in)
        Text(
            title.uppercase(),
            style = Theme[typography][eyebrow],
            color = Theme[colors][textTertiary],
            modifier = Modifier
                .padding(top = 4.dp, bottom = 6.dp)
                .semantics {
                    heading()
                    contentDescription = title
                },
        )
        files.forEachIndexed { index, file ->
            if (index > 0) HairlineDivider()
            Row(
                Modifier.fillMaxWidth().heightIn(min = 34.dp).semantics(mergeDescendants = true) { },
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                UnstyledIcon(Lucide.FileText, contentDescription = null, tint = Theme[colors][textTertiary], modifier = Modifier.size(14.dp))
                Text(
                    file.label,
                    style = Theme[typography][code].copy(fontSize = 12.5.sp),
                    color = Theme[colors][text],
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    if (file.loaded) compactCount(file.tokens) else stringResource(Res.string.chat_usage_skipped),
                    style = Theme[typography][code].copy(fontSize = 12.sp),
                    color = Theme[colors][textTertiary],
                )
            }
        }
    }
}

/**
 * A fixed color per category, in `/context`'s order: the validated eight-hue categorical palette,
 * stepped separately for light and dark surfaces (Desktop's CSS variables don't travel). Every
 * slice also has its label and count beside it, so color is never the only cue.
 */
@Composable
private fun contextColor(id: String): Color {
    val dark = Theme[colors][background].luminance() < 0.5f
    val slot = CONTEXT_ORDER.indexOf(id)
    return if (slot < 0) Theme[colors][textTertiary] else (if (dark) CONTEXT_DARK else CONTEXT_LIGHT)[slot]
}

private val CONTEXT_ORDER = listOf(
    "system_prompt", "tool_definitions", "rules", "skills", "mcp", "subagent_definitions", "memory", "conversation",
)
private val CONTEXT_LIGHT = listOf(0xFF2A78D6, 0xFFEB6834, 0xFF1BAF7A, 0xFFEDA100, 0xFFE87BA4, 0xFF008300, 0xFF4A3AA7, 0xFFE34948).map(::Color)
private val CONTEXT_DARK = listOf(0xFF3987E5, 0xFFD95926, 0xFF199E70, 0xFFC98500, 0xFFD55181, 0xFF008300, 0xFF9085E9, 0xFFE66767).map(::Color)

@Composable
private fun Limits(lines: List<String>) {
    val shape = RoundedCornerShape(Theme[radii][radiusMedium])
    val title = stringResource(Res.string.chat_usage_account)
    Column(
        Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(Theme[colors][surface2])
            .border(1.dp, Theme[colors][stroke], shape)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(
            title.uppercase(),
            style = Theme[typography][eyebrow],
            color = Theme[colors][textTertiary],
            modifier = Modifier
                .padding(top = 2.dp)
                .semantics {
                    heading()
                    contentDescription = title
                },
        )
        lines.forEachIndexed { index, line ->
            if (index > 0) HairlineDivider()
            Text(
                line,
                style = Theme[typography][bodySmall].copy(fontSize = 12.5.sp),
                color = Theme[colors][textSecondary],
                modifier = Modifier.padding(vertical = 2.dp),
            )
        }
    }
}

@Composable
private fun HairlineDivider() {
    Box(Modifier.fillMaxWidth().height(1.dp).background(Theme[colors][stroke]))
}

/** "$0.42", "$12.30", "<$0.01". */
internal fun usd(amount: Double): String {
    if (amount > 0 && amount < 0.01) return "<$0.01"
    val cents = (amount * 100).roundToLong()
    return "$${cents / 100}.${(cents % 100).toString().padStart(2, '0')}"
}

private const val CONTEXT_WARNING = 0.8f
