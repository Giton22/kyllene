package dev.hermeskotlin.core.chat

import dev.hermeskotlin.core.rpc.FakeGateway
import dev.hermeskotlin.core.rpc.event
import dev.hermeskotlin.core.rpc.json
import dev.hermeskotlin.core.sessions.SessionsApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * [ChatSession.sendIfAllowed], for the request a wake phrase started: its leave is asked as `prompt.submit` goes out,
 * not when the gateway has answered. Refused, or withdrawn before that, nothing is sent and nothing of it stays in the
 * chat, so the next turn isn't taken for its own; and it never waits behind another prompt.
 */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class SendIfAllowedTest {

    private class Chat(val session: ChatSession, val gateway: FakeGateway, val transcriptReads: MutableStateFlow<Int>)

    private suspend fun TestScope.chat(): Chat {
        val reads = MutableStateFlow(0)
        val gateway = FakeGateway(backgroundScope, reconnects = true).apply {
            ready = { FakeGateway.QUIET_READY }
            answer = { call ->
                when (call.method) {
                    "session.resume" -> """{"session_id":"rt1","running":false}"""
                    "prompt.submit" -> """{"status":"streaming"}"""
                    else -> "{}"
                }
            }
            http = {
                reads.update { it + 1 }
                json("""{"session_id":"stored-1","messages":[]}""")
            }
            start(awaitConnected = true)
        }
        val session = ChatSession(FakeGateway.URL, "stored-1", "Chat", gateway.connection, SessionsApi(gateway.client), backgroundScope)
        session.start()
        session.state.first { it.runtimeSessionId == "rt1" && it.historyLoaded }
        return Chat(session, gateway, reads)
    }

    private fun Chat.prompts() = session.state.value.messages.filterIsInstance<ChatMessage.User>()

    @Test
    fun refusedAtDispatchNothingIsSentAndNothingOfItStays() = runTest(timeout = 10.seconds) {
        val chat = chat()
        var asked = 0
        assertFailsWith<CancellationException> { chat.session.sendIfAllowed("Revoked before dispatch", allowed = { asked++; false }) }
        assertEquals(1, asked)
        assertTrue(chat.gateway.sent("prompt.submit").isEmpty())
        assertTrue(chat.prompts().isEmpty(), "its bubble is gone")

        // No turn of this phone's is expected any more: one that starts now is someone else's, and is read as such.
        val before = chat.transcriptReads.value
        chat.gateway.socket.push(event("message.start", sessionId = "rt1"))
        chat.transcriptReads.first { it > before }
        chat.gateway.socket.push(event("message.complete", sessionId = "rt1", payload = """{"text":"Theirs.","status":"complete"}"""))
        chat.session.state.first { !it.running }

        // And the chat still sends.
        assertTrue(chat.session.send("Sent as ever"))
        assertEquals(1, chat.gateway.sent("prompt.submit").size)
    }

    @Test
    fun allowedItIsAskedAsThePromptGoesOutBeforeTheGatewayAnswers() = runTest(timeout = 10.seconds) {
        val chat = chat()
        var asked = false
        var gone = false
        val received = CompletableDeferred<FakeGateway.Call>()
        val answer = chat.gateway.answer
        chat.gateway.answer = { call ->
            if (call.method == "prompt.submit") {
                received.complete(call)
                null // Withheld, so going out is told apart from being accepted.
            } else answer(call)
        }
        val sending = async { chat.session.sendIfAllowed("One wake request", allowed = { asked = true; true }) { gone = true } }
        val call = received.await()
        assertTrue(asked)
        assertTrue(gone, "gone once its frame is with the socket, before any answer")
        assertFalse(sending.isCompleted)
        assertEquals(1, chat.gateway.sent("prompt.submit").size)
        chat.gateway.socket.push(call.reply("""{"status":"streaming"}"""))
        assertTrue(sending.await())
        assertEquals(listOf("One wake request"), chat.prompts().map { it.text })
    }

    @Test
    fun withAnotherPromptStillGoingOutItIsNotQueuedBehindIt() = runTest(timeout = 10.seconds) {
        val chat = chat()
        val first = CompletableDeferred<FakeGateway.Call>()
        val answer = chat.gateway.answer
        chat.gateway.answer = { call ->
            if (call.method == "prompt.submit" && !first.isCompleted) {
                first.complete(call)
                null
            } else answer(call)
        }
        val typed = async { chat.session.send("Typed first") }
        val held = first.await()

        // Queued behind it, the typed prompt's reply would be taken for this one's: it doesn't go, and isn't asked.
        var asked = 0
        assertFailsWith<CancellationException> { chat.session.sendIfAllowed("Recorded behind it", allowed = { asked++; true }) }
        assertEquals(listOf("Typed first"), chat.prompts().map { it.text })
        assertEquals(0, asked)

        chat.gateway.socket.push(held.reply("""{"status":"streaming"}"""))
        assertTrue(typed.await())
        assertEquals(1, chat.gateway.sent("prompt.submit").size)
    }

    @Test
    fun cutOffAsTheSocketTakesItItsBubbleStaysMarkedForTheTranscriptToSettle() = runTest(timeout = 10.seconds) {
        val chat = chat()
        val answer = chat.gateway.answer
        chat.gateway.answer = { call -> if (call.method == "prompt.submit") null else answer(call) }
        // The socket takes the frame; the send is cut off (End, Stop) before it hears so. Whether it went can't be
        // told: its bubble stays, marked as one whose arrival is unknown, instead of going as if nothing was sent.
        chat.gateway.socket.afterTaking = { frame -> if (frame["method"].toString().contains("prompt.submit")) awaitCancellation() }
        var gone = false
        val sending = async { chat.session.sendIfAllowed("Cut off as it went", allowed = { true }) { gone = true } }
        chat.gateway.socket.sent.first { list -> list.any { it["method"].toString().contains("prompt.submit") } }
        sending.cancelAndJoin()
        assertFalse(gone)
        val prompt = chat.prompts().single()
        assertEquals("Cut off as it went", prompt.text)
        assertFalse(prompt.pending)
        assertEquals(SendCheck.Unknown, prompt.check)
        assertTrue(chat.session.state.value.error.orEmpty().startsWith("Lost the connection while sending."))
    }
}
