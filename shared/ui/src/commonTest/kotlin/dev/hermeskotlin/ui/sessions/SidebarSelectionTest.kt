package dev.hermeskotlin.ui.sessions

import dev.hermeskotlin.core.chat.Waiting
import dev.hermeskotlin.core.sessions.SessionSummary
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SidebarSelectionTest {

    @Test
    fun selectionStartsTogglesRetainsAndClears() {
        val started = SelectionState().start("s2")
        assertTrue(started.active)
        assertEquals(setOf("s2"), started.ids)

        val added = started.toggle("s3")
        assertEquals(setOf("s2", "s3"), added.ids)

        val removed = added.toggle("s2")
        assertEquals(setOf("s3"), removed.ids)

        val all = removed.toggleAll(listOf("s1", "s2", "s3"))
        assertEquals(setOf("s1", "s2", "s3"), all.ids)
        assertTrue(all.allSelected(listOf("s1", "s2", "s3")))

        // Toggling all again clears the ticks while staying in selection mode.
        val clearedTicks = all.toggleAll(listOf("s1", "s2", "s3"))
        assertTrue(clearedTicks.active)
        assertTrue(clearedTicks.ids.isEmpty())

        val pruned = all.retain(setOf("s1", "s3"))
        assertEquals(setOf("s1", "s3"), pruned.ids)

        val done = pruned.clear()
        assertFalse(done.active)
        assertTrue(done.ids.isEmpty())
    }

    @Test
    fun bulkPinTargetUnpinsOnlyWhenEveryPickedChatIsPinned() {
        val pinned = SessionSummary("a", title = "A", pinned = true)
        val unpinned = SessionSummary("b", title = "B", pinned = false)
        assertTrue(bulkPinTarget(listOf(pinned, unpinned)))
        assertTrue(bulkPinTarget(listOf(unpinned)))
        assertFalse(bulkPinTarget(listOf(pinned)))
        assertFalse(bulkPinTarget(emptyList()))
    }

    @Test
    fun attentionFiltersHideWhenIdleOnAllAndShowOtherwise() {
        assertFalse(shouldShowAttentionFilters(AttentionFilter.All, running = 0, needsAttention = 0))
        assertTrue(shouldShowAttentionFilters(AttentionFilter.All, running = 1, needsAttention = 0))
        assertTrue(shouldShowAttentionFilters(AttentionFilter.All, running = 0, needsAttention = 2))
        assertTrue(shouldShowAttentionFilters(AttentionFilter.Running, running = 0, needsAttention = 0))
        assertTrue(shouldShowAttentionFilters(AttentionFilter.NeedsAttention, running = 0, needsAttention = 0))
    }

    @Test
    fun shownChatsAfterAllPicksNextSurvivingNeighbour() {
        val list = listOf(
            SessionSummary("a", title = "A"),
            SessionSummary("b", title = "B"),
            SessionSummary("c", title = "C"),
            SessionSummary("d", title = "D"),
        )
        val shown = ShownChats().apply { rows = { list } }

        // Open chat "b" deleted together with "c": opens "d".
        assertEquals("d", shown.afterAll(setOf("b", "c"), openId = "b")?.id)
        // Open chat "d" deleted together with "c": falls back to "b".
        assertEquals("b", shown.afterAll(setOf("c", "d"), openId = "d")?.id)
        // Everything deleted: opens a fresh chat (null).
        assertNull(shown.afterAll(setOf("a", "b", "c", "d"), openId = "b"))
    }

    @Test
    fun dateBucketsGroupSessionsByCalendarDay() {
        // 2026-11-29 12:00:00 UTC in milliseconds
        val nowSeconds = 1_795_953_600.0
        val nowMillis = (nowSeconds * 1000.0).toLong()
        val day = 86_400.0
        val sessions = listOf(
            SessionSummary("today", title = "Today", lastActive = nowSeconds - 300),
            SessionSummary("yesterday", title = "Yesterday", lastActive = nowSeconds - day),
            SessionSummary("week", title = "Three days ago", lastActive = nowSeconds - 3 * day),
            SessionSummary("old", title = "Last month", lastActive = nowSeconds - 30 * day),
            SessionSummary("missing", title = "No timestamp", lastActive = null),
        )

        val grouped = groupByDateBucket(sessions, nowMillis) { it / 86_400_000L }
        assertEquals(
            listOf(
                SessionDateBucket.Today to listOf("today"),
                SessionDateBucket.Yesterday to listOf("yesterday"),
                SessionDateBucket.Previous7Days to listOf("week"),
                SessionDateBucket.Older to listOf("old", "missing"),
            ),
            grouped.map { (bucket, rows) -> bucket to rows.map { it.id } },
        )
    }

    @Test
    fun splitPriorityWaitingPromotesOnlyBlockedChats() {
        val sessions = listOf(
            SessionSummary("a", title = "Running"),
            SessionSummary("b", title = "Approval"),
            SessionSummary("c", title = "New reply"),
            SessionSummary("d", title = "Question"),
        )
        val statuses = mapOf(
            "a" to RowStatus(running = true),
            "b" to RowStatus(waiting = Waiting.Approval),
            "c" to RowStatus(unread = true),
            "d" to RowStatus(waiting = Waiting.Question),
        )

        val (waiting, rest) = splitPriorityWaiting(sessions, statuses)
        assertEquals(listOf("b", "d"), waiting.map { it.id })
        assertEquals(listOf("a", "c"), rest.map { it.id })
    }
}
