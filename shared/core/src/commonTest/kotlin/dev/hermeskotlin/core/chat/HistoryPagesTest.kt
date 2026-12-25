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
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HistoryPagesTest {

    private fun row(id: Long, role: String = if (id % 2 == 1L) "user" else "assistant") = SessionMessage(id = id, role = role)

    private fun visibleUser(id: Long, text: String = "Ask $id") = SessionMessage(id = id, role = "user", content = JsonPrimitive(text))

    private fun visibleAssistant(id: Long, text: String = "Done $id") = SessionMessage(id = id, role = "assistant", content = JsonPrimitive(text))

    private fun wake(id: Long) = SessionMessage(
        id = id, role = "user", content = JsonPrimitive("Message from scheduler: Wake up"),
        displayKind = "internal_notification",
    )

    private fun hiddenAssistant(id: Long) = SessionMessage(
        id = id, role = "assistant", content = JsonPrimitive("[SILENT]"), displayKind = "hidden",
    )

    private fun toolResult(id: Long, callId: String? = null) =
        SessionMessage(id = id, role = "tool", content = JsonPrimitive("Result"), toolCallId = callId)

    private fun hiddenSubmission(id: Long) = SessionMessage(
        id = id, role = "user", displayKind = "hidden", displayMetadata = JsonPrimitive("""{"submission_id":"new"}"""),
    )

    private fun hiddenReaction(id: Long) = SessionMessage(
        id = id, role = "user", content = JsonPrimitive(checkNotNull(ReplyReaction.Explain.prompt("Reply"))),
        displayKind = "hidden",
    )

    private fun calls(vararg ids: String) = buildJsonArray {
        ids.forEach { id ->
            add(buildJsonObject {
                put("id", id)
                put("function", buildJsonObject { put("name", "terminal") })
            })
        }
    }

    private fun ids(rows: List<SessionMessage>?) = rows?.map { it.id }

    @Test
    fun aFullPageStartsAtItsFirstPrompt() {
        val page = listOf(row(4, "tool"), row(5, "assistant"), row(6, "user"), row(7, "assistant"))

        assertEquals(listOf(6L, 7L), ids(page.fromFirstTurn()))
    }

    @Test
    fun aPageWithoutAPromptIsKeptWhole() {
        val page = listOf(row(4, "assistant"), row(5, "tool"), row(6, "assistant"))

        assertEquals(listOf(4L, 5L, 6L), ids(page.fromFirstTurn()))
    }

    @Test
    fun hiddenContextIsNoTurnStart() {
        val page = listOf(row(4, "assistant"), SessionMessage(id = 5, role = "user", displayKind = "hidden"), row(6, "assistant"), row(7, "user"))

        assertEquals(listOf(7L), ids(page.fromFirstTurn()))
    }

    @Test
    fun aHiddenSubmissionStartsACompleteTurnOnThePage() {
        val prompt = SessionMessage(
            id = 5, role = "user", displayKind = "hidden", displayMetadata = JsonPrimitive("""{"submission_id":"new"}"""),
        )
        val page = listOf(row(4, "assistant"), prompt, row(6, "assistant"), row(7, "user"))

        assertEquals(listOf(5L, 6L, 7L), ids(page.fromFirstTurn()))
    }

    @Test
    fun theFirstHiddenReactionStartsACompleteTurnOnThePage() {
        val reaction = SessionMessage(
            id = 5, role = "user", content = JsonPrimitive(checkNotNull(ReplyReaction.Explain.prompt("Reply"))), displayKind = "hidden",
        )
        val page = listOf(row(4, "assistant"), reaction, row(6, "assistant"), row(7, "user"))

        assertEquals(listOf(5L, 6L, 7L), ids(page.fromFirstTurn()))
    }

    @Test
    fun aCompactionReminderIsNoTurnStart() {
        val taskList = SessionMessage(id = 5, role = "user", content = JsonPrimitive(
            "[Your active task list was preserved across context compression]\n- [>] 1. Draft (in_progress)"))
        val page = listOf(row(4, "assistant"), taskList, row(6, "assistant"), row(7, "user"))

        assertEquals(listOf(7L), ids(page.fromFirstTurn()))
    }

    @Test
    fun theNewestPageReplacesTheTailItOverlaps() {
        val loaded = (1L..6L).map { row(it) }

        assertEquals((1L..8L).toList(), ids(loaded.withNewest((5L..8L).map { row(it) })))
    }

    @Test
    fun rowsAnUndoTookAreDropped() {
        val loaded = (1L..6L).map { row(it) }

        // Rows 5 and 6 were undone; the page reaches back to 3 and ends there.
        assertEquals((1L..4L).toList(), ids(loaded.withNewest((3L..4L).map { row(it) })))
    }

    @Test
    fun aPageThatDoesntReachTheLoadedRowsCantBeJoined() {
        assertNull((1L..6L).map { row(it) }.withNewest((9L..12L).map { row(it) }))
        assertEquals(listOf(9L), ids(emptyList<SessionMessage>().withNewest(listOf(row(9)))))
    }

    @Test
    fun aShortNewestPageIsTheWholeTranscript() {
        val loaded = (1L..100L).map { row(it) }

        assertEquals(listOf(1L, 2L), ids(loaded.afterNewestPage(listOf(row(1), row(2)))))
    }

    @Test
    fun aFullNewestPageJoinsWhenOverlapPrecedesItsFirstPrompt() {
        val loaded = (1L..6L).map { row(it) }
        val page = listOf(row(6, "assistant"), row(7, "assistant"), row(8, "user"), row(9, "assistant"))

        assertEquals((1L..9L).toList(), ids(loaded.afterNewestPage(page, limit = 4)))
        assertEquals(listOf(8L, 9L), ids(emptyList<SessionMessage>().afterNewestPage(page, limit = 4)))
    }

    @Test
    fun aFullNewestPageJoinsFromItsFirstPromptWhenTheLoadedRowsWereTrimmed() {
        // The loaded rows are a page trimmed to its first prompt (5), so the turn's tail before it isn't loaded.
        // One row came since: the newest page now starts in that tail (3), and still meets the rows at 5.
        val loaded = listOf(row(5), row(6), row(7), row(8))
        val page = listOf(row(3, "assistant"), row(4, "tool"), row(5), row(6), row(7), row(8), row(9, "assistant"))

        assertEquals((5L..9L).toList(), ids(loaded.afterNewestPage(page, limit = 7)))
    }

    @Test
    fun displayableCountSkipsHiddenWakeRowsAndToolResults() {
        val rows = listOf(
            visibleUser(1),
            visibleAssistant(2),
            hiddenAssistant(3),
            SessionMessage(
                id = 4, role = "assistant", content = JsonPrimitive(""), displayKind = "hidden",
                toolCalls = calls("call-1"),
            ),
            toolResult(5, "call-1"),
            wake(6),
        )

        assertEquals(2, rows.displayableMessageCount())
    }

    @Test
    fun aVisibleToolStepAndItsResultBothCount() {
        val rows = listOf(
            SessionMessage(
                id = 1, role = "assistant", content = JsonPrimitive(""), toolCalls = calls("call-1"),
            ),
            toolResult(2, "call-1"),
        )

        assertEquals(2, rows.displayableMessageCount())
    }

    @Test
    fun aQuotaFillsFromSeveralRawPagesSkippingHiddenRows() = runTest {
        val calls = mutableListOf<Pair<Int, Int>>()
        // Real API order: offset 0 is the newest page, and larger offsets reach further back in time.
        val pages = mapOf(
            0 to listOf(wake(5), toolResult(6)),
            2 to listOf(wake(3), hiddenAssistant(4)),
            4 to listOf(visibleUser(1), visibleAssistant(2)),
        )

        val page = assertNotNull(readDisplayablePage(
            fetch = { offset, limit ->
                calls += offset to limit
                pages[offset]
            },
            need = 2,
            limit = 2,
        ))

        assertEquals(listOf(0 to 2, 2 to 2, 4 to 2), calls)
        assertEquals(listOf(1L, 2L, 3L, 4L, 5L, 6L), ids(page.rows))
        assertEquals(6, page.rawCount)
        assertFalse(page.exhausted)
        assertTrue(page.hasOlderRaw)
    }

    @Test
    fun aShortPageEndsTheHistoryAndSetsNoOlder() = runTest {
        val page = assertNotNull(readDisplayablePage(
            fetch = { _, _ -> listOf(wake(1)) },
            need = 2,
            limit = 2,
        ))

        assertTrue(page.exhausted)
        assertFalse(page.hasOlderRaw)
        assertEquals(listOf(1L), ids(page.rows))
        assertEquals(1, page.rawCount)
    }

    @Test
    fun aFailedFetchReturnsNull() = runTest {
        assertNull(readDisplayablePage(
            fetch = { _, _ -> null },
            need = 2,
            limit = 2,
        ))
    }

    @Test
    fun aPageCrossingTheQuotaCutsOldestRowsToNeed() = runTest {
        val pages = mapOf(
            0 to listOf(wake(4), hiddenAssistant(5), visibleAssistant(6)),
            3 to listOf(visibleUser(1), visibleAssistant(2), visibleUser(3)),
        )
        val offsets = mutableListOf<Int>()

        val page = assertNotNull(readDisplayablePage(
            fetch = { offset, _ ->
                offsets += offset
                pages[offset]
            },
            need = 2,
            limit = 3,
        ))

        assertEquals(listOf(0, 3), offsets)
        assertEquals(listOf(3L, 4L, 5L, 6L), ids(page.rows))
        assertEquals(2, page.rows.displayableMessageCount())
        assertEquals(4, page.rawCount)
        assertFalse(page.exhausted)
        assertTrue(page.hasOlderRaw)
    }

    @Test
    fun aKeptAssistantReplyKeepsItsPrompt() = runTest {
        val pages = mapOf(
            0 to listOf(wake(3), visibleAssistant(4)),
            2 to listOf(visibleUser(1), visibleAssistant(2)),
        )

        val page = assertNotNull(readDisplayablePage(
            fetch = { offset, _ -> pages[offset] },
            need = 2,
            limit = 2,
        ))

        assertEquals(listOf(1L, 2L, 3L, 4L), ids(page.rows))
        assertEquals(1L, page.rows.first().id)
        assertEquals(4, page.rawCount)
        assertFalse(page.exhausted)
    }

    @Test
    fun aPageCutInsideAHiddenSubmissionTurnStartsWithTheSubmission() = runTest {
        val all = listOf(
            visibleUser(1), visibleAssistant(2), hiddenSubmission(3),
            visibleAssistant(4), visibleUser(5), visibleAssistant(6),
        )

        val page = assertNotNull(readDisplayablePage(
            fetch = { _, _ -> all },
            need = 3,
            limit = 6,
        ))

        assertEquals(listOf(3L, 4L, 5L, 6L), ids(page.rows))
        assertEquals(3, page.rows.displayableMessageCount())
        assertEquals(page.rows, page.rows.fromFirstTurn())
        assertFalse(page.exhausted)
    }

    @Test
    fun aPageCutInsideAHiddenReactionTurnStartsWithTheReaction() = runTest {
        val all = listOf(
            visibleUser(1), visibleAssistant(2), hiddenReaction(3),
            visibleAssistant(4), visibleUser(5), visibleAssistant(6),
        )

        val page = assertNotNull(readDisplayablePage(
            fetch = { _, _ -> all },
            need = 3,
            limit = 6,
        ))

        assertEquals(listOf(3L, 4L, 5L, 6L), ids(page.rows))
        assertEquals(3, page.rows.displayableMessageCount())
        assertEquals(page.rows, page.rows.fromFirstTurn())
        assertFalse(page.exhausted)
    }

    @Test
    fun aRepeatedPageIsNotAccumulatedAndEndsTheHistory() = runTest {
        val full = listOf(hiddenAssistant(4), wake(5))
        val offsets = mutableListOf<Int>()

        val page = assertNotNull(readDisplayablePage(
            fetch = { offset, _ ->
                offsets += offset
                full
            },
            need = 2,
            limit = 2,
        ))

        assertEquals(listOf(0, 2), offsets)
        assertEquals(listOf(4L, 5L), ids(page.rows))
        assertEquals(2, page.rawCount)
        assertTrue(page.exhausted)
        assertFalse(page.hasOlderRaw)
    }

    @Test
    fun aPageRepeatingThePreviousFirstIdEndsTheHistory() = runTest {
        val pages = mapOf(
            0 to listOf(hiddenAssistant(4), wake(5)),
            2 to listOf(hiddenAssistant(4), hiddenAssistant(3)),
        )
        val offsets = mutableListOf<Int>()

        val page = assertNotNull(readDisplayablePage(
            fetch = { offset, _ ->
                offsets += offset
                pages.getOrElse(offset) { emptyList() }
            },
            need = 2,
            limit = 2,
        ))

        assertEquals(listOf(0, 2), offsets)
        assertEquals(listOf(4L, 5L), ids(page.rows))
        assertTrue(page.exhausted)
        assertFalse(page.hasOlderRaw)
    }

    @Test
    fun afterNewestPageUsesExhaustedForADisplayablePage() {
        val loaded = (1L..6L).map { row(it) }
        val short = DisplayablePage(listOf(row(1), row(2)), rawCount = 2, exhausted = true)
        val full = DisplayablePage(listOf(row(6), row(7), row(8), row(9)), rawCount = 4, exhausted = false)

        assertEquals(listOf(1L, 2L), ids(loaded.afterNewestPage(short)))
        assertEquals((1L..9L).toList(), ids(loaded.afterNewestPage(full)))
        assertTrue(DisplayablePage(emptyList(), 0, exhausted = true).hasOlderRaw == false)
    }
}
