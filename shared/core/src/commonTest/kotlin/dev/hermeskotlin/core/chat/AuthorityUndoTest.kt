package dev.hermeskotlin.core.chat

import dev.hermeskotlin.core.connection.ConnectionState
import dev.hermeskotlin.core.rpc.FakeGateway
import dev.hermeskotlin.core.rpc.json
import dev.hermeskotlin.core.sessions.SessionsApi
import dev.hermeskotlin.core.slash.SlashCommand
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * A typed `/undo` (#607). The session authority refuses it as a slash command with `unsupported_command`
 * (gateway/session_commands.py), so Desktop runs it as a fenced `session.mutate` `rewind` at the Nth newest prompt
 * (apps/desktop/…/slash-session-commands.ts) and puts the receipt's prompt back in the composer. An older gateway
 * still undoes it in the slash worker (`slash.exec`, a `prefill`).
 */
class AuthorityUndoTest {

    private lateinit var gateway: FakeGateway

    /** The stored transcript the REST history read answers with. */
    private var history = THREE_TURNS

    private fun params(method: String): List<JsonObject> = gateway.sent(method).map { it["params"]!!.jsonObject }

    private fun JsonObject.text(key: String) = this[key]?.jsonPrimitive?.contentOrNull

    /** An open chat on a gateway on the session [authority] or not, its other calls answered by [extra]. */
    private suspend fun chat(
        scope: CoroutineScope,
        authority: Boolean,
        extra: (FakeGateway.Call) -> String? = { null },
    ): ChatSession {
        gateway = FakeGateway(scope, reconnects = false).apply {
            ready = { if (authority) AUTHORITY_READY else FakeGateway.QUIET_READY }
            answer = { call ->
                extra(call) ?: when {
                    // What hermes-agent v0.22.1 .. v0.23.4 answer a typed /undo on the authority.
                    authority && call.method in setOf("slash.exec", "command.dispatch") ->
                        call.error(4001, "unsupported_command", "unsupported_command")
                    call.method == "session.resume" ->
                        """{"session_id":"stored-1","running":false,"revision":4,"execution_generation":2}"""
                    else -> "{}"
                }
            }
            http = { json(history) }
            start(awaitConnected = true)
        }
        val client = (gateway.connection.state.first { it is ConnectionState.Connected } as ConnectionState.Connected).client
        client.ready.await()
        assertEquals(authority, client.sessionAuthority)
        val chat = ChatSession(FakeGateway.URL, "stored-1", "Greeting", gateway.connection, SessionsApi(gateway.client), scope)
        chat.start()
        chat.state.first { it.runtimeSessionId == "stored-1" && it.historyLoaded }
        return chat
    }

    /** The authority's rewind receipt (persistence/sqlite/authority/_mutation.py `_rewind`), the transcript then cut. */
    private fun FakeGateway.Call.rewound(count: Int, target: Long, content: String, left: String): String {
        history = left
        return reply(
            """{"session_id":"stored-1","revision":5,"execution_generation":3,"operation":"rewind","rewound_count":$count,""" +
                """"target_message":{"id":$target,"role":"user","content":$content},"new_head_id":${target - 1}}""",
        )
    }

    /** The prompts and replies shown, without command cards. */
    private fun ChatSession.texts(): List<String> = state.value.messages.mapNotNull {
        when (it) {
            is ChatMessage.User -> it.text
            is ChatMessage.Assistant -> it.text
            else -> null
        }
    }

    private fun ChatSession.lastCommand() = state.value.messages.filterIsInstance<ChatMessage.Command>().last()

    @Test
    fun onTheSessionAuthorityUndoRewindsTheLastPromptAndHandsItBack() = runTest(timeout = 5.seconds) {
        val chat = chat(backgroundScope, authority = true, extra = { call ->
            if (call.method == "session.mutate") call.rewound(2, target = 5, content = "\"three\"", left = TWO_TURNS) else null
        })

        assertEquals("three", chat.runCommand(SlashCommand("undo", "")))

        val rewind = params("session.mutate").single()
        assertEquals("rewind", rewind.text("operation"))
        assertEquals("stored-1", rewind.text("session_id"))
        assertEquals("4", rewind.text("expected_revision"))
        assertEquals("2", rewind.text("expected_generation"))
        assertEquals("""{"target_message_id":5}""", rewind["payload"].toString())
        // Not asked of the slash worker first: the authority only ever refuses it there.
        assertTrue(gateway.sent("slash.exec").isEmpty() && gateway.sent("command.dispatch").isEmpty())
        assertEquals(listOf("one", "First", "two", "Second"), chat.texts())
        val command = chat.lastCommand()
        assertFalse(command.failed, command.output)
        assertTrue(command.output.startsWith("↶ Undid 1 turn (2 messages)."), command.output)
    }

    @Test
    fun onTheSessionAuthorityUndoNTakesTheNthNewestPromptAndHandsBackItsText() = runTest(timeout = 5.seconds) {
        val chat = chat(backgroundScope, authority = true, extra = { call ->
            // A prompt sent with a picture comes back as its text part alone.
            if (call.method == "session.mutate") {
                call.rewound(4, target = 3, content = """[{"type":"text","text":"two"},{"type":"image_url","image_url":{"url":"x"}}]""", left = ONE_TURN)
            } else null
        })

        assertEquals("two", chat.runCommand(SlashCommand("undo", "2")))

        assertEquals("""{"target_message_id":3}""", params("session.mutate").single()["payload"].toString())
        assertEquals(listOf("one", "First"), chat.texts())
        assertTrue(chat.lastCommand().output.startsWith("↶ Undid 2 turns (4 messages)."), chat.lastCommand().output)
    }

    @Test
    fun onTheSessionAuthorityUndoSkipsRowsThatAreNoPrompt() = runTest(timeout = 5.seconds) {
        // A scheduled job's notice and a prompt a compression archived are no turn to take back; a typed /steer is.
        history = """{"session_id":"stored-1","messages":[
            {"id":1,"role":"user","content":"old","active":false,"compacted":true},
            {"id":2,"role":"user","content":"one"},{"id":3,"role":"assistant","content":"First"},
            {"id":4,"role":"user","content":"and quickly","display_kind":"steer"},
            {"id":5,"role":"user","content":"[System: job finished]","display_kind":"internal_notification"},
            {"id":6,"role":"assistant","content":"Done"}]}"""
        val chat = chat(backgroundScope, authority = true, extra = { call ->
            if (call.method == "session.mutate") call.rewound(3, target = 2, content = "\"one\"", left = EMPTY) else null
        })

        assertEquals("one", chat.runCommand(SlashCommand("undo", "2")))

        assertEquals("""{"target_message_id":2}""", params("session.mutate").single()["payload"].toString())
    }

    @Test
    fun onTheSessionAuthorityUndoNeverTakesAPromptFromBeforeACompression() = runTest(timeout = 5.seconds) {
        // After a compression the history read joins on the ancestor's rows; the authority can't cut at those.
        history = """{"session_id":"stored-1","messages":[
            {"id":1,"role":"user","content":"old","session_id":"stored-0"},{"id":2,"role":"assistant","content":"Old","session_id":"stored-0"},
            {"id":3,"role":"user","content":"kept","compacted":true,"session_id":"stored-1"},
            {"id":4,"role":"user","content":"one","session_id":"stored-1"},{"id":5,"role":"assistant","content":"First","session_id":"stored-1"}]}"""
        val chat = chat(backgroundScope, authority = true)

        assertNull(chat.runCommand(SlashCommand("undo", "2")))

        assertTrue(gateway.sent("session.mutate").isEmpty())
        assertEquals("Nothing to undo.", chat.lastCommand().output)
    }

    @Test
    fun onTheSessionAuthorityUndoWithNothingToTakeBackSendsNothing()= runTest(timeout = 5.seconds) {
        history = ONE_TURN
        val chat = chat(backgroundScope, authority = true)

        assertNull(chat.runCommand(SlashCommand("undo", "2")))

        assertTrue(gateway.sent("session.mutate").isEmpty())
        assertEquals("Nothing to undo.", chat.lastCommand().output)
        assertEquals(listOf("one", "First"), chat.texts())
    }

    @Test
    fun onTheSessionAuthorityUndoOfNoCountSaysHowToUseIt() = runTest(timeout = 5.seconds) {
        val chat = chat(backgroundScope, authority = true)

        assertNull(chat.runCommand(SlashCommand("undo", "all")))

        assertTrue(gateway.sent("session.mutate").isEmpty())
        assertTrue(chat.lastCommand().failed)
        assertTrue(chat.lastCommand().output.contains("/undo [N]"), chat.lastCommand().output)
    }

    @Test
    fun onTheSessionAuthorityAnUndoAtStaleFencesTakesNothingAndIsReadyToTryAgain() = runTest(timeout = 5.seconds) {
        var refuse = true
        val chat = chat(backgroundScope, authority = true, extra = { call ->
            when {
                call.method != "session.mutate" -> null
                refuse ->
                    """{"jsonrpc":"2.0","id":${call.id},"error":{"code":4001,"message":"revision_conflict",""" +
                        """"data":{"reason":"revision_conflict","revision":9,"execution_generation":3}}}"""
                else -> call.rewound(2, target = 5, content = "\"three\"", left = TWO_TURNS)
            }
        })

        // Not sent again by itself: what changed elsewhere may be the very turn it would take.
        assertNull(chat.runCommand(SlashCommand("undo", "")))
        assertEquals(1, gateway.sent("session.mutate").size)
        assertTrue(chat.lastCommand().failed)
        assertTrue(chat.lastCommand().output.contains("changed somewhere else"), chat.lastCommand().output)
        assertEquals(6, chat.texts().size)

        refuse = false
        assertEquals("three", chat.runCommand(SlashCommand("undo", "")))
        val second = params("session.mutate").last()
        assertEquals("9", second.text("expected_revision"))
        assertEquals("3", second.text("expected_generation"))
    }

    @Test
    fun onABusySessionAuthorityUndoSaysToWait() = runTest(timeout = 5.seconds) {
        val chat = chat(backgroundScope, authority = true, extra = { call ->
            if (call.method == "session.mutate") call.error(4001, "session_busy", "session_busy") else null
        })

        assertNull(chat.runCommand(SlashCommand("undo", "")))

        assertTrue(chat.lastCommand().failed)
        assertTrue(chat.lastCommand().output.contains("Wait"), chat.lastCommand().output)
        assertEquals(6, chat.texts().size)
    }

    @Test
    fun aSessionAuthorityWithoutSessionMutateStillTriesTheSlashWorker() = runTest(timeout = 5.seconds) {
        val chat = chat(backgroundScope, authority = true, extra = { call ->
            when (call.method) {
                "session.mutate" -> call.error(-32601, "unknown method: session.mutate", "unknown_method")
                "slash.exec" -> call.reply("""{"type":"prefill","message":"three"}""")
                else -> null
            }
        })

        assertEquals("three", chat.runCommand(SlashCommand("undo", "")))

        assertEquals("undo", params("slash.exec").single().text("command"))
    }

    @Test
    fun onAnOlderGatewayUndoStaysWithTheSlashWorker() = runTest(timeout = 5.seconds) {
        val chat = chat(backgroundScope, authority = false, extra = { call ->
            if (call.method == "slash.exec") {
                history = TWO_TURNS
                call.reply("""{"type":"prefill","message":"three","notice":"↶ Undid 1 turn (2 message(s))."}""")
            } else null
        })

        assertEquals("three", chat.runCommand(SlashCommand("undo", "")))

        assertEquals("undo", params("slash.exec").single().text("command"))
        assertTrue(gateway.sent("session.mutate").isEmpty())
        assertEquals(listOf("one", "First", "two", "Second"), chat.texts())
    }

    private companion object {
        const val AUTHORITY_READY =
            """{"jsonrpc":"2.0","method":"event","params":{"type":"gateway.ready","payload":{"session_authority":true}}}"""

        const val EMPTY = """{"session_id":"stored-1","messages":[]}"""

        const val ONE_TURN = """{"session_id":"stored-1","messages":[
            {"id":1,"role":"user","content":"one"},{"id":2,"role":"assistant","content":"First"}]}"""

        const val TWO_TURNS = """{"session_id":"stored-1","messages":[
            {"id":1,"role":"user","content":"one"},{"id":2,"role":"assistant","content":"First"},
            {"id":3,"role":"user","content":"two"},{"id":4,"role":"assistant","content":"Second"}]}"""

        const val THREE_TURNS = """{"session_id":"stored-1","messages":[
            {"id":1,"role":"user","content":"one"},{"id":2,"role":"assistant","content":"First"},
            {"id":3,"role":"user","content":"two"},{"id":4,"role":"assistant","content":"Second"},
            {"id":5,"role":"user","content":"three"},{"id":6,"role":"assistant","content":"Third"}]}"""
    }
}
