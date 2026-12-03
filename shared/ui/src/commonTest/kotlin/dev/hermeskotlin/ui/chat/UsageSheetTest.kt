package dev.hermeskotlin.ui.chat

import kotlin.test.Test
import kotlin.test.assertEquals

class UsageSheetTest {
    @Test
    fun splitStatRowsBalancesFiveItemsAtFourPerRow() {
        val items = listOf("input", "output", "reasoning", "cacheRead", "cacheWrite")
        assertEquals(
            listOf(listOf("input", "output", "reasoning"), listOf("cacheRead", "cacheWrite")),
            splitStatRows(items, maxPerRow = 4),
        )
    }

    @Test
    fun splitStatRowsChunksNormallyForNarrowTwoColumnGrid() {
        val items = listOf("input", "output", "reasoning", "cacheRead")
        assertEquals(
            listOf(listOf("input", "output"), listOf("reasoning", "cacheRead")),
            splitStatRows(items, maxPerRow = 2),
        )
    }

    @Test
    fun splitStatRowsKeepsFourOrFewerOnSingleRowWhenWide() {
        val items = listOf("input", "output", "reasoning", "cacheRead")
        assertEquals(
            listOf(items),
            splitStatRows(items, maxPerRow = 4),
        )
    }
}
