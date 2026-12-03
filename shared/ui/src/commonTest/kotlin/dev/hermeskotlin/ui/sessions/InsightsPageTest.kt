package dev.hermeskotlin.ui.sessions

import dev.hermeskotlin.core.insights.ModelUsage
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class InsightsPageTest {

    @Test
    fun modelBreakdownOrdersByCostAndComputesShareWhenCostIsPresent() {
        val rows = modelBreakdownRows(
            listOf(
                ModelUsage("claude-haiku-4-5", inputTokens = 6_200_000, outputTokens = 410_000, estimatedCost = 7.9),
                ModelUsage("claude-sonnet-5-5", inputTokens = 29_100_000, outputTokens = 1_480_000, estimatedCost = 98.4),
                ModelUsage("claude-opus-5-5", inputTokens = 1_900_000, outputTokens = 120_000, estimatedCost = 17.6),
            ),
        )

        assertEquals(listOf("Sonnet 5.5", "Opus 5.5", "Haiku 4.5"), rows.map { it.name })
        assertEquals(listOf(98.4, 17.6, 7.9), rows.map { it.cost })
        assertEquals(listOf(79, 14, 6), rows.map { it.sharePercent })
    }

    @Test
    fun modelBreakdownFallsBackToTokensWhenCostIsAbsent() {
        val rows = modelBreakdownRows(
            listOf(
                ModelUsage("claude-haiku-4-5", inputTokens = 200, outputTokens = 50, estimatedCost = 0.0),
                ModelUsage("claude-sonnet-5-5", inputTokens = 700, outputTokens = 50, estimatedCost = 0.0),
            ),
        )

        assertEquals(listOf("Sonnet 5.5", "Haiku 4.5"), rows.map { it.name })
        assertTrue(rows.all { it.cost == null })
        assertEquals(listOf(75, 25), rows.map { it.sharePercent })
    }

    @Test
    fun modelBreakdownDropsEmptyModelsAndCapsAtFive() {
        val models = (1..7).map { i ->
            ModelUsage("model-$i", inputTokens = i * 1_000L, estimatedCost = i.toDouble())
        } + ModelUsage("unused", inputTokens = 0, estimatedCost = 0.0)

        val rows = modelBreakdownRows(models)

        assertEquals(5, rows.size)
        assertEquals("Model 7", rows.first().name)
        assertNull(rows.find { it.name.equals("unused", ignoreCase = true) })
    }
}
