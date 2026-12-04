package dev.hermeskotlin.ui.chat

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.v2.runSkikoComposeUiTest
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.composeunstyled.theme.ColorScheme
import dev.hermeskotlin.core.chat.ContextBreakdown
import dev.hermeskotlin.core.chat.ContextCategory
import dev.hermeskotlin.core.sessions.SessionTotals
import dev.hermeskotlin.designsystem.HermesTheme
import dev.hermeskotlin.designsystem.LocalDesktopLayout
import dev.hermeskotlin.ui.ProvideAppLanguage
import dev.hermeskotlin.ui.applyAppLanguage
import dev.hermeskotlin.ui.preview.PageSamples
import java.util.Locale
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class UsageSheetLayoutTest {
    private val defaultLocale = Locale.getDefault()

    @AfterTest
    fun restoreLocale() {
        applyAppLanguage(null)
        Locale.setDefault(defaultLocale)
    }

    @Test
    fun modelCallsBadgeDoesNotClipLocalizedOrScaledLabels() {
        val cases = listOf(
            Triple("pt-BR", "chamadas ao modelo", 1.0f),
            Triple("es", "llamadas al modelo", 1.0f),
            Triple("fr", "appels au modèle", 1.2f),
            Triple("de", "Modellaufrufe", 1.5f),
        )
        for ((tag, expected, scale) in cases) {
            runSkikoComposeUiTest(size = Size(1280f, 800f), density = Density(1f, scale)) {
                setContent {
                    ProvideAppLanguage(tag) {
                        CompositionLocalProvider(LocalDesktopLayout provides true, LocalDensity provides Density(1f, scale)) {
                            HermesTheme(ColorScheme.Dark) {
                                Box(Modifier.size(1280.dp, 800.dp)) {
                                    UsageSheetView(visible = true, state = PageSamples.usage, live = PageSamples.liveUsage, onDismiss = {})
                                }
                            }
                        }
                    }
                }
                waitUntil { onAllNodes(hasText(expected), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
                val layout = textLayoutOf(onNode(hasText(expected), useUnmergedTree = true))
                assertNotClipped(layout, "'$expected' ($tag at ${scale}x) in model calls badge")
            }
        }
    }

    @Test
    fun statTileLabelsDoNotClipOnWidePhoneDesktopOrLargeFontScale() {
        val fiveStats = UsageSheetState(
            totals = SessionTotals(
                inputTokens = 184_200,
                outputTokens = 6_120,
                reasoningTokens = 2_400,
                cacheReadTokens = 512_800,
                cacheWriteTokens = 12_500,
                apiCalls = 14,
                estimatedCostUsd = 0.86,
                model = "claude-sonnet-5-5",
            ),
        )

        // 448 dp wide phone (408 dp content width) in Hungarian: cache tiles stay single-line and distinguishable.
        runSkikoComposeUiTest(size = Size(448f, 800f), density = Density(1f, 1f)) {
            setContent {
                ProvideAppLanguage("hu") {
                    CompositionLocalProvider(LocalDesktopLayout provides false) {
                        HermesTheme(ColorScheme.Dark) {
                            Box(Modifier.size(448.dp, 800.dp)) {
                                UsageSheetView(visible = true, state = fiveStats, live = null, onDismiss = {})
                            }
                        }
                    }
                }
            }
            waitUntil { onAllNodes(hasText("Gyorsítótárból"), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
            val fromCache = textLayoutOf(onNode(hasText("Gyorsítótárból"), useUnmergedTree = true))
            val toCache = textLayoutOf(onNode(hasText("Gyorsítótárba"), useUnmergedTree = true))
            assertNotClipped(fromCache, "Hungarian 'From cache' on 448 dp phone")
            assertNotClipped(toCache, "Hungarian 'To cache' on 448 dp phone")
            assertEquals(1, fromCache.lineCount)
            assertEquals(1, toCache.lineCount)
        }

        // Desktop 1280 dp at 1.3x font scale in German: "Aus dem Cache" must not clip.
        runSkikoComposeUiTest(size = Size(1280f, 800f), density = Density(1f, 1.3f)) {
            setContent {
                ProvideAppLanguage("de") {
                    CompositionLocalProvider(LocalDesktopLayout provides true, LocalDensity provides Density(1f, 1.3f)) {
                        HermesTheme(ColorScheme.Dark) {
                            Box(Modifier.size(1280.dp, 800.dp)) {
                                UsageSheetView(visible = true, state = fiveStats, live = null, onDismiss = {})
                            }
                        }
                    }
                }
            }
            waitUntil { onAllNodes(hasText("Aus dem Cache"), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
            assertNotClipped(
                textLayoutOf(onNode(hasText("Aus dem Cache"), useUnmergedTree = true)),
                "German 'Aus dem Cache' at 1.3x font scale on desktop",
            )
        }

        // 360 dp phone at 1.8x accessibility font scale in Hungarian: cache labels wrap rather than clipping.
        runSkikoComposeUiTest(size = Size(360f, 800f), density = Density(1f, 1.8f)) {
            setContent {
                ProvideAppLanguage("hu") {
                    CompositionLocalProvider(LocalDesktopLayout provides false, LocalDensity provides Density(1f, 1.8f)) {
                        HermesTheme(ColorScheme.Light) {
                            Box(Modifier.size(360.dp, 800.dp)) {
                                UsageSheetView(visible = true, state = fiveStats, live = null, onDismiss = {})
                            }
                        }
                    }
                }
            }
            waitUntil { onAllNodes(hasText("Gyorsítótárból"), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
            assertNotClipped(
                textLayoutOf(onNode(hasText("Gyorsítótárból"), useUnmergedTree = true)),
                "Hungarian 'From cache' at 1.8x font scale on 360 dp phone",
            )
            assertNotClipped(
                textLayoutOf(onNode(hasText("Gyorsítótárba"), useUnmergedTree = true)),
                "Hungarian 'To cache' at 1.8x font scale on 360 dp phone",
            )
        }
    }

    @Test
    fun contextLegendLabelsDoNotClipOn360DpPhone() {
        val state = UsageSheetState(
            breakdown = ContextBreakdown(
                categories = listOf(
                    ContextCategory("system_prompt", "System prompt", 3_800),
                    ContextCategory("tool_definitions", "Tool definitions", 14_200),
                    ContextCategory("subagent_definitions", "Subagent definitions", 6_300),
                    ContextCategory("conversation", "Conversation", 38_700),
                ),
                used = 63_000,
                max = 200_000,
                estimated = false,
                files = emptyList(),
            ),
        )

        runSkikoComposeUiTest(size = Size(360f, 800f), density = Density(1f, 1f)) {
            setContent {
                ProvideAppLanguage("en") {
                    CompositionLocalProvider(LocalDesktopLayout provides false) {
                        HermesTheme(ColorScheme.Light) {
                            Box(Modifier.size(360.dp, 800.dp)) {
                                UsageSheetView(visible = true, state = state, live = null, onDismiss = {})
                            }
                        }
                    }
                }
            }
            waitUntil { onAllNodes(hasText("Subagent definitions"), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
            val toolDefs = textLayoutOf(onNode(hasText("Tool definitions"), useUnmergedTree = true))
            val subagentDefs = textLayoutOf(onNode(hasText("Subagent definitions"), useUnmergedTree = true))
            assertEquals(1, toolDefs.lineCount, "Expected 'Tool definitions' to stay single-line on 360 dp phone at 1.0x")
            assertNotClipped(toolDefs, "'Tool definitions' on 360 dp phone")
            assertNotClipped(subagentDefs, "'Subagent definitions' on 360 dp phone")
        }

        // At 1.25x font scale on 360 dp phone, standard category names must not clip either.
        runSkikoComposeUiTest(size = Size(360f, 800f), density = Density(1f, 1.25f)) {
            setContent {
                ProvideAppLanguage("en") {
                    CompositionLocalProvider(LocalDesktopLayout provides false, LocalDensity provides Density(1f, 1.25f)) {
                        HermesTheme(ColorScheme.Light) {
                            Box(Modifier.size(360.dp, 800.dp)) {
                                UsageSheetView(visible = true, state = state, live = null, onDismiss = {})
                            }
                        }
                    }
                }
            }
            waitUntil { onAllNodes(hasText("Tool definitions"), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
            assertNotClipped(
                textLayoutOf(onNode(hasText("Tool definitions"), useUnmergedTree = true)),
                "'Tool definitions' at 1.25x font scale on 360 dp phone",
            )
            assertNotClipped(
                textLayoutOf(onNode(hasText("System prompt"), useUnmergedTree = true)),
                "'System prompt' at 1.25x font scale on 360 dp phone",
            )
        }
    }

    @Test
    fun statGridUsesTwoColumnsOn360DpPhoneAndFourColumnsOnDesktop() {
        runSkikoComposeUiTest(size = Size(360f, 800f), density = Density(1f, 1f)) {
            setContent {
                ProvideAppLanguage("en") {
                    CompositionLocalProvider(LocalDesktopLayout provides false) {
                        HermesTheme(ColorScheme.Dark) {
                            Box(Modifier.size(360.dp, 800.dp)) {
                                UsageSheetView(visible = true, state = PageSamples.usage, live = PageSamples.liveUsage, onDismiss = {})
                            }
                        }
                    }
                }
            }
            waitUntil { onAllNodes(hasText("From cache"), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
            val inputTop = onNode(hasText("Input"), useUnmergedTree = true).fetchSemanticsNode().boundsInRoot.top
            val outputTop = onNode(hasText("Output"), useUnmergedTree = true).fetchSemanticsNode().boundsInRoot.top
            val reasoningTop = onNode(hasText("Reasoning"), useUnmergedTree = true).fetchSemanticsNode().boundsInRoot.top
            val fromCacheTop = onNode(hasText("From cache"), useUnmergedTree = true).fetchSemanticsNode().boundsInRoot.top
            assertEquals(inputTop, outputTop)
            assertEquals(reasoningTop, fromCacheTop)
            assertTrue(reasoningTop > inputTop, "Expected 2-column layout on 360 dp phone")
            assertEquals(1, textLayoutOf(onNode(hasText("From cache"), useUnmergedTree = true)).lineCount)
            assertEquals(1, textLayoutOf(onNode(hasText("Reasoning"), useUnmergedTree = true)).lineCount)
        }

        runSkikoComposeUiTest(size = Size(1280f, 800f), density = Density(1f, 1f)) {
            setContent {
                ProvideAppLanguage("en") {
                    CompositionLocalProvider(LocalDesktopLayout provides true) {
                        HermesTheme(ColorScheme.Light) {
                            Box(Modifier.size(1280.dp, 800.dp)) {
                                UsageSheetView(visible = true, state = PageSamples.usage, live = PageSamples.liveUsage, onDismiss = {})
                            }
                        }
                    }
                }
            }
            waitUntil { onAllNodes(hasText("From cache"), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
            val inputTop = onNode(hasText("Input"), useUnmergedTree = true).fetchSemanticsNode().boundsInRoot.top
            val fromCacheTop = onNode(hasText("From cache"), useUnmergedTree = true).fetchSemanticsNode().boundsInRoot.top
            assertEquals(inputTop, fromCacheTop, "Expected single 4-column row on 1280 dp desktop")
        }
    }

    private fun assertNotClipped(layout: TextLayoutResult, label: String) {
        val lastLine = layout.lineCount - 1
        assertFalse(
            layout.isLineEllipsized(lastLine),
            "$label was ellipsized on line $lastLine (size=${layout.size}, maxW=${layout.layoutInput.constraints.maxWidth})",
        )
        assertFalse(
            layout.didOverflowHeight,
            "$label overflowed vertically (size=${layout.size}, lines=${layout.lineCount})",
        )
        val maxLineRight = (0 until layout.lineCount).maxOf { layout.getLineRight(it) }
        assertTrue(
            maxLineRight <= layout.layoutInput.constraints.maxWidth + 1f,
            "$label exceeded available width ($maxLineRight > ${layout.layoutInput.constraints.maxWidth})",
        )
    }

    private fun textLayoutOf(interaction: SemanticsNodeInteraction): TextLayoutResult {
        val node: SemanticsNode = interaction.fetchSemanticsNode()
        val results = mutableListOf<TextLayoutResult>()
        val action = node.config[SemanticsActions.GetTextLayoutResult].action
        assertTrue(action != null && action.invoke(results) && results.isNotEmpty(), "Expected TextLayoutResult for ${node.config}")
        return results.first()
    }
}
