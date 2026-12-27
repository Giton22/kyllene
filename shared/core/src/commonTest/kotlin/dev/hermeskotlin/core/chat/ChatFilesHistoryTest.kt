package dev.hermeskotlin.core.chat

import dev.hermeskotlin.core.sessions.SessionMessage
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ChatFilesHistoryTest {
    @Test
    fun findsFilteredMatchesAcrossPagesAndKeepsOverflow() = runTest {
        val rows = (1L..120).map { id ->
            row(id, when (id) {
                2L -> "MEDIA:/output/earlier.pdf"
                8L -> "MEDIA:/output/middle.pdf"
                55L -> "MEDIA:/output/latest.pdf"
                110L -> "MEDIA:/output/photo.png"
                else -> return@map row(id, "Prompt", "user")
            })
        }
        val offsets = mutableListOf<Int>()
        val history = ChatFilesHistory { offset, limit ->
            offsets += offset
            rows.dropLast(offset).takeLast(limit)
        }

        val result = history.loadThrough(2, images = false)
        assertEquals(listOf("photo.png", "latest.pdf", "middle.pdf", "earlier.pdf"), result.names())
        assertEquals(listOf(0, 60), offsets)
        assertTrue(result.hasOlder)
        assertFalse(result.failed)

        assertEquals(result, history.loadThrough(3, images = false))
        assertEquals(listOf(0, 60), offsets)
    }

    @Test
    fun skipsOverlapWhenNewRowsArriveAndKeepsTheLatestDelivery() = runTest {
        val rows = (1L..120).map { id ->
            row(id, when (id) {
                1L -> "MEDIA:/output/first.pdf"
                60L, 115L -> "MEDIA:/output/reused.pdf"
                else -> return@map row(id, "Prompt", "user")
            })
        }
        val offsets = mutableListOf<Int>()
        val history = ChatFilesHistory { offset, limit ->
            offsets += offset
            val current = if (offset == 0) rows else rows + listOf(row(121), row(122))
            current.dropLast(offset).takeLast(limit)
        }

        val result = history.loadThrough(3)
        assertEquals(listOf("reused.pdf", "first.pdf"), result.names())
        assertEquals(115.0, result.entries.first().timestamp)
        assertEquals(listOf(0, 60, 120), offsets)
        assertFalse(result.hasOlder)
        assertFalse(result.failed)
    }

    @Test
    fun joinsToolCallsToResultsAcrossPageBoundariesAndSuppressesTheEcho() = runTest {
        val toolCalls = buildJsonArray {
            add(buildJsonObject {
                put("id", "image")
                put("function", buildJsonObject { put("name", IMAGE_GENERATE_TOOL) })
            })
        }
        val rows = listOf(
            row(1, "Draw a picture", "user"),
            row(2).copy(toolCalls = toolCalls),
            row(3, """{"success":true,"host_image":"/output/image.png","agent_visible_image":"/sandbox/echo.png"}""", "tool")
                .copy(toolCallId = "image"),
            row(4, "MEDIA:/sandbox/echo.png"),
            row(5, "New prompt", "user"),
            row(6, "MEDIA:/output/notes.pdf"),
        ) + (7L..62).map { row(it, role = "system") }
        val history = ChatFilesHistory { offset, limit -> rows.dropLast(offset).takeLast(limit) }

        val result = history.loadThrough(2)
        assertEquals(listOf("notes.pdf", "image.png"), result.names())
        assertTrue(result.entries.last().media.generated)
        assertFalse(result.hasOlder)

        // No prompt on the first page. Do not expose the sandbox path as a second file.
        val longTurn = rows.map { if (it.id == 5L) row(5, role = "system") else it }
        val split = ChatFilesHistory { offset, limit -> longTurn.dropLast(offset).takeLast(limit) }
        assertEquals(sharedChatMedia(historyToMessages(longTurn)), split.loadThrough(2).entries)
    }

    @Test
    fun boundsSparseReadsAndRetriesTheFailedOffset() = runTest {
        val rows = listOf(row(1, "MEDIA:/output/old.pdf")) + (2L..250).map { row(it) }
        val offsets = mutableListOf<Int>()
        var fail = true
        val history = ChatFilesHistory { offset, limit ->
            offsets += offset
            if (offset == 240 && fail) null else rows.dropLast(offset).takeLast(limit)
        }

        val sparse = history.loadThrough(1)
        assertEquals(emptyList(), sparse.entries)
        assertEquals(listOf(0, 60, 120, 180), offsets)
        assertTrue(sparse.hasOlder)
        assertFalse(sparse.failed)

        val unavailable = history.loadThrough(1)
        assertTrue(unavailable.hasOlder)
        assertTrue(unavailable.failed)

        fail = false
        val retried = history.loadThrough(1)
        assertEquals(listOf("old.pdf"), retried.names())
        assertEquals(listOf(0, 60, 120, 180, 240, 240), offsets)
        assertFalse(retried.hasOlder)
        assertFalse(retried.failed)
    }

    private fun row(id: Long, content: String = "", role: String = "assistant") =
        SessionMessage(id = id, role = role, content = JsonPrimitive(content), timestamp = id.toDouble())

    private fun ChatFilesHistoryResult.names() = entries.map { it.media.name }
}
