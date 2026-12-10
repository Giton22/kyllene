package dev.hermeskotlin.ui.chat

import dev.hermeskotlin.core.chat.ChatMessage
import dev.hermeskotlin.core.chat.SendCheck
import dev.hermeskotlin.core.chat.ToolActivity
import dev.hermeskotlin.core.chat.TurnOutcome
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
