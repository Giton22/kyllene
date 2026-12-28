package dev.hermeskotlin.core.chat

import dev.hermeskotlin.core.rpc.FakeGateway
import dev.hermeskotlin.core.rpc.event
import dev.hermeskotlin.core.rpc.json
import dev.hermeskotlin.core.rpc.param
import dev.hermeskotlin.core.sessions.SessionsApi
import dev.hermeskotlin.core.storage.InMemoryKeyValueStore
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class BotReplyThreadStorageTest {
    @Test
    fun twoClientsKeepTheSameThreadAfterCompactionRenumbersEveryRow() = runTest {
        for (authority in listOf(false, true)) {
            val runtime = if (authority) "bot-chat" else "rt1"
            var links = "{}"
            var reads = "{}"
            var parent = 2
            var offset = 0
            var admitted = false
            var complete = false
            suspend fun open(): Pair<ChatSession, FakeGateway> {
                val gateway = FakeGateway(backgroundScope, reconnects = false)
                gateway.ready = { if (authority) AUTHORITY_READY else FakeGateway.QUIET_READY }
                gateway.http = {
                    val question = if (authority) "Question" else
                        """[Kyllene Thread ID: 2] Continue this discussion. Unthreaded messages belong to the main chat. Quoted context only: []\n\nQuestion"""
                    val rows = buildList {
                        add("""{"id":$parent,"role":"assistant","content":"Parent","message_uid":"parent"}""")
                        if (admitted) {
                            val prompt = if (parent == 2) 10 else offset + 11
                            add("""{"id":$prompt,"role":"user","content":"$question","message_uid":"prompt"}""")
                        }
                        if (complete) {
                            add("""{"id":${offset + 12},"role":"assistant","content":"Answer","message_uid":"answer"}""")
                            add("""{"id":${offset + 13},"role":"user","content":"Question","message_uid":"another"}""")
                        }
                    }
                    json("""{"session_id":"bot-chat","messages":[${rows.joinToString()}]}""")
                }
                gateway.answer = { call ->
                    when (call.method) {
                        "session.resume" -> """{"session_id":"$runtime","running":false,"execution_generation":2}"""
                        "session.active_list" -> """{"sessions":[{"id":"rt1","status":"idle"}]}"""
                        "prompt.submit" -> {
                            admitted = true
                            if (authority) """{"status":"queued","admission_id":"a1"}"""
                            else """{"status":"streaming","user_row_id":10}"""
                        }
                        "profiles.list" -> roster(links).replace(""""ui_meta":{""", """"ui_meta":{"herald-bot-thread-reads":$reads,""")
                        "profiles.configure" -> {
                            val meta = call.params["ui_meta"]!!.jsonObject
                            meta["herald-bot-reply-threads"]?.let { links = it.toString() }
                            meta["herald-bot-thread-reads"]?.let { reads = it.toString() }
                            """{"applied":{"ui_meta":true}}"""
                        }
                        else -> "{}"
                    }
                }
                val chat = ChatSession(FakeGateway.URL, "bot-chat", "Bot Chat", gateway.start(), SessionsApi(gateway.client), backgroundScope)
                chat.start()
                withTimeout(2.seconds) { chat.state.first { it.runtimeSessionId == runtime && it.historyLoaded } }
                chat.refreshReplyThreads()
                return chat to gateway
            }
            val (sender, gateway) = open()
            assertEquals(SendOutcome.Sent, sender.submit("Question", replyThreadRoot = 2))
            val submission = gateway.sent("prompt.submit").single().param("submission_id")
            val owner = if (authority) ""","submission_id":"$submission"""" else ""
            testScheduler.runCurrent()
            // The parent and acknowledged prompt are rewritten while the first turn is still awaiting its receipt.
            parent = 52
            sender.retry()
            testScheduler.runCurrent()
            assertTrue(sender.state.value.messages.any { it.replyThreadRowId() == 52L })
            complete = true
            gateway.socket.push(event("message.start", runtime))
            gateway.socket.push(event("message.complete", runtime,
                """{"text":"Answer","status":"complete","persisted_turn":{"user_row_id":11,"user_row_ids":[11],"final_assistant_row_id":12$owner}}"""))
            testScheduler.runCurrent()
            assertEquals(12L, sender.state.value.replyThreads?.unreadAnswer(2))
            parent = 102
            offset = 100
            val (reader, _) = open()
            val state = reader.state.value
            assertEquals(3, state.replyThreadMessages(2).size)
            assertEquals("Question", (state.replyThreadMessages(2)[1] as ChatMessage.User).text)
            assertEquals(listOf(102L, 113L), state.replyThreadMessages(null).map { it.replyThreadRowId() })
            assertEquals(2L, state.messages.first().replyThreadRowId(state.replyThreads))
            assertEquals(2, state.replyThreadCount(2))
            assertTrue(state.threadPrompt(2, "Continue").contains("Parent"))
            reader.markThreadRead(2, 12)
            sender.refreshReplyThreads()
            assertEquals(null, sender.state.value.replyThreads?.unreadAnswer(2))
            parent = 202
            offset = 200
            reader.retry()
            testScheduler.runCurrent()
            assertEquals(listOf(202L, 211L, 212L), reader.state.value.replyThreadMessages(2).map { it.replyThreadRowId() })
            assertEquals(3, open().first.state.value.replyThreadMessages(2).size)
        }
    }

    @Test
    fun periodicMetadataPollsLeaveHistoryAloneAndExplicitRecoveryCanStillLinkALostAck() = runTest {
        val gateway = FakeGateway(backgroundScope, reconnects = false)
        gateway.ready = { AUTHORITY_READY }
        var reads = 0
        var savedRows = INITIAL_ROWS
        var syncedLinks = "{}"
        gateway.http = { request ->
            if (request.url.encodedPath.endsWith("/messages")) {
                reads++
                json("""{"session_id":"bot-chat","messages":[$savedRows]}""")
            } else json("{}")
        }
        gateway.answer = { call ->
            when (call.method) {
                "session.resume" -> """{"session_id":"bot-chat","running":false,"execution_generation":2}"""
                "profiles.list" -> roster(syncedLinks)
                "profiles.configure" -> {
                    syncedLinks = call.params["ui_meta"]!!.jsonObject["herald-bot-reply-threads"].toString()
                    """{"applied":{"ui_meta":true}}"""
                }
                else -> "{}"
            }
        }
        val connection = gateway.start()
        val journal = BotReplyThreadJournal(InMemoryKeyValueStore())
        journal.change(FakeGateway.URL, "default", "bot-chat", "lost-ack", root = 2L)
        val chat = ChatSession(FakeGateway.URL, "bot-chat", "Bot Chat", connection, SessionsApi(gateway.client),
            backgroundScope, replyThreadJournal = journal)
        chat.start()
        withTimeout(2.seconds) { chat.state.first { it.runtimeSessionId == "bot-chat" && it.historyLoaded } }

        chat.refreshReplyThreads(retry = true)
        val readsAfterOpening = reads
        val pollsBefore = gateway.sent("profiles.list").size
        repeat(3) { chat.refreshReplyThreads() }

        assertEquals(pollsBefore + 3, gateway.sent("profiles.list").size)
        assertEquals(readsAfterOpening, reads, "metadata polls must not reload the newest transcript page")
        assertEquals(mapOf("lost-ack" to 2L), journal.pending(FakeGateway.URL, "default", "bot-chat"))

        savedRows += """,{"id":3,"role":"user","content":"Question","display_metadata":{"submission_id":"lost-ack"}},""" +
            """{"id":4,"role":"assistant","content":"Answer"}"""
        chat.refreshReplyThreads(retry = true)
        withTimeout(2.seconds) {
            chat.state.first { it.replyThreads?.membersOf(2L) == listOf(3L, 4L) }
        }
        testScheduler.runCurrent()
        assertTrue(journal.pending(FakeGateway.URL, "default", "bot-chat").isEmpty())
        assertEquals(1, gateway.sent("profiles.configure").size)
        assertTrue(gateway.sent("prompt.submit").isEmpty())
    }

    @Test
    fun acceptsTheHermesJsonDumpsBoundaryAndRefusesToEvictLinksForTheNextTurn() = runTest {
        val gateway = FakeGateway(backgroundScope, reconnects = false)
        var stored = nearlyFullMetadata()
        var revision = 0
        val writes = mutableListOf<JsonObject>()
        gateway.answer = { call ->
            when (call.method) {
                "profiles.list" -> roster(stored, revision)
                "profiles.configure" -> {
                    val metadata = call.params["ui_meta"]!!.jsonObject
                    writes += metadata
                    stored = metadata["herald-bot-reply-threads"].toString()
                    revision++
                    """{"applied":{"ui_meta":true}}"""
                }
                else -> "{}"
            }
        }
        val api = BotReplyThreadsApi(gateway.start())

        // Python json.dumps(incoming) includes 65,536 ASCII characters with this ten-character addition.
        val atLimit = api.link(FakeGateway.URL, "default", root = 10L, user = 3L, answer = 987L)
        assertEquals(987L, atLimit.answerOf(10L, 3L))
        assertFailsWith<IllegalStateException> {
            api.link(FakeGateway.URL, "default", root = 10L, user = 24_093L, answer = 34_093L)
        }
        assertEquals(1, writes.size)
        assertEquals(atLimit.toMetadata(), api.read(FakeGateway.URL, "default")?.toMetadata())
        assertEquals(30_000L, atLimit.answerOf(10L, 20_000L))
    }

    @Test
    fun capacityLeavesTheNewTurnInlineAfterItsOnlySendOnEitherGateway() = runTest {
        for (authority in listOf(false, true)) {
            val runtime = if (authority) "bot-chat" else "rt1"
            val gateway = FakeGateway(backgroundScope, reconnects = false)
            gateway.ready = { if (authority) AUTHORITY_READY else FakeGateway.QUIET_READY }
            gateway.http = { json("""{"session_id":"bot-chat","messages":[$INITIAL_ROWS]}""") }
            gateway.answer = { call ->
                when (call.method) {
                    "session.resume" -> """{"session_id":"$runtime","running":false,"execution_generation":2}"""
                    "prompt.submit" -> if (authority) """{"status":"queued","admission_id":"a1"}"""
                        else """{"status":"streaming","user_row_id":11}"""
                    "profiles.list" -> roster(nearlyFullMetadata(includeLastTurn = true))
                    "profiles.configure" -> """{"applied":{"ui_meta":false}}"""
                    else -> "{}"
                }
            }
            val connection = gateway.start()
            val journal = BotReplyThreadJournal(InMemoryKeyValueStore())
            val chat = ChatSession(FakeGateway.URL, "bot-chat", "Bot Chat", connection, SessionsApi(gateway.client),
                backgroundScope, replyThreadJournal = journal)
            chat.start()
            withTimeout(2.seconds) { chat.state.first { it.runtimeSessionId == runtime && it.historyLoaded } }
            chat.refreshReplyThreads()
            assertEquals(SendOutcome.Sent, chat.submit("New question", replyThreadRoot = 2))
            val submission = gateway.sent("prompt.submit").single().param("submission_id")
            val ownership = if (authority) ""","submission_id":"$submission"""" else ""
            gateway.socket.push(event("message.start", runtime))
            gateway.socket.push(event("message.complete", runtime,
                """{"text":"New answer","status":"complete","persisted_turn":{"user_row_id":11,"user_row_ids":[11],"final_assistant_row_id":12$ownership}}"""))
            testScheduler.runCurrent()

            val settled = chat.state.value
            assertEquals(submission ?: "row:11", settled.unconfirmedThreadNoticeKey)
            assertEquals(null, settled.replyThreads?.rootOf(11L))
            assertEquals(null, settled.replyThreads?.rootOf(12L))
            assertEquals(2, settled.replyThreadMessages(root = null).count {
                (it as? ChatMessage.User)?.text == "New question" || (it as? ChatMessage.Assistant)?.text == "New answer"
            })
            assertEquals(987L, settled.replyThreads?.answerOf(10L, 3L))
            assertTrue(journal.pending(FakeGateway.URL, "default", "bot-chat").isEmpty())
            assertTrue(gateway.sent("profiles.configure").isEmpty())
            chat.refreshReplyThreads(retry = true)
            assertEquals(1, gateway.sent("prompt.submit").size)
            assertTrue(gateway.sent("profiles.configure").isEmpty())
        }
    }

    private fun nearlyFullMetadata(includeLastTurn: Boolean = false): String {
        val turns = (20_000L until 24_093L).joinToString(",") { """"$it":${it + 10_000L}""" }
        val last = if (includeLastTurn) ""","3":987""" else ""
        return """{"10":{$turns$last}}"""
    }

    private fun roster(links: String = "{}", revision: Int = 0): String =
        """{"profiles":[{"name":"default","ui_meta":{"herald-bot-reply-threads":$links},"ui_meta_revisions":{"herald-bot-reply-threads":$revision}}]}"""

    private companion object {
        const val INITIAL_ROWS =
            """{"id":1,"role":"user","content":"Hello"},{"id":2,"role":"assistant","content":"First answer"}"""
        const val AUTHORITY_READY =
            """{"jsonrpc":"2.0","method":"event","params":{"type":"gateway.ready","payload":{"session_authority":true}}}"""
    }
}
