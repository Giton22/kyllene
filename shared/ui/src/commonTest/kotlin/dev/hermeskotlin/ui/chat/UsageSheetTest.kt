package dev.hermeskotlin.ui.chat

import androidx.compose.ui.unit.dp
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

    @Test
    fun statGridMaxPerRowUsesTwoColumnsOnPhonesAndScaledDesktop() {
        assertEquals(2, statGridMaxPerRow(maxWidth = 320.dp, fontScale = 1.0f))
        assertEquals(2, statGridMaxPerRow(maxWidth = 408.dp, fontScale = 1.0f))
        assertEquals(4, statGridMaxPerRow(maxWidth = 520.dp, fontScale = 1.0f))
        assertEquals(2, statGridMaxPerRow(maxWidth = 520.dp, fontScale = 1.25f))
        assertEquals(2, statGridMaxPerRow(maxWidth = 700.dp, fontScale = 1.4f))
    }
}
