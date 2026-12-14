package dev.hermeskotlin.ui.chat

import dev.hermeskotlin.core.chat.AgentScreen
import dev.hermeskotlin.core.chat.ChatMessage
import dev.hermeskotlin.core.chat.SendCheck
import dev.hermeskotlin.core.chat.ToolActivity
import dev.hermeskotlin.core.chat.TranscriptEvent
import dev.hermeskotlin.core.chat.TurnOutcome
import dev.hermeskotlin.core.chat.TurnUsage
import kotlin.test.Test
import kotlin.test.assertEquals

class BlankRepliesTest {

    private val thought = ChatMessage.Assistant("a1", reasoning = "The user is done.")
    private val messages = listOf(
        ChatMessage.User("u1", "Thanks, that is all."),
        thought,
        ChatMessage.Assistant("update", commentary = listOf("Checking the result.")),
        ChatMessage.Assistant("a2", text = "Done.", reasoning = "Short."),
        ChatMessage.Assistant("a3", reasoning = "Ran it.", tools = listOf(ToolActivity(id = "t1", name = "terminal"))),
        ChatMessage.Assistant("a4", reasoning = "Thinking.", streaming = true),
        ChatMessage.Assistant("a5", reasoning = "Stopped early.", outcome = TurnOutcome.Interrupted),
        ChatMessage.Assistant("a6", reasoning = "It failed.", outcome = TurnOutcome.Error, error = "Provider error"),
    )

    @Test
    fun onlyTheMatchingRoutineFoldsIntoVisibleTools() {
        val event = ChatMessage.Event("delivery", TranscriptEvent.Routine("Garden", "Check soil"))
        val earlier = event.copy(key = "earlier")
        val reply = ChatMessage.Assistant("reply", silentBackground = true, silentRoutine = event,
            tools = listOf(ToolActivity("t", "search")))
        val rows = listOf(earlier, event, reply)
        assertEquals(listOf(earlier, reply), rows.withoutBlankReplies(showReasoning = true))
        assertEquals(listOf(earlier, event), rows.withoutBlankReplies(showReasoning = false, showTools = false))
        val other = listOf(earlier, reply.copy(silentRoutine = null))
        assertEquals(other, other.withoutBlankReplies(showReasoning = true))
    }

    @Test
    fun quietToolsLeaveNoEmptyHeaderWhenActivityIsHidden() {
        val quiet = thought.copy(silentBackground = true, tools = listOf(ToolActivity(id = "t", name = "search")))
        val rows = listOf(quiet)
        val counted = listOf(quiet.copy(usage = TurnUsage(10, 5, 0, 1)))
        assertEquals(counted, counted.withoutBlankReplies(false, false, showUsage = true))
        assertEquals(emptyList(), counted.withoutBlankReplies(false, false, showUsage = false))
        val live = quiet.copy(silentBackground = false, streaming = true, text = "NO_RE")
        assertEquals(emptyList(), listOf(live).withoutBlankReplies(showReasoning = false, showTools = false))
        assertEquals(listOf(live), listOf(live).withoutBlankReplies(false, false, listOf(live.key)))
        val words = live.copy(text = "No, thanks.")
        assertEquals(listOf(words), listOf(words).withoutBlankReplies(showReasoning = false, showTools = false))
        assertEquals(emptyList(), rows.withoutBlankReplies(showReasoning = false, showTools = false))
        assertEquals(rows, rows.withoutBlankReplies(showReasoning = true, showTools = false))
        assertEquals(rows, rows.withoutBlankReplies(showReasoning = false, showTools = true))
        val screen = AgentScreen(listOf("form"), setOf("pick"), wait = false)
        val form = listOf(quiet.copy(tools = listOf(quiet.tools.single().copy(agentScreen = screen))))
        assertEquals(form, form.withoutBlankReplies(showReasoning = false, showTools = false))
    }

    @Test
    fun aReplyOfOnlyReasoningIsNotListedWhileReasoningIsHidden() {
        assertEquals(messages - thought, messages.withoutBlankReplies(showReasoning = false))
    }

    @Test
    fun everyReplyIsListedWhileReasoningShows() {
        assertEquals(messages, messages.withoutBlankReplies(showReasoning = true))
    }

    @Test
    fun aReactionPromptOnlyAppearsWhenDeliveryNeedsAttention() {
        val prompt = ChatMessage.User("reaction", "Internal follow-up", pending = true, hidden = true)
        val failed = prompt.copy(pending = false, check = SendCheck.NotReceived)
        for (showReasoning in listOf(false, true)) {
            val checking = failed.copy(check = SendCheck.Checking)
            assertEquals(listOf(failed, checking), listOf(prompt, prompt.copy(pending = false), failed, checking).withoutBlankReplies(showReasoning))
        }
    }
}
