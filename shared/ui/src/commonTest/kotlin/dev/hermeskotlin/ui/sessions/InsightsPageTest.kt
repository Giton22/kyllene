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
        assertEquals<List<Int?>>(listOf(79, 14, 6), rows.map { it.sharePercent })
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
        assertEquals<List<Int?>>(listOf(75, 25), rows.map { it.sharePercent })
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
        // Share is out of all seven active models (total = 28), not just the top five.
        assertEquals<Int?>(25, rows.first().sharePercent)
    }

    @Test
    fun modelBreakdownLeavesShareUnsetForUnpricedModelWhenCostIsPresent() {
        val rows = modelBreakdownRows(
            listOf(
                ModelUsage("claude-sonnet-5-5", inputTokens = 1_000_000, estimatedCost = 9.0),
                ModelUsage("local-qwen", inputTokens = 10_000_000, estimatedCost = 0.0),
            ),
        )

        assertEquals(listOf("Sonnet 5.5", "Local Qwen"), rows.map { it.name })
        assertEquals(9.0, rows[0].cost)
        assertEquals<Int?>(100, rows[0].sharePercent)
        assertNull(rows[1].cost)
        assertEquals(0f, rows[1].shareFraction)
        assertEquals<Int?>(null, rows[1].sharePercent)
    }

    @Test
    fun modelBreakdownIgnoresNegativeAndNonFiniteCostsAndEmptyInputs() {
        assertTrue(modelBreakdownRows(emptyList()).isEmpty())
        assertTrue(modelBreakdownRows(listOf(ModelUsage("idle", inputTokens = 0, estimatedCost = 0.0))).isEmpty())

        val rows = modelBreakdownRows(
            listOf(
                ModelUsage("model-a", inputTokens = 1_000, estimatedCost = 6.0),
                ModelUsage("model-b", inputTokens = 1_000, estimatedCost = 4.0),
                ModelUsage("model-neg", inputTokens = 5_000, estimatedCost = -5.0),
                ModelUsage("model-nan", inputTokens = 2_000, estimatedCost = Double.NaN),
                ModelUsage("model-inf", inputTokens = 1_500, estimatedCost = Double.POSITIVE_INFINITY),
            ),
        )

        assertEquals(listOf("Model A", "Model B", "Model Neg", "Model Nan", "Model Inf"), rows.map { it.name })
        assertEquals<List<Int?>>(listOf(60, 40, null, null, null), rows.map { it.sharePercent })
        assertEquals(listOf(6.0, 4.0, null, null, null), rows.map { it.cost })
    }
}
