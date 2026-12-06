package dev.hermeskotlin.core.chat

import dev.hermeskotlin.core.rpc.FakeGateway
import dev.hermeskotlin.core.rpc.event
import dev.hermeskotlin.core.rpc.json
import dev.hermeskotlin.core.sessions.SessionsApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.assertNull
import kotlin.time.Duration.Companion.seconds

/**
 * A Manual request's one-use receipt lives only on the socket and runtime session it was sent on. A dropped link
 * (as on an account or gateway switch, or a lost network) retires it: the final that arrives on the next socket, for
 * whatever request, is never handed to the voice as this request's.
 */
class ManualReplyConnectionTest {

    private suspend fun TestScope.chat(canonical: Boolean): Pair<ChatSession, FakeGateway> {
        val gw = FakeGateway(backgroundScope, reconnects = true).apply {
            ready = {
                if (canonical) """{"jsonrpc":"2.0","method":"event","params":{"type":"gateway.ready","payload":{"session_authority":true}}}"""
                else FakeGateway.QUIET_READY
            }
            answer = { call ->
                when (call.method) {
                    "session.resume" -> """{"session_id":"rt1","running":false,"execution_generation":1}"""
                    "prompt.submit" -> if (canonical) """{"admission_id":"own","status":"queued","authority_epoch":1}""" else """{"status":"streaming"}"""
                    else -> "{}"
                }
            }
            http = { json("""{"session_id":"stored-1","messages":[]}""") }
            start(awaitConnected = true)
        }
        val chat = ChatSession(FakeGateway.URL, "stored-1", "Chat", gw.connection, SessionsApi(gw.client), backgroundScope)
        chat.start()
        chat.state.first { it.runtimeSessionId == "rt1" && it.historyLoaded }
        return chat to gw
    }

    private fun stamped(type: String, admission: String, payload: String) =
        """{"jsonrpc":"2.0","method":"event","params":{"type":"$type","session_id":"rt1","admission_id":"$admission",""" +
            """"authority_epoch":1,"execution_generation":2,"payload":$payload}}"""

    @Test
    fun wakeAuthorityIsCheckedAtTheRealPromptDispatchBeforeAwaitingTheAck() = runTest(timeout = 10.seconds) {
        val (chat, gateway) = chat(canonical = true)
        val refused = ChatSession.ManualReply { false }
        assertFailsWith<CancellationException> { chat.sendManual("Revoked before dispatch", refused) }
        assertTrue(gateway.sent("prompt.submit").isEmpty())
        assertFalse(chat.state.value.messages.any { it is ChatMessage.User && it.pending })
        chat.takeManualFinal(refused)

        var committed = false
        val received = CompletableDeferred<FakeGateway.Call>()
        val answer = gateway.answer
        gateway.answer = { call ->
            if (call.method == "prompt.submit") {
                received.complete(call)
                null // Withhold ACK so dispatch is deliberately distinct from acceptance.
            } else answer(call)
        }
        val owned = ChatSession.ManualReply { committed = true; true }
        val sending = async { chat.sendManual("One valid wake request", owned) }
        val call = received.await()
        assertTrue(committed)
        assertFalse(sending.isCompleted)
        assertEquals(1, gateway.sent("prompt.submit").size)
        gateway.socket.push(call.reply("""{"admission_id":"wake","status":"queued","authority_epoch":1}"""))
        assertTrue(sending.await())
        chat.takeManualFinal(owned)
    }

    @Test
    fun aCanonicalReceiptIsRetiredWhenTheLinkDropsAndItsLaterFinalIsNotTaken() = runTest(timeout = 10.seconds) {
        val (chat, gw) = chat(canonical = true)
        val owner = ChatSession.ManualReply()
        assertEquals(true, chat.sendManual("Write the report", owner))
        assertEquals(ChatSession.ManualReply.Settlement.Pending, owner.settlement.value)

        val first = gw.socket
        first.serverClose(1006)
        owner.settlement.first { it == ChatSession.ManualReply.Settlement.Uncertain }
        chat.state.first { it.runtimeSessionId == "rt1" && gw.sockets.size == 2 }
        // The same admission's final, told on the new link: not this receipt's to hand over any more.
        gw.socket.push(stamped("message.start", "own", "{}"))
        gw.socket.push(stamped("message.complete", "own", """{"admission_id":"own","text":"Report done.","status":"complete"}"""))
        runCurrent()
        assertNull(chat.takeManualFinal(owner))
    }

    @Test
    fun aLegacyReceiptIsNotTakenFromAnotherSocket() = runTest(timeout = 10.seconds) {
        val (chat, gw) = chat(canonical = false)
        val owner = ChatSession.ManualReply()
        assertEquals(true, chat.sendManual("Write the report", owner))
        gw.socket.serverClose(1006)
        chat.state.first { it.runtimeSessionId == "rt1" && gw.sockets.size == 2 }
        gw.socket.push(event("message.start", "rt1"))
        gw.socket.push(event("message.complete", "rt1", """{"text":"Someone's final.","status":"complete"}"""))
        runCurrent()
        assertNull(chat.takeManualFinal(owner))
    }

    @Test
    fun onTheSameLinkTheReceiptHandsOverItsOwnFinalOnce() = runTest(timeout = 10.seconds) {
        val (chat, gw) = chat(canonical = false)
        val owner = ChatSession.ManualReply()
        assertEquals(true, chat.sendManual("Write the report", owner))
        gw.socket.push(event("message.start", "rt1"))
        gw.socket.push(event("message.complete", "rt1", """{"text":"Report done.","status":"complete"}"""))
        chat.state.first { !it.running && it.messages.any { m -> m is ChatMessage.Assistant && m.text.contains("Report done.") } }
        assertEquals("Report done.", chat.takeManualFinal(owner))
        // One use: taken, it's gone.
        assertNull(chat.takeManualFinal(owner))
    }
}
