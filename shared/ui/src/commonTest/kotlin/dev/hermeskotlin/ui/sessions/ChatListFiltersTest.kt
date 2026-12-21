package dev.hermeskotlin.ui.sessions

import dev.hermeskotlin.core.sessions.SessionListFilter
import dev.hermeskotlin.core.sessions.SessionSummary
import dev.hermeskotlin.ui.resources.Res
import dev.hermeskotlin.ui.resources.sessions_no_matches
import dev.hermeskotlin.ui.resources.sessions_none_running
import dev.hermeskotlin.ui.resources.sessions_none_waiting
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ChatListFiltersTest {

    private fun chat(
        id: String,
        title: String? = id,
        pinned: Boolean = false,
        activity: Double? = 1_000.0,
        started: Double? = 900.0,
        messages: Int? = 0,
        source: String? = null,
        model: String? = null,
    ) = SessionSummary(
        id = id,
        title = title,
        pinned = pinned,
        lastActive = activity,
        startedAt = started,
        messageCount = messages,
        source = source,
        model = model,
    )

    @Test fun sortsByLatestActivityWithPinnedFirst() {
        val rows = listOf(
            chat("old", activity = 100.0),
            chat("new", activity = 300.0),
            chat("pinned", pinned = true, activity = 50.0),
        )
        assertEquals(
            listOf("pinned", "new", "old"),
            sortChats(rows, ChatSort.Recent, pinsFirst = true).map { it.id },
        )
        assertEquals(
            listOf("new", "old", "pinned"),
            sortChats(rows, ChatSort.Recent, pinsFirst = false).map { it.id },
        )
    }

    @Test fun sortsByOldestActivityWithMissingLast() {
        val rows = listOf(
            chat("none", activity = null),
            chat("new", activity = 300.0),
            chat("old", activity = 100.0),
        )
        assertEquals(listOf("old", "new", "none"), sortChats(rows, ChatSort.Oldest, pinsFirst = false).map { it.id })
    }

    @Test fun sortsByNewestChats() {
        val rows = listOf(
            chat("first", started = 100.0),
            chat("last", started = 300.0),
            chat("middle", started = 200.0),
        )
        assertEquals(listOf("last", "middle", "first"), sortChats(rows, ChatSort.Created, pinsFirst = false).map { it.id })
    }

    @Test fun sortsByTitleTheWayPeopleReadNumbers() {
        val rows = listOf(
            chat("ten", title = "Chat 10"),
            chat("two", title = "chat 2"),
            chat("one", title = "Chat 1"),
            chat("b", title = "Beta"),
        )
        assertEquals(
            listOf("b", "one", "two", "ten"),
            sortChats(rows, ChatSort.Title, pinsFirst = false).map { it.id },
        )
        assertTrue(naturalCompare("Chat 2", "chat 10") < 0)
        assertTrue(naturalCompare("chat 10", "Chat 2") > 0)
        assertEquals(0, naturalCompare("Chat 2", "chat 2"))
    }

    @Test fun sortsByMostMessages() {
        val rows = listOf(
            chat("few", messages = 2),
            chat("none", messages = null),
            chat("many", messages = 20),
            chat("some", messages = 5),
        )
        assertEquals(listOf("many", "some", "few", "none"), sortChats(rows, ChatSort.Messages, pinsFirst = false).map { it.id })
    }

    @Test fun nonFiniteActivityTimestampsGoLastInRecentAndOldest() {
        val rows = listOf(
            chat("nan", activity = Double.NaN),
            chat("old", activity = 100.0),
            chat("new", activity = 300.0),
        )
        assertEquals(listOf("new", "old", "nan"), sortChats(rows, ChatSort.Recent, pinsFirst = false).map { it.id })
        assertEquals(listOf("old", "new", "nan"), sortChats(rows, ChatSort.Oldest, pinsFirst = false).map { it.id })
    }

    @Test fun matchesSourceAndModelIgnoringSurroundingWhitespace() {
        val padded = chat("p", source = " telegram ", model = " model-a ")
        val cron = chat("c", source = " cron ")
        assertTrue(padded.matchesList(ChatListScope(source = "telegram", model = "model-a")))
        assertFalse(cron.matchesList(ChatListScope(hideScheduled = true)))
    }

    @Test fun hideScheduledDoesNotActivateScopeOnRecentUnlessCronRowsExist() {
        val normal = listOf(chat("a", source = "desktop"))
        val recent = effectiveListScope(SessionListFilter.Recent, source = null, model = null, hideScheduled = true, sessions = normal)
        assertFalse(recent.hideScheduled)
        assertFalse(recent.active)

        val archived = effectiveListScope(SessionListFilter.Archived, source = null, model = null, hideScheduled = true, sessions = normal)
        assertTrue(archived.hideScheduled)
        assertTrue(archived.active)

        val recentWithCron = effectiveListScope(SessionListFilter.Recent, source = null, model = null, hideScheduled = true, sessions = listOf(chat("c", source = "cron")))
        assertTrue(recentWithCron.hideScheduled)
        assertTrue(recentWithCron.active)
    }

    @Test fun emptyFilterNoticePreservesSpecificNoticesWhenScopeIsInactive() {
        val noScope = ChatListScope()
        val withScope = ChatListScope(source = "telegram")
        assertEquals(Res.string.sessions_none_running, emptyFilterNotice(AttentionFilter.Running, noScope, hasMatches = false))
        assertEquals(Res.string.sessions_none_waiting, emptyFilterNotice(AttentionFilter.NeedsAttention, noScope, hasMatches = false))
        assertEquals(Res.string.sessions_no_matches, emptyFilterNotice(AttentionFilter.Running, withScope, hasMatches = false))
        assertEquals(Res.string.sessions_no_matches, emptyFilterNotice(AttentionFilter.Pinned, noScope, hasMatches = false))
        assertEquals(Res.string.sessions_no_matches, emptyFilterNotice(AttentionFilter.All, withScope, hasMatches = false))
        assertNull(emptyFilterNotice(AttentionFilter.Running, noScope, hasMatches = true))
        assertNull(emptyFilterNotice(AttentionFilter.All, noScope, hasMatches = false))
    }

    @Test fun tiedChatsKeepTheOrderTheyCameIn() {
        val rows = listOf(
            chat("b", activity = 100.0),
            chat("a", activity = 100.0),
            chat("c", activity = 200.0),
        )
        assertEquals(listOf("c", "a", "b"), sortChats(rows, ChatSort.Recent, pinsFirst = false).map { it.id })
    }

    @Test fun narrowsToASourceAndAModel() {
        val telegram = chat("t", source = "telegram", model = "model-a")
        val cli = chat("c", source = "cli", model = "model-b")
        val otherModel = chat("o", source = "telegram", model = "model-b")
        val rows = listOf(telegram, cli, otherModel)

        assertEquals(listOf("t", "o"), rows.filter { it.matchesList(ChatListScope(source = "telegram")) }.map { it.id })
        assertEquals(listOf("c", "o"), rows.filter { it.matchesList(ChatListScope(model = "model-b")) }.map { it.id })
        assertEquals(listOf("o"), rows.filter { it.matchesList(ChatListScope(source = "telegram", model = "model-b")) }.map { it.id })
        assertTrue(rows.all { it.matchesList(ChatListScope()) })
        assertFalse(ChatListScope().active)
        assertTrue(ChatListScope(model = "model-a").active)
    }

    @Test fun hidesScheduledRunsOnly() {
        val cron = chat("cron", source = "cron")
        val cli = chat("cli", source = "cli")
        assertEquals(listOf("cli"), listOf(cron, cli).filter { it.matchesList(ChatListScope(hideScheduled = true)) }.map { it.id })
        assertEquals(listOf("cron", "cli"), listOf(cron, cli).filter { it.matchesList(ChatListScope()) }.map { it.id })
    }

    @Test fun filterKeepsByChatStatusPinnedAndDrafts() {
        val pinned = chat("p", pinned = true)
        val plain = chat("n")
        val unread = chat("u", activity = 50.0)
        assertEquals(listOf("p"), listOf(pinned, plain).filter { AttentionFilter.Pinned.keeps(it, null, false) }.map { it.id })
        assertEquals(listOf("n"), listOf(pinned, plain).filter { AttentionFilter.Drafts.keeps(it, null, draft = it.id == "n") }.map { it.id })
        // Unread follows RowStatus.newReply: a locally read row or a running turn does not show as unread.
        assertFalse(AttentionFilter.Unread.keeps(unread.copy(unread = true), null, false))
        assertFalse(AttentionFilter.Unread.keeps(plain, RowStatus(unread = true, running = true), false))
        assertTrue(AttentionFilter.Unread.keeps(plain, RowStatus(unread = true), false))
        assertFalse(AttentionFilter.Unread.keeps(plain, RowStatus(), false))
        assertEquals(listOf("p", "n"), listOf(pinned, plain).filter { AttentionFilter.All.keeps(it, null, false) }.map { it.id })
    }
}
