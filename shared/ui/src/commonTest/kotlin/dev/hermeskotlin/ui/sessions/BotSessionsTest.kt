package dev.hermeskotlin.ui.sessions

import dev.hermeskotlin.core.bots.BotSession
import dev.hermeskotlin.core.sessions.SessionSummary
import kotlin.test.Test
import kotlin.test.assertEquals

class BotSessionsTest {
    @Test
    fun keepsThePermanentChatOutOfEveryFilterAndUsesTheOriginalSourceAfterResume() {
        val canonical = BotSession(id = "root", resolvedId = "tip")
        val page = listOf(
            SessionSummary("tip", source = "desktop"),
            SessionSummary("new", lineageIds = listOf("root", "new")),
            SessionSummary("job", source = "desktop", createdSource = "cron"),
            SessionSummary("old", source = "cli", archived = true),
            SessionSummary("delegate", source = "subagent"),
            SessionSummary("tool-run", source = "tool"),
            SessionSummary("board-run", source = "kanban"),
            SessionSummary("quick-run", source = "oneshot"),
            SessionSummary("bridge", source = "telegram"),
            SessionSummary("unknown"),
        )
        fun ids(filter: BotSessionFilter) = page.botSessions(canonical, filter).map { it.id }
        assertEquals(listOf("old", "bridge"), ids(BotSessionFilter.Chats))
        assertEquals(listOf("job", "delegate", "tool-run", "board-run", "quick-run"), ids(BotSessionFilter.Background))
        assertEquals(listOf("job", "old", "delegate", "tool-run", "board-run", "quick-run", "bridge", "unknown"), ids(BotSessionFilter.All))
    }
}
