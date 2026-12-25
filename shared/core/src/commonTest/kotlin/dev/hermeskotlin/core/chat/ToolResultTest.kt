package dev.hermeskotlin.core.chat

import dev.hermeskotlin.core.cache.InMemoryOfflineDao
import dev.hermeskotlin.core.cache.OfflineCache
import dev.hermeskotlin.core.cache.PlainSealer
import dev.hermeskotlin.core.network.HermesJson
import dev.hermeskotlin.core.rpc.FakeGateway
import dev.hermeskotlin.core.rpc.json
import dev.hermeskotlin.core.sessions.SessionMessage
import dev.hermeskotlin.core.sessions.SessionsApi
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A long tool result: its beginning comes with the transcript, the whole of it when the call is opened. */
class ToolResultTest {
    private val long = "line of output\n".repeat(2_000).trim()

    /** Every read of the single stored row, by its path. */
    private val rowReads = mutableListOf<String>()
    private var rowStatus = HttpStatusCode.OK
    private var lastWords = "Done"

    /** A chat with one call. [knowsPreviews]: the gateway cuts long results; an older one ignores being asked to. */
    private suspend fun open(
        scope: CoroutineScope,
        knowsPreviews: Boolean,
        cache: OfflineCache? = null,
        row: (cut: Boolean) -> String = ::terminalRow,
    ): Pair<ChatSession, ToolActivity> {
        val gateway = FakeGateway(scope).apply {
            answer = { call -> if (call.method == "session.resume") """{"session_id":"rt1","running":false}""" else "{}" }
            http = { request ->
                if (request.url.encodedPath == "/api/sessions/stored-1/messages") {
                    val cut = knowsPreviews && request.url.parameters["tool_preview_chars"] != null
                    json(
                        """{"session_id":"stored-1","messages":[{"id":1,"role":"user","content":"Run it"},
                        {"id":2,"role":"assistant","content":"","tool_calls":[{"id":"c1","function":{"name":"terminal","arguments":"{}"}}]},
                        ${row(cut)},{"id":4,"role":"assistant","content":"$lastWords"}]}""",
                    )
                } else {
                    rowReads += request.url.encodedPath
                    if (rowStatus == HttpStatusCode.OK) json("""{"session_id":"stored-1","message":${row(false)}}""")
                    else json("""{"detail":"Message not found"}""", rowStatus)
                }
            }
            start(awaitConnected = false)
        }
        val chat = ChatSession(FakeGateway.URL, "stored-1", "Chat", gateway.connection, SessionsApi(gateway.client), scope, cache = cache)
        chat.start()
        val reply = chat.state.first { it.historyLoaded && it.savedCopyAt == null && it.messages.size == 2 }.messages.last()
        return chat to assertIs<ChatMessage.Assistant>(reply).tools.single()
    }

    private fun row(content: String, cut: Boolean) = buildJsonObject {
        put("id", 3)
        put("role", "tool")
        put("tool_call_id", "c1")
        put("tool_name", "terminal")
        put("content_truncated", cut)
        put("content", content)
    }.toString()

    /** Stored as the gateway stores it: the tool's JSON as text, a command's output cut inside it. */
    private fun terminalRow(cut: Boolean) =
        row(buildJsonObject { put("output", if (cut) long.take(100) else long); put("exit_code", 0) }.toString(), cut)

    /** Any other tool's JSON is cut as text, which can lose the status at its end. */
    private fun deployRow(cut: Boolean, failed: Boolean): String {
        val content = """{"log":"$long","success":${!failed}}""".replace("\n", "\\n")
        return row(if (cut) content.take(100) else content, cut)
    }

    private fun ChatSession.tool() = state.value.messages.filterIsInstance<ChatMessage.Assistant>().single().tools.single()

    @Test
    fun theWholeResultIsReadOnceWhenTheCallIsOpened() = runTest {
        val (chat, tool) = open(backgroundScope, knowsPreviews = true)
        assertEquals(3L, tool.cutRow)
        assertEquals(long.take(100).trim(), tool.output)
        assertTrue(rowReads.isEmpty())

        assertEquals(ToolResult.Whole(long, failed = false), chat.toolResult(3))
        assertEquals(ToolResult.Whole(long, failed = false), chat.toolResult(3))
        assertEquals(listOf("/api/sessions/stored-1/messages/3"), rowReads)
    }

    @Test
    fun aRowThatCantBeReadSaysWhyAndIsAskedForAgain() = runTest {
        val (chat, _) = open(backgroundScope, knowsPreviews = true)
        rowStatus = HttpStatusCode.NotFound
        assertEquals("Message not found", assertIs<ToolResult.Failed>(chat.toolResult(3)).message)

        rowStatus = HttpStatusCode.OK
        assertIs<ToolResult.Whole>(chat.toolResult(3))
        assertEquals(2, rowReads.size)
    }

    @Test
    fun aCallShowsHowItEndedOnceItsWholeResultIsRead() = runTest {
        for (failed in listOf(true, false)) {
            val (chat, tool) = open(backgroundScope, knowsPreviews = true) { cut -> deployRow(cut, failed) }
            assertTrue(tool.outcomeUnknown)
            assertFalse(tool.failed)

            assertEquals(failed, assertIs<ToolResult.Whole>(chat.toolResult(3)).failed)
            assertEquals(failed, chat.tool().failed)
            assertFalse(chat.tool().outcomeUnknown)

            // Still so when the transcript is read again and brings the cut row back.
            lastWords += " again"
            chat.retry()
            chat.state.first { state -> state.messages.filterIsInstance<ChatMessage.Assistant>().any { it.text == lastWords } }
            assertEquals(3L, chat.tool().cutRow)
            assertEquals(failed, chat.tool().failed)
            assertFalse(chat.tool().outcomeUnknown)
        }
    }

    /** A saved copy of the chat whose call, with the same id, had its result in row [rowId]. */
    private suspend fun savedCopy(rowId: Long, result: String): OfflineCache {
        val cache = OfflineCache(InMemoryOfflineDao(), PlainSealer, EmptyCoroutineContext) { 5_000L }
        val calls = HermesJson.parseToJsonElement("""[{"id":"c1","function":{"name":"terminal","arguments":"{}"}}]""")
        cache.saveTranscript(
            FakeGateway.URL, null, "stored-1",
            listOf(
                SessionMessage(id = 1, role = "user", content = JsonPrimitive("Run it")),
                SessionMessage(id = 2, role = "assistant", toolCalls = calls),
                SessionMessage(id = rowId, role = "tool", toolCallId = "c1", content = JsonPrimitive(result)),
            ),
            "stored-1",
        )
        return cache
    }

    @Test
    fun whatTheSavedCopyShowedDoesNotDecideHowACutCallEnded() = runTest {
        val failedBefore = savedCopy(rowId = 30, """{"exit_code":1}""")
        val tooBigToSave = savedCopy(rowId = 3, "x".repeat(OfflineCache.MAX_ROW_BYTES + 1))
        for (cache in listOf(failedBefore, tooBigToSave)) for (failed in listOf(true, false)) {
            val (chat, tool) = open(backgroundScope, knowsPreviews = true, cache) { cut -> deployRow(cut, failed) }
            assertTrue(tool.outcomeUnknown)
            assertFalse(tool.failed)

            assertEquals(failed, assertIs<ToolResult.Whole>(chat.toolResult(3)).failed)
            assertEquals(failed, chat.tool().failed)
            assertFalse(chat.tool().outcomeUnknown)
        }
    }

    @Test
    fun aGatewayThatDoesntCutSendsEverythingWithTheTranscript() = runTest {
        val (_, tool) = open(backgroundScope, knowsPreviews = false)
        assertNull(tool.cutRow)
        assertEquals(long, tool.output)
        assertTrue(rowReads.isEmpty())
    }
}
