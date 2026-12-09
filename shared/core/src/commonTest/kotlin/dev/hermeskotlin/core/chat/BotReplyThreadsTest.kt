package dev.hermeskotlin.core.chat

import dev.hermeskotlin.core.rpc.GatewayEvent
import dev.hermeskotlin.core.sessions.SessionMessage
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.assertNull

class BotReplyThreadsTest {
    @Test
    fun remembersMembershipAcrossReloadsWithoutAbsorbingInlineTurns() {
        val before = Json.parseToJsonElement("""{"10":{"11":12},"20":{"22":23}}""")
        val after = BotReplyThreads.fromMetadata(before).withTurn(root = 10L, user = 30L, answer = 31L)
        val reloaded = BotReplyThreads.fromMetadata(after.toMetadata())

        assertEquals(listOf(11L, 12L, 30L, 31L), reloaded.membersOf(10L))
        assertEquals(listOf(22L, 23L), reloaded.membersOf(20L))
        assertNull(reloaded.rootOf(21L))
        assertEquals(10L, reloaded.rootOf(31L))
    }

    @Test
    fun replayCanFillInAnAnswerWithoutDuplicatingTheTurn() {
        val first = BotReplyThreads.fromMetadata(null).withTurn(root = 1L, user = 2L, answer = null)
        val settled = first.withTurn(root = 1L, user = 2L, answer = 3L)

        assertEquals(listOf(2L, 3L), settled.membersOf(1L))
        assertEquals(settled.toMetadata(), settled.withTurn(root = 1L, user = 2L, answer = null).toMetadata())
    }

    @Test
    fun completionUsesTheRootOfTheOriginalSendEvenAfterNavigation() {
        val threadsBySubmission = mapOf("thread-send" to 10L, "another-thread-send" to 11L)
        val inline = completion("""{"submission_id":"inline-send","user_row_id":20,"final_assistant_row_id":21}""")
        val threaded = completion("""{"submission_id":"thread-send","user_row_id":22,"final_assistant_row_id":23}""")

        assertNull(inline.botReplyThreadTurn(threadsBySubmission))
        assertEquals(BotReplyThreadTurn("thread-send", 10L, 22L, 23L), threaded.botReplyThreadTurn(threadsBySubmission))
    }

    @Test
    fun completionWithoutAStoredPromptCannotMoveAnUnrelatedAnswer() {
        val event = completion("""{"submission_id":"thread-send","final_assistant_row_id":23}""")

        assertNull(event.botReplyThreadTurn(mapOf("thread-send" to 10L)))
    }

    @Test
    fun mainAndThreadViewsUseTheSameTranscriptIncludingLiveReplies() {
        val anchor = ChatMessage.Assistant("row-10", "Root", reactionRowId = 10)
        val inline = ChatMessage.User("row-11", "Inline", rowId = 11)
        val committed = ChatMessage.User("row-12", "Saved in thread", rowId = 12)
        val replying = ChatMessage.Assistant("live-13", "Streaming", streaming = true, replyThreadRoot = 10)
        val state = ChatState(
            messages = listOf(anchor, inline, committed, replying),
            replyThreads = BotReplyThreads.fromMetadata(null).withTurn(root = 10, user = 12, answer = null),
        )

        assertEquals(listOf("row-10", "row-11"), state.replyThreadMessages(root = null).map { it.key })
        assertEquals(listOf("row-10", "row-12", "live-13"), state.replyThreadMessages(root = 10).map { it.key })
        assertEquals(2, state.replyThreadCount(10))
    }

    @Test
    fun historyRecoversTheExactSubmissionAfterTheLiveCompletionWasMissed() {
        fun user(id: Long, submission: String) = SessionMessage(
            id = id, role = "user", content = JsonPrimitive("same text"),
            displayMetadata = Json.parseToJsonElement("""{"submission_id":"$submission"}"""),
        )
        fun answer(id: Long) = SessionMessage(id = id, role = "assistant", content = JsonPrimitive("answer"))
        val rows = listOf(user(12, "inline"), answer(13), user(14, "thread"), answer(15), user(16, "later"))

        assertEquals(listOf(BotReplyThreadTurn("thread", 10, 14, 15)),
            rows.recoverBotReplyThreadTurns(mapOf("thread" to 10), running = true))
        assertEquals(emptyList(), rows.take(4).recoverBotReplyThreadTurns(mapOf("thread" to 10), running = true))
    }

    @Test
    fun toolOnlyReplyKeepsItsThreadAfterReload() {
        val rows = listOf(
            SessionMessage(id = 10, role = "assistant", content = JsonPrimitive("Root")),
            SessionMessage(
                id = 11, role = "user", content = JsonPrimitive("Run a tool"),
                displayMetadata = Json.parseToJsonElement("""{"submission_id":"thread"}"""),
            ),
            SessionMessage(
                id = 12, role = "assistant",
                toolCalls = Json.parseToJsonElement("""[{"id":"call","function":{"name":"terminal","arguments":"{}"}}]"""),
            ),
            SessionMessage(id = 13, role = "tool", toolCallId = "call", content = JsonPrimitive("Done")),
        )
        val recovered = rows.recoverBotReplyThreadTurns(mapOf("thread" to 10), running = false).single()
        assertEquals(BotReplyThreadTurn("thread", 10, 11, 12), recovered)
        val links = BotReplyThreads.fromMetadata(null).withTurn(recovered.root, recovered.user, recovered.answer)
        val state = ChatState(messages = historyToMessages(rows), replyThreads = BotReplyThreads.fromMetadata(links.toMetadata()))
        val toolReply = state.replyThreadMessages(root = 10).filterIsInstance<ChatMessage.Assistant>().last()
        assertEquals("terminal", toolReply.tools.single().name)
        assertNull(toolReply.reactionRowId)
        assertEquals(listOf("row-10"), state.replyThreadMessages(root = null).map { it.key })
    }

    @Test
    fun aQueuedInlinePromptDoesNotHideTheThreadWaitingForItsStartEvent() {
        val state = ChatState(running = true, messages = listOf(
            ChatMessage.User("thread", "Thread prompt", admissionId = "a", replyThreadRoot = 10),
            ChatMessage.User("inline", "Inline prompt", queued = true, admissionId = "b"),
        ))

        assertTrue(state.hasRunningReplyThread())
        assertFalse(state.copy(running = false).hasRunningReplyThread())
    }

    private fun completion(receipt: String) = GatewayEvent(
        "message.complete", Json.parseToJsonElement("""{"persisted_turn":$receipt}"""), "bot-chat", 2L,
    )

}
