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
    fun longExchangesKeepSmallReadableCuesAndTheOriginalQuestionEnding() {
        val long = "Topic" + "x".repeat(25) + "😀" + "middle".repeat(500) + "😀" + "y".repeat(23) + "approve?"
        val state = ChatState(
            messages = listOf(
                ChatMessage.User("one", long, rowId = 1),
                ChatMessage.Assistant("two", long, reactionRowId = 2),
                ChatMessage.User("three", long, rowId = 3),
                ChatMessage.Assistant("four", long, reactionRowId = 4),
            ),
            replyThreads = BotReplyThreads.fromMetadata(null).withTurn(2, 3, 4),
        )
        val main = requireNotNull(state.mainChatPrompt("yes"))
        val thread = state.threadPrompt(2, "yes")
        assertTrue(main.length < 240 && thread.length < 310)
        for (wire in listOf(main, thread)) {
            assertTrue("Topic" in wire && "approve?" in wire && "middle" !in wire)
            assertEquals(wire, wire.encodeToByteArray().decodeToString())
            assertEquals("yes", wire.withoutThreadContext())
            assertNull((wire.take(90) + "...").visiblePromptSnippet())
        }
    }

    @Test
    fun mainChatSkipsOtherThreadsHiddenActivityAndUnfinishedTurns() {
        val state = ChatState(messages = listOf(
            ChatMessage.User("q", "Compare @file:private MEDIA:/private", rowId = 1),
            ChatMessage.Assistant("a", "Keyboard", reactionRowId = 2),
            ChatMessage.User("hidden", "secret", hidden = true),
            ChatMessage.Assistant("background", "secret reply"),
            ChatMessage.User("pending", "secret draft", pending = true),
            ChatMessage.User("queue", "secret queue", queued = true),
            ChatMessage.User("thread", "secret thread", replyThreadRoot = 2),
            ChatMessage.Assistant("live", "secret partial", streaming = true, replyThreadRoot = 2),
        ))
        val wire = requireNotNull(state.mainChatPrompt("ok"))
        assertTrue("Keyboard" in wire && "Compare" in wire)
        assertFalse("secret" in wire || "@file:" in wire || "MEDIA:" in wire)
        assertNull(state.copy(messages = state.messages.take(2)).mainChatPrompt("ok"))
        val lookalike = "[Kyllene Main Chat] my own note\n\nKeep me"
        assertEquals(lookalike, lookalike.withoutThreadContext())
        assertEquals(lookalike, state.mainChatPrompt(lookalike)?.withoutThreadContext())
    }

    @Test
    fun contextSentWithImagesAloneLeavesNoText() {
        val state = ChatState(
            messages = listOf(ChatMessage.User("root", "Keyboards", rowId = 1)),
            replyThreads = BotReplyThreads.fromMetadata(null).withTurn(1, 2, 3),
        )
        for (wire in listOf(requireNotNull(state.mainChatPrompt("")), state.threadPrompt(1, ""))) {
            assertEquals("", wire.withoutThreadContext())
            assertEquals("", wire.trim().withoutThreadContext())
            val rows = listOf(SessionMessage(role = "user", id = 7, content = JsonPrimitive("$wire\n@image:/tmp/cat.jpg")))
            val prompt = historyToMessages(rows).filterIsInstance<ChatMessage.User>().single()
            assertEquals("", prompt.text)
            assertEquals(listOf("cat.jpg"), prompt.attachments.map { it.name })
        }
    }

    @Test
    fun standaloneCompactionRestatesOnlyTheVisibleMainChatPrompt() {
        val state = ChatState(replyThreads = BotReplyThreads.fromMetadata(null).withTurn(1, 2, 3))
        val wire = requireNotNull(state.mainChatPrompt("ok"))
        val restated = "[STILL IN PROGRESS — this is the active request, restated after the " +
            "compaction boundary because it was not finished yet. Continue it; do not start over.]\n\n$wire"
        val rows = listOf(SessionMessage(role = "user", id = 7, content = JsonPrimitive(restated)))
        assertEquals("ok", historyToMessages(rows).filterIsInstance<ChatMessage.User>().single().text)
    }

    @Test
    fun contextQuotesOnlyTheRootAndLatestTurnAndLeavesTypedTextAlone() {
        val state = ChatState(
            messages = listOf(
                ChatMessage.User("root", "Keyboards @file:private MEDIA:/secret", rowId = 1),
                ChatMessage.Assistant("old", "Older answer", reactionRowId = 3),
                ChatMessage.User("other", "Anime", rowId = 4),
                ChatMessage.User("recent", "Which switch?", rowId = 5),
                ChatMessage.Assistant("answer", "Brown " + "x".repeat(4000), reactionRowId = 6),
            ),
            replyThreads = BotReplyThreads.fromMetadata(null).withTurn(1, 2, 3).withTurn(1, 5, 6),
        )
        val typed = "Which one?\r\n\n@file:mine"
        val wire = state.threadPrompt(1, typed)
        assertTrue(wire.length < 1000)
        assertTrue(listOf("Keyboards", "Which switch?", "Brown").all { it in wire })
        assertFalse(listOf("@file:private", "MEDIA:", "Anime", "Older answer").any { it in wire })
        assertEquals(typed, wire.withoutThreadContext())
        val ordinary = "[Kyllene Thread ID: 1] not a context block\n\nKeep me"
        assertEquals(ordinary, ordinary.withoutThreadContext())
    }

    @Test
    fun linkedAnswerWithAnOlderRootIsReachableOnlyThroughThreadsUntilHistoryProvesItMissing() {
        val answer = ChatMessage.Assistant("answer", "Latest answer", reactionRowId = 12)
        val state = ChatState(
            messages = listOf(answer), olderMessages = true,
            replyThreads = BotReplyThreads.fromMetadata(null).withTurn(10, 11, 12),
        )
        assertEquals(emptyList(), state.replyThreadMessages(null))
        assertEquals(listOf(answer), state.replyThreadMessages(10))
        assertEquals(listOf(answer), state.copy(olderMessages = false).replyThreadMessages(null))
        assertEquals(listOf(answer), state.copy(replyThreads = null).replyThreadMessages(null))
    }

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
