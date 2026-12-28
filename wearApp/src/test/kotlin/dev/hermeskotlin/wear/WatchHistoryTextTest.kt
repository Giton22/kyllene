package dev.hermeskotlin.wear

import dev.hermeskotlin.wearlink.HistoryMessage
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class WatchHistoryTextTest {
    @Test
    fun aReplyShownBeforeItsRootLoadsCannotStartANestedThread() {
        val reply = HistoryMessage("bot:9", "assistant", "Answer", replyThreadRow = 9, replyThreadRoot = 1)
        assertEquals(null, reply.threadActionRow)
        assertEquals(9L, reply.copy(replyThreadRoot = null).threadActionRow)
    }

    @Test
    fun independentlyRenderedPartsKeepEmojiCharactersTogether() {
        val text = "word".repeat(149) + "abc😀\r\n" + "| tall | table |\r\n".repeat(80)
        val parts = historyTextParts(text)
        assertEquals(text, parts.joinToString(""))
        assertFalse(parts.any { it.last().isHighSurrogate() || it.first().isLowSurrogate() })
    }
}
