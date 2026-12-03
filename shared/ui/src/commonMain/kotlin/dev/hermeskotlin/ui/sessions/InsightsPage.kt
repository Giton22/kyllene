package dev.hermeskotlin.ui.sessions

import dev.hermeskotlin.ui.gateways.savedLabel
import dev.hermeskotlin.ui.PageFoot

import dev.hermeskotlin.designsystem.components.handCursor

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import dev.hermeskotlin.ui.isDesktop
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.rememberScrollState
import dev.hermeskotlin.designsystem.components.ScrollbarBox
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.composables.icons.lucide.ChartColumn
import com.composables.icons.lucide.CloudOff
import com.composables.icons.lucide.Lucide
import com.composables.icons.lucide.RefreshCw
import com.composeunstyled.Text
import com.composeunstyled.theme.Theme
import dev.hermeskotlin.core.chat.compactCount
import dev.hermeskotlin.core.gateway.SavedGateway
import dev.hermeskotlin.core.insights.ModelUsage
import dev.hermeskotlin.core.insights.UsageDay
import dev.hermeskotlin.core.insights.UsageReport
import dev.hermeskotlin.core.insights.dailySeries
import dev.hermeskotlin.core.insights.isoDateOf
import dev.hermeskotlin.core.models.displayModelName
import dev.hermeskotlin.designsystem.accent
import dev.hermeskotlin.designsystem.accentSoft
import dev.hermeskotlin.designsystem.body
import dev.hermeskotlin.designsystem.bodySmall
import dev.hermeskotlin.designsystem.caption
import dev.hermeskotlin.designsystem.code
import dev.hermeskotlin.designsystem.colors
import dev.hermeskotlin.designsystem.components.Button
import dev.hermeskotlin.designsystem.components.ButtonVariant
import dev.hermeskotlin.designsystem.components.SegmentedControl
import dev.hermeskotlin.designsystem.display
import dev.hermeskotlin.designsystem.eyebrow
import dev.hermeskotlin.designsystem.heading as headingStyle
import dev.hermeskotlin.designsystem.radii
import dev.hermeskotlin.designsystem.radiusLarge
import dev.hermeskotlin.designsystem.radiusSmall
import dev.hermeskotlin.designsystem.stroke
import dev.hermeskotlin.designsystem.strokeStrong
import dev.hermeskotlin.designsystem.surface
import dev.hermeskotlin.designsystem.surface2
import dev.hermeskotlin.designsystem.surface3
import dev.hermeskotlin.designsystem.text
import dev.hermeskotlin.designsystem.textMuted
import dev.hermeskotlin.designsystem.textSecondary
import dev.hermeskotlin.designsystem.textTertiary
import dev.hermeskotlin.designsystem.title
import dev.hermeskotlin.designsystem.typography
import dev.hermeskotlin.ui.chat.usd
import dev.hermeskotlin.ui.components.EmptyState
import dev.hermeskotlin.ui.components.ReportSkeleton
import dev.hermeskotlin.ui.resources.*
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.pluralStringResource
import org.jetbrains.compose.resources.stringResource
import org.koin.compose.viewmodel.koinViewModel
import kotlin.math.roundToInt
import kotlin.time.Clock

/**
 * The sidebar's Insights page, after Desktop's: what the profile's agent used over 7, 30 or 90 days.
 * Headline numbers first, then tokens by day (tap a day for its numbers), then the models, tools
 * and skills it used most.
 */
@Composable
internal fun InsightsPage(
    gateway: SavedGateway,
    profile: String?,
    onBack: () -> Unit,
    onSessionExpired: () -> Unit,
    viewModel: InsightsViewModel = koinViewModel(),
) {
    val state = viewModel.state.collectAsStateWithLifecycle().value
    LaunchedEffect(gateway, profile) { viewModel.bind(gateway, profile) }
    LaunchedEffect(Unit) { viewModel.refresh() }
    // Consume before the callback: the route changes on it, and the view model outlives the screen,
    // so a stale flag must not bounce the next mount after a fresh sign-in.
    LaunchedEffect(state.sessionExpired) {
        if (state.sessionExpired) {
            viewModel.consumeSessionExpired()
            onSessionExpired()
        }
    }
    InsightsView(state, place = gateway.savedLabel(), onBack = onBack, onSelectPeriod = viewModel::selectPeriod, onRetry = viewModel::refresh)
}

/** The Insights page's layout, apart from its view model, so previews can draw it from sample data. */
@Composable
internal fun InsightsView(
    state: InsightsUiState,
    onBack: () -> Unit,
    onSelectPeriod: (InsightsPeriod) -> Unit,
    onRetry: () -> Unit,
    /** The gateway the numbers come from, said under the title. */
    place: String? = null,
) {
    val report = state.report
    val today = Clock.System.now().toEpochMilliseconds() / 86_400_000
    val days = remember(report) { report?.dailySeries(today) }
    // The report's own days once it's here; until then the period's, so the title doesn't jump as it loads.
    val range = days?.takeIf { it.isNotEmpty() }?.let { it.first().day to it.last().day }
        ?: (isoDateOf(today - state.period.days + 1) to isoDateOf(today))
    val shortDate = rememberShortDate()
    // Read here for the switch's plain label lambda.
    val periodNames = InsightsPeriod.entries.associateWith { pluralStringResource(Res.plurals.sessions_insights_days, it.days, it.days) }
    Column(Modifier.fillMaxSize()) {
        // The period sits in the back row, as in the design; the title says which days it covers and where.
        SubpageHeader(
            stringResource(Res.string.sessions_nav_insights),
            onBack = onBack,
            subtitle = listOfNotNull("${shortDate(range.first)} – ${shortDate(range.second)}", place).joinToString(" · "),
        ) {
            SegmentedControl(
                options = InsightsPeriod.entries,
                selected = state.period,
                onSelect = onSelectPeriod,
                optionLabel = { periodNames.getValue(it) },
                modifier = Modifier.widthIn(max = 228.dp).weight(1f, fill = false),
            )
        }
        Box(Modifier.weight(1f).fillMaxWidth()) {
            when {
                report == null && state.error != null -> EmptyState(Lucide.CloudOff, stringResource(Res.string.sessions_insights_load_failed), state.error, error = true) {
                    Button(stringResource(Res.string.sessions_try_again), onClick = onRetry, variant = ButtonVariant.Secondary, leadingIcon = Lucide.RefreshCw)
                }
                report == null -> ReportSkeleton()
                report.totals.sessions == 0 && report.totals.apiCalls == 0 -> EmptyState(
                    Lucide.ChartColumn,
                    stringResource(Res.string.sessions_insights_empty),
                    stringResource(Res.string.sessions_insights_empty_detail),
                )
                else -> Report(report, days.orEmpty())
            }
        }
    }
}

@Composable
private fun Report(report: UsageReport, days: List<UsageDay>) {
    val scroll = rememberScrollState()
    ScrollbarBox(scroll, Modifier.fillMaxSize(), bottomInset = PageFoot) { ReportBody(report, days, scroll) }
}

@Composable
private fun ReportBody(report: UsageReport, days: List<UsageDay>, scroll: ScrollState) {
    BoxWithConstraints(Modifier.fillMaxSize().verticalScroll(scroll)) {
        val padding = Modifier.padding(start = 16.dp, end = 16.dp, top = 4.dp, bottom = PageFoot)
        // A wide desktop page reads it as a dashboard: the totals and the chart on the left, what they went on on the
        // right. A phone, or a narrow window, keeps one column.
        if (isDesktop && maxWidth >= TWO_COLUMNS_FROM) {
            Row(padding.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(28.dp)) {
                Column(Modifier.weight(1.2f), verticalArrangement = Arrangement.spacedBy(18.dp)) { Summary(report, days) }
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(18.dp)) { Breakdown(report) }
            }
        } else {
            Column(padding.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(18.dp)) {
                Summary(report, days)
                Breakdown(report)
            }
        }
    }
}

private val TWO_COLUMNS_FROM = 720.dp

/** The cost, the headline numbers and the chart. */
@Composable
private fun Summary(report: UsageReport, days: List<UsageDay>) {
    val totals = report.totals
    val cost = usd(totals.cost)
    val costCaption = stringResource(if (totals.actualCost > 0) Res.string.sessions_insights_billed else Res.string.sessions_insights_estimated)
    Column(Modifier.semantics(mergeDescendants = true) {}, verticalArrangement = Arrangement.spacedBy(2.dp)) {
        // Shrinks to fit rather than wrapping mid-number.
        BasicText(
            cost,
            style = Theme[typography][display].copy(color = Theme[colors][text], fontWeight = FontWeight.SemiBold, letterSpacing = (-0.035).em),
            maxLines = 1,
            autoSize = TextAutoSize.StepBased(minFontSize = 24.sp, maxFontSize = 44.sp),
        )
        Text(costCaption, style = Theme[typography][bodySmall].copy(fontSize = 13.sp), color = Theme[colors][textTertiary])
    }
    val tiles = listOf(
        compactCount(totals.sessions.toLong()) to pluralStringResource(Res.plurals.sessions_insights_chats, totals.sessions),
        compactCount(totals.input + totals.output) to stringResource(Res.string.sessions_insights_tokens_in_out),
        (totals.cachePercent?.let { "$it%" } ?: "—") to stringResource(Res.string.sessions_insights_from_cache),
    )
    MetricStrip(tiles)
    // A chart of nothing but empty days says nothing.
    if (days.any { it.tokens > 0 }) DailyChart(report, days)
}

/** What the tokens went on: models, tools and skills. */
@Composable
private fun Breakdown(report: UsageReport) {
    ModelsCard(report.byModel)
    // The title says what the chips count.
    Chips(
        stringResource(Res.string.sessions_insights_tool_calls),
        report.tools.sortedByDescending { it.count }.map { it.tool to it.count.toLong() },
        spoken = Res.string.sessions_insights_tool_calls_spoken,
    )
    Chips(
        stringResource(Res.string.sessions_insights_skill_uses),
        report.topSkills.sortedByDescending { it.count }.map { it.skill to it.count.toLong() },
        spoken = Res.string.sessions_insights_skill_uses_spoken,
    )
}

/**
 * The three headline metrics in one ringed card separated by hairlines. Keeps a compact three-column
 * row even inside 304dp sidebars and 360dp phone drawers, falling back to stacked rows only when large
 * font scaling or an ultra-narrow container would crowd the values.
 */
@Composable
private fun MetricStrip(tiles: List<Pair<String, String>>) {
    val shape = RoundedCornerShape(Theme[radii][radiusLarge])
    val dividerColor = Theme[colors][stroke]
    BoxWithConstraints(
        Modifier
            .fillMaxWidth()
            .background(Theme[colors][surface], shape)
            .border(1.dp, dividerColor, shape),
    ) {
        val fontScale = LocalDensity.current.fontScale
        if (fontScale > 1.3f || maxWidth < 252.dp * fontScale) {
            Column(Modifier.fillMaxWidth()) {
                tiles.forEachIndexed { index, (value, caption) ->
                    if (index > 0) Box(Modifier.fillMaxWidth().height(1.dp).background(dividerColor))
                    MetricCell(value, caption, Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp))
                }
            }
        } else {
            Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min)) {
                tiles.forEachIndexed { index, (value, caption) ->
                    if (index > 0) {
                        Box(
                            Modifier
                                .width(1.dp)
                                .fillMaxHeight()
                                .padding(vertical = 10.dp)
                                .background(dividerColor),
                        )
                    }
                    MetricCell(
                        value,
                        caption,
                        Modifier.weight(1f).fillMaxHeight().padding(horizontal = 8.dp, vertical = 10.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun MetricCell(value: String, note: String, modifier: Modifier) {
    Column(
        modifier.semantics(mergeDescendants = true) {},
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        BasicText(
            value,
            style = Theme[typography][title].copy(color = Theme[colors][text], fontSize = 19.sp, fontWeight = FontWeight.SemiBold, letterSpacing = (-0.02).em),
            maxLines = 1,
            autoSize = TextAutoSize.StepBased(minFontSize = 12.sp, maxFontSize = 19.sp),
        )
        Text(
            note,
            style = Theme[typography][caption].copy(fontSize = 11.sp, lineHeight = 14.sp),
            color = Theme[colors][textTertiary],
            maxLines = 3,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/**
 * Tokens per day as one series of thin bars on a shared baseline in a card, empty days shown as quiet
 * stubs on the baseline and the peak day brighter. A tap picks a day and its numbers show under the
 * title; the rest recede.
 */
@Composable
private fun DailyChart(report: UsageReport, days: List<UsageDay>) {
    val peakDay = days.maxBy { it.tokens }
    val peak = peakDay.tokens.coerceAtLeast(1)
    var picked by remember(report) { mutableStateOf<UsageDay?>(null) }
    // Under a mouse, the day the pointer is on shows its numbers without a click; a click keeps them.
    var hovered by remember(report) { mutableStateOf<UsageDay?>(null) }
    val shown = picked ?: hovered
    val gap = if (days.size > 45) 1.dp else 3.dp
    val shape = RoundedCornerShape(Theme[radii][radiusLarge])
    val highlightShape = RoundedCornerShape(Theme[radii][radiusSmall])
    val guideColor = Theme[colors][stroke]
    val baselineColor = Theme[colors][strokeStrong]
    val activeColumnFill = Theme[colors][accentSoft]
    val emptyStubColor = Theme[colors][surface3]
    val shortDate = rememberShortDate()
    val showLabel = stringResource(Res.string.sessions_insights_show_numbers)
    Column(
        Modifier.fillMaxWidth().background(Theme[colors][surface], shape).border(1.dp, Theme[colors][stroke], shape).padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        FlowRow(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            itemVerticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                stringResource(Res.string.sessions_insights_tokens_by_day),
                style = Theme[typography][headingStyle],
                color = Theme[colors][text],
                modifier = Modifier.semantics { heading() },
            )
            Text(
                stringResource(Res.string.sessions_insights_peak, compactCount(peakDay.tokens), shortDate(peakDay.day)),
                style = Theme[typography][caption].copy(fontSize = 12.sp),
                color = Theme[colors][textTertiary],
            )
        }
        // Always there, so a pick doesn't push the bars down; it says the bars can be tapped until one is.
        Text(
            shown?.let { day ->
                listOf(
                    shortDate(day.day),
                    stringResource(Res.string.sessions_insights_tokens, compactCount(day.tokens)),
                    usd(day.cost),
                    pluralStringResource(Res.plurals.sessions_insights_day_chats, day.sessions, day.sessions),
                ).joinToString(" · ")
            } ?: stringResource(if (isDesktop) Res.string.sessions_insights_hint_pointer else Res.string.sessions_insights_hint_touch),
            style = Theme[typography][bodySmall],
            color = Theme[colors][if (shown != null) text else textTertiary],
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        )
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .height(120.dp)
                    .drawWithCache {
                        val strokePx = 1.dp.toPx()
                        val dash = PathEffect.dashPathEffect(floatArrayOf(4.dp.toPx(), 4.dp.toPx()))
                        val midY = size.height / 2f
                        val baseY = size.height - strokePx / 2f
                        onDrawBehind {
                            drawLine(
                                color = guideColor,
                                start = Offset(0f, midY),
                                end = Offset(size.width, midY),
                                strokeWidth = strokePx,
                                pathEffect = dash,
                            )
                            drawLine(
                                color = baselineColor,
                                start = Offset(0f, baseY),
                                end = Offset(size.width, baseY),
                                strokeWidth = strokePx,
                            )
                        }
                    }
                    .padding(bottom = 1.dp),
                horizontalArrangement = Arrangement.spacedBy(gap),
                verticalAlignment = Alignment.Bottom,
            ) {
                days.forEach { day ->
                    val fraction = day.tokens.toFloat() / peak
                    val spoken = stringResource(Res.string.sessions_insights_day_spoken, shortDate(day.day), compactCount(day.tokens))
                    val isShown = shown == day
                    // The peak stands out by the others stepping back, which works whatever the accent.
                    val alpha = when {
                        shown != null -> if (isShown) 1f else 0.35f
                        day == peakDay -> 1f
                        else -> 0.7f
                    }
                    // The whole column is the hit target, not just the bar.
                    Box(
                        Modifier
                            .weight(1f)
                            .fillMaxHeight()
                            .then(if (isShown) Modifier.background(activeColumnFill, highlightShape) else Modifier)
                            .handCursor()
                            .pointerInput(day) {
                                awaitPointerEventScope {
                                    while (true) {
                                        when (awaitPointerEvent().type) {
                                            PointerEventType.Enter -> hovered = day
                                            PointerEventType.Exit -> if (hovered == day) hovered = null
                                        }
                                    }
                                }
                            }
                            .clickable(
                                interactionSource = remember { MutableInteractionSource() },
                                indication = null,
                                onClickLabel = showLabel,
                            ) {
                                picked = if (picked == day) null else day
                            }
                            .semantics {
                                contentDescription = spoken
                                selected = picked == day
                            },
                        contentAlignment = Alignment.BottomCenter,
                    ) {
                        if (day.tokens > 0) {
                            Box(
                                Modifier
                                    .fillMaxWidth()
                                    .fillMaxHeight(fraction.coerceAtLeast(0.03f))
                                    .background(
                                        Theme[colors][accent].copy(alpha = alpha),
                                        RoundedCornerShape(topStart = 3.dp, topEnd = 3.dp, bottomStart = 1.dp, bottomEnd = 1.dp),
                                    ),
                            )
                        } else {
                            Box(
                                Modifier
                                    .fillMaxWidth()
                                    .height(2.dp)
                                    .background(emptyStubColor, CircleShape),
                            )
                        }
                    }
                }
            }
            Row(Modifier.fillMaxWidth()) {
                val dates = Theme[typography][code].copy(fontSize = 11.sp)
                Text(shortDate(days.first().day), style = dates, color = Theme[colors][textMuted], modifier = Modifier.weight(1f))
                Text(shortDate(days.last().day), style = dates, color = Theme[colors][textMuted])
            }
        }
    }
}

/** One row in the Models breakdown: sorted by spend when cost is reported, otherwise by tokens. */
internal data class ModelBreakdownRow(
    val name: String,
    val tokens: Long,
    val cost: Double?,
    val shareFraction: Float,
    val sharePercent: Int?,
)

/** Top five models, ordered and scaled by cost when available, else by token count. */
internal fun modelBreakdownRows(models: List<ModelUsage>): List<ModelBreakdownRow> {
    fun ModelUsage.safeCost(): Double = estimatedCost.takeIf { it.isFinite() && it > 0.0 } ?: 0.0
    fun ModelUsage.safeTokens(): Long = tokens.coerceAtLeast(0L)

    val active = models.filter { it.safeTokens() > 0L || it.safeCost() > 0.0 }
    if (active.isEmpty()) return emptyList()
    val useCost = active.any { it.safeCost() > 0.0 }
    val totalBasis = if (useCost) active.sumOf { it.safeCost() } else active.sumOf { it.safeTokens() }.toDouble()
    if (!totalBasis.isFinite() || totalBasis <= 0.0) return emptyList()
    val sorted = if (useCost) {
        active.sortedWith(compareByDescending<ModelUsage> { it.safeCost() }.thenByDescending { it.safeTokens() })
    } else {
        active.sortedByDescending { it.safeTokens() }
    }
    return sorted.take(5).map { model ->
        val safeCost = model.safeCost()
        val safeTokens = model.safeTokens()
        val hasBasis = if (useCost) safeCost > 0.0 else safeTokens > 0L
        val basis = if (useCost) safeCost else safeTokens.toDouble()
        val fraction = if (hasBasis) (basis / totalBasis).toFloat().coerceIn(0f, 1f) else 0f
        ModelBreakdownRow(
            name = displayModelName(model.model),
            tokens = safeTokens,
            cost = safeCost.takeIf { useCost && it > 0.0 },
            shareFraction = fraction,
            sharePercent = if (hasBasis) (fraction * 100f).roundToInt().coerceIn(0, 100) else null,
        )
    }
}

/** Top models in a card, showing cost, token count, and share of the period's total. */
@Composable
private fun ModelsCard(models: List<ModelUsage>) {
    val rows = remember(models) { modelBreakdownRows(models) }
    if (rows.isEmpty()) return
    val shape = RoundedCornerShape(Theme[radii][radiusLarge])
    Column(
        Modifier
            .fillMaxWidth()
            .background(Theme[colors][surface], shape)
            .border(1.dp, Theme[colors][stroke], shape)
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        SectionTitle(stringResource(Res.string.sessions_insights_models))
        rows.forEach { row ->
            val tokensLabel = stringResource(Res.string.sessions_insights_tokens, compactCount(row.tokens))
            Column(Modifier.semantics(mergeDescendants = true) {}, verticalArrangement = Arrangement.spacedBy(5.dp)) {
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        row.name,
                        style = Theme[typography][body].copy(fontSize = 14.sp, fontWeight = FontWeight.Medium),
                        color = Theme[colors][text],
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    Text(
                        row.cost?.let { usd(it) } ?: tokensLabel,
                        style = Theme[typography][code].copy(
                            fontSize = 12.sp,
                            fontWeight = if (row.cost != null) FontWeight.SemiBold else FontWeight.Normal,
                        ),
                        color = Theme[colors][if (row.cost != null) text else textSecondary],
                        maxLines = 1,
                    )
                }
                if (row.cost != null || row.sharePercent != null) {
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (row.cost != null) {
                            Text(
                                tokensLabel,
                                style = Theme[typography][caption].copy(fontSize = 11.sp),
                                color = Theme[colors][textTertiary],
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                        } else {
                            Spacer(Modifier.weight(1f))
                        }
                        row.sharePercent?.let { share ->
                            Text(
                                "$share%",
                                style = Theme[typography][code].copy(fontSize = 11.sp),
                                color = Theme[colors][textMuted],
                                maxLines = 1,
                            )
                        }
                    }
                }
                Box(Modifier.fillMaxWidth().height(6.dp).background(Theme[colors][surface3], CircleShape)) {
                    if (row.shareFraction > 0f) {
                        Box(
                            Modifier
                                .fillMaxWidth(row.shareFraction.coerceAtLeast(0.03f))
                                .fillMaxHeight()
                                .background(Theme[colors][accent], CircleShape),
                        )
                    }
                }
            }
        }
    }
}

/** The most used, as mono chips with their counts in a card; [spoken] reads a chip from its name and count. */
@Composable
private fun Chips(title: String, rows: List<Pair<String, Long>>, spoken: StringResource) {
    val shown = rows.filter { it.second > 0 }.take(8)
    if (shown.isEmpty()) return
    val shape = RoundedCornerShape(Theme[radii][radiusLarge])
    Column(
        Modifier
            .fillMaxWidth()
            .background(Theme[colors][surface], shape)
            .border(1.dp, Theme[colors][stroke], shape)
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        SectionTitle(title)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            shown.forEach { (name, value) ->
                val said = stringResource(spoken, name, compactCount(value))
                Row(
                    Modifier
                        .heightIn(min = 30.dp)
                        .background(Theme[colors][surface2], CircleShape)
                        .border(1.dp, Theme[colors][stroke], CircleShape)
                        .padding(horizontal = 12.dp, vertical = 4.dp)
                        .clearAndSetSemantics { contentDescription = said },
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    val mono = Theme[typography][code].copy(fontSize = 12.sp)
                    Text(name, style = mono, color = Theme[colors][text], maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
                    Text(compactCount(value), style = mono, color = Theme[colors][textTertiary], maxLines = 1)
                }
            }
        }
    }
}

@Composable
private fun SectionTitle(text: String) {
    Text(
        text.uppercase(),
        style = Theme[typography][eyebrow],
        color = Theme[colors][textTertiary],
        modifier = Modifier.semantics {
            heading()
            contentDescription = text
        },
    )
}

/**
 * A short date in the user's language: "2026-10-03" → "Oct 3" in English, "3. Okt." in German. The month names
 * and the order come from the catalogue, read once here so the result also works in semantics blocks.
 */
@Composable
private fun rememberShortDate(): (String) -> String {
    val months = MONTHS.map { stringResource(it) }
    val pattern = stringResource(Res.string.sessions_short_date, "\u0000M", "\u0000D")
    return { iso -> shortDate(iso, months, pattern) }
}

/** [iso] ("2026-10-03") as [pattern] with its month from [months] and its day put in; [iso] as it is if it isn't one. */
internal fun shortDate(iso: String, months: List<String>, pattern: String): String {
    val parts = iso.split('-')
    val month = parts.getOrNull(1)?.toIntOrNull()?.let { months.getOrNull(it - 1) } ?: return iso
    val day = parts.getOrNull(2)?.toIntOrNull() ?: return iso
    return pattern.replace("\u0000M", month).replace("\u0000D", day.toString())
}

private val MONTHS = listOf(
    Res.string.sessions_month_1,
    Res.string.sessions_month_2,
    Res.string.sessions_month_3,
    Res.string.sessions_month_4,
    Res.string.sessions_month_5,
    Res.string.sessions_month_6,
    Res.string.sessions_month_7,
    Res.string.sessions_month_8,
    Res.string.sessions_month_9,
    Res.string.sessions_month_10,
    Res.string.sessions_month_11,
    Res.string.sessions_month_12,
)
