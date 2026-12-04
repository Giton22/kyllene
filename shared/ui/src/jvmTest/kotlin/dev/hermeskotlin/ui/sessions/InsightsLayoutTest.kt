package dev.hermeskotlin.ui.sessions

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.v2.runSkikoComposeUiTest
import androidx.compose.ui.unit.Density
import com.composeunstyled.theme.ColorScheme
import dev.hermeskotlin.core.insights.ModelUsage
import dev.hermeskotlin.core.insights.UsageDay
import dev.hermeskotlin.core.insights.UsageReport
import dev.hermeskotlin.core.insights.UsageTotals
import dev.hermeskotlin.designsystem.HermesTheme
import dev.hermeskotlin.designsystem.LocalDesktopLayout
import dev.hermeskotlin.ui.ProvideAppLanguage
import dev.hermeskotlin.ui.preview.HeraldPreview
import dev.hermeskotlin.ui.preview.PageSamples
import dev.hermeskotlin.ui.preview.PreviewScene
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertTrue

/** Layout checks for [InsightsView]: KPI strip density, narrow fit, and mixed priced/unpriced models. */
@OptIn(ExperimentalTestApi::class)
class InsightsLayoutTest {

    @Test
    fun metricStripStaysThreeColumnsAt304dpAnd310dp() {
        for (widthDp in listOf(304f, 310f)) {
            runSkikoComposeUiTest(size = Size(widthDp, 800f), density = Density(1f)) {
                setContent {
                    ProvideAppLanguage("en") {
                        CompositionLocalProvider(LocalDesktopLayout provides (widthDp == 304f)) {
                            HermesTheme(ColorScheme.Dark) {
                                Box(Modifier.fillMaxSize()) {
                                    InsightsView(PageSamples.insights(), onBack = {}, onSelectPeriod = {}, onRetry = {}, place = "homelab")
                                }
                            }
                        }
                    }
                }
                waitUntil { onAllNodes(hasText("chats", substring = true)).fetchSemanticsNodes().isNotEmpty() }
                val chats = onNode(hasText("chats", substring = true)).fetchSemanticsNode().boundsInRoot
                val tokens = onNode(hasText("tokens in and out", substring = true)).fetchSemanticsNode().boundsInRoot
                val cache = onNode(hasText("prompt from cache", substring = true)).fetchSemanticsNode().boundsInRoot
                assertTrue(abs(chats.top - tokens.top) < 2f && abs(tokens.top - cache.top) < 2f, "KPI strip stacked unexpectedly at ${widthDp}dp")
                assertTrue(chats.right <= tokens.left + 2f && tokens.right <= cache.left + 2f, "KPI cells overlapped at ${widthDp}dp")
                assertTrue(cache.right <= widthDp, "KPI strip overflowed ${widthDp}dp")
            }
        }
    }

    @Test
    fun metricStripStacksWhenFontScaleCrowds304dpSidebar() {
        val widthDp = 304f
        runSkikoComposeUiTest(size = Size(widthDp, 800f), density = Density(1f, fontScale = 1.25f)) {
            setContent {
                ProvideAppLanguage("en") {
                    CompositionLocalProvider(
                        LocalDesktopLayout provides true,
                        LocalDensity provides Density(1f, fontScale = 1.25f),
                    ) {
                        HermesTheme(ColorScheme.Light) {
                            Box(Modifier.fillMaxSize()) {
                                InsightsView(PageSamples.insights(), onBack = {}, onSelectPeriod = {}, onRetry = {}, place = "homelab")
                            }
                        }
                    }
                }
            }
            waitUntil { onAllNodes(hasText("chats", substring = true)).fetchSemanticsNodes().isNotEmpty() }
            val chats = onNode(hasText("chats", substring = true)).fetchSemanticsNode().boundsInRoot
            val tokens = onNode(hasText("tokens in and out", substring = true)).fetchSemanticsNode().boundsInRoot
            val cache = onNode(hasText("prompt from cache", substring = true)).fetchSemanticsNode().boundsInRoot
            assertTrue(tokens.top >= chats.bottom - 1f, "Expected stacked KPI strip at 304dp and 1.25x font scale")
            assertTrue(cache.top >= tokens.bottom - 1f, "Expected stacked KPI strip at 304dp and 1.25x font scale")
        }
    }

    @Test
    fun modelsCardOmitsZeroPercentForUnpricedModel() {
        val report = UsageReport(
            daily = listOf(UsageDay(day = "2026-10-03", inputTokens = 1_000_000, estimatedCost = 9.0, sessions = 2, apiCalls = 4)),
            byModel = listOf(
                ModelUsage("claude-sonnet-5-5", inputTokens = 1_000_000, estimatedCost = 9.0, sessions = 1),
                ModelUsage("local-qwen", inputTokens = 10_000_000, estimatedCost = 0.0, sessions = 1),
            ),
            totals = UsageTotals(input = 11_000_000, estimatedCost = 9.0, sessions = 2, apiCalls = 4),
            periodDays = 7,
        )
        runSkikoComposeUiTest(size = Size(360f, 800f), density = Density(1f)) {
            setContent {
                ProvideAppLanguage("en") {
                    HermesTheme(ColorScheme.Dark) {
                        Box(Modifier.fillMaxSize()) {
                            InsightsView(InsightsUiState(report = report, loading = false), onBack = {}, onSelectPeriod = {}, onRetry = {})
                        }
                    }
                }
            }
            waitUntil { onAllNodes(hasText("Sonnet 5.5", substring = true)).fetchSemanticsNodes().isNotEmpty() }
            val pricedTexts = onNode(hasText("Sonnet 5.5", substring = true))
                .fetchSemanticsNode().config[SemanticsProperties.Text].map { it.text }
            val unpricedTexts = onNode(hasText("Local Qwen", substring = true))
                .fetchSemanticsNode().config[SemanticsProperties.Text].map { it.text }
            assertTrue(pricedTexts.any { it == "100%" }, "Priced model should show 100% share: $pricedTexts")
            assertTrue(unpricedTexts.none { it.endsWith("%") }, "Unpriced model should not show a share percentage: $unpricedTexts")
        }
    }

    @Test
    fun insightsPreviewFitsPhoneAndDesktopInBothThemes() {
        for (dark in listOf(false, true)) {
            runSkikoComposeUiTest(size = Size(360f, 800f), density = Density(1f)) {
                setContent {
                    ProvideAppLanguage("en") {
                        HeraldPreview(PreviewScene.Insights, dark = dark)
                    }
                }
                waitUntil { onAllNodes(hasText("Tokens by day", substring = true)).fetchSemanticsNodes().isNotEmpty() }
                val chart = onNode(hasText("Tokens by day", substring = true)).fetchSemanticsNode().boundsInRoot
                assertTrue(chart.left >= 0f && chart.right <= 360f, "Chart overflowed 360dp phone drawer (dark=$dark)")
            }

            runSkikoComposeUiTest(size = Size(1280f, 800f), density = Density(1f)) {
                setContent {
                    ProvideAppLanguage("en") {
                        CompositionLocalProvider(LocalDesktopLayout provides true) {
                            HermesTheme(if (dark) ColorScheme.Dark else ColorScheme.Light) {
                                Box(Modifier.fillMaxSize()) {
                                    InsightsView(PageSamples.insights(), onBack = {}, onSelectPeriod = {}, onRetry = {}, place = "homelab")
                                }
                            }
                        }
                    }
                }
                waitUntil { onAllNodes(hasText("Models", ignoreCase = true)).fetchSemanticsNodes().isNotEmpty() }
                val chart = onNode(hasText("Tokens by day", substring = true)).fetchSemanticsNode().boundsInRoot
                val models = onNode(hasText("Models", ignoreCase = true)).fetchSemanticsNode().boundsInRoot
                assertTrue(models.left > chart.right, "Expected two-column desktop layout at 1280dp (dark=$dark)")
                assertTrue(models.right <= 1280f, "Models column overflowed 1280dp desktop width (dark=$dark)")
            }
        }
    }
}
