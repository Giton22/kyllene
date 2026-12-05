package dev.hermeskotlin.ui.voice

import dev.hermeskotlin.core.auth.AuthApi
import dev.hermeskotlin.core.auth.PersistentCookiesStorage
import dev.hermeskotlin.core.chat.ChatMessage
import dev.hermeskotlin.core.chat.ChatSession
import dev.hermeskotlin.core.connection.ConnectionState
import dev.hermeskotlin.core.connection.GatewayConnection
import dev.hermeskotlin.core.rpc.RpcTransport
import dev.hermeskotlin.core.sessions.SessionsApi
import dev.hermeskotlin.core.storage.InMemoryKeyValueStore
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.runCurrent
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalCoroutinesApi::class)
/**
 * Talk speaks only the final of its own request, on the real [VoiceController], [ChatSession] and JSON-RPC client:
 * the session authority's exact admission (before or after its acknowledgement, past another request that leaves the
 * chat idle, told twice), or on the legacy gateway the one locally pending start; never a draft, another runtime's
 * reply, a silence marker, a cancelled admission or an early error.
 */
class ManualFinalIdentityTest {
    private class Wire(canonical: Boolean) : RpcTransport {
        private val frames = Channel<String>(Channel.UNLIMITED)
        override val incoming = frames.receiveAsFlow()
        val submit = Channel<String>(Channel.UNLIMITED)
        init { frames.trySend("""{"jsonrpc":"2.0","method":"event","params":{"type":"gateway.ready","payload":{"session_authority":$canonical}}}""") }
        override suspend fun close(code: Short, reason: String) = Unit
        override suspend fun send(text: String) {
            val obj = Json.parseToJsonElement(text).jsonObject
            val id = obj["id"]?.toString() ?: return
            when (obj["method"]?.jsonPrimitive?.contentOrNull) {
                "session.create" -> result(id, """{"session_id":"rt9","stored_session_id":"stored-9","message_count":0,"messages":[],"info":{}}""")
                "prompt.submit" -> submit.trySend(id)
                else -> result(id, "{}")
            }
        }
        suspend fun finalizedDraft(session: ChatSession) {
            val settled = session.state.first { state ->
                !state.running && state.messages.filterIsInstance<ChatMessage.Assistant>().lastOrNull()?.outcome ==
                    dev.hermeskotlin.core.chat.TurnOutcome.Complete
            }
            // The display row is the chat's (draft, final, or both merged); it is never the speech receipt.
            kotlin.test.assertTrue(settled.messages.filterIsInstance<ChatMessage.Assistant>().last().text.isNotBlank())
        }
        fun result(id: String, data: String) {
            frames.trySend("""{"jsonrpc":"2.0","id":$id,"result":$data}""")
        }
        fun terminal(id: String, text: String) = event("message.complete",
            """{"admission_id":"$id","text":"$text","content":"$text","status":"complete","outcome":"completed"}""")
        fun cancelled(id: String) {
            frames.trySend("""{"jsonrpc":"2.0","method":"event","params":{"session_id":"rt9","type":"message.complete","admission_id":"$id","authority_epoch":1,"payload":{"admission_id":"$id","status":"cancelled","outcome":"cancelled"}}}""")
        }
        fun admission(id: String, status: String) = """{"admission_id":"$id","status":"$status","sequence":2,"authority_epoch":1}"""
        fun event(type: String, data: String, runtime: String = "rt9") {
            frames.trySend("""{"jsonrpc":"2.0","method":"event","params":{"session_id":"$runtime","type":"$type","payload":$data}}""")
        }
    }

    private suspend fun VoiceController.sendNext() {
        chat.first { it.phase == VoicePhase.Ready }
        talk()
        chat.first { it.phase == VoicePhase.Listening && it.hearing }
        sendNow()
    }

    private suspend fun TestScope.manual(canonical: Boolean, block: suspend (Wire, VoiceController, ChatSession, TalkFixtures.Gateway) -> Unit) {
        val wire = Wire(canonical)
        val gateway = TalkFixtures.Gateway()
        val url = TalkFixtures.gateway
        val connection = GatewayConnection(AuthApi(gateway.client, PersistentCookiesStorage(InMemoryKeyValueStore())), { _, _ -> wire }, backgroundScope)
        connection.start(url)
        connection.state.first { it is ConnectionState.Connected }
        val session = ChatSession(url, null, null, connection, SessionsApi(gateway.client), backgroundScope)
        session.start()
        val voice = VoiceController(gateway.audio, TalkFixtures.Recorder(), TalkFixtures.Player(), backgroundScope, backgroundScope)
        voice.startChat(session, url, null, mode = VoiceMode.Manual)
        try {
            voice.chat.first { it.phase == VoicePhase.Listening && it.hearing }
            voice.sendNow()
            block(wire, voice, session, gateway)
        } finally { voice.stopChat() }
    }

    @Test fun canonicalCompletionBeforeAckNeedsTheExactAdmissionNotAStoredRowId() = runTest {
        manual(canonical = true) { wire, voice, session, gateway ->
            val rpc = wire.submit.receive()
            wire.event("message.start", "{}")
            wire.event("message.delta", """{"text":"Displayed draft only."}""")
            wire.event("message.complete", """{"admission_id":"manual","text":"Owned final.","status":"complete"}""")
            wire.finalizedDraft(session)
            assertEquals(emptyList<String>(), gateway.speakBodies.value)
            wire.result(rpc, """{"admission_id":"manual","status":"terminal","outcome":"completed"}""")
            voice.chat.first { it.phase == VoicePhase.Ready }
            assertEquals(listOf("Owned final."), gateway.speakBodies.value)
        }
    }

    @Test fun canonicalQueuedTalkWaitsAcrossForeignIdleAfterAckAndReadsOwnedOnce() = runTest {
        manual(canonical = true) { wire, voice, session, gateway ->
            val rpc = wire.submit.receive()
            wire.event("message.start", "{}")
            wire.result(rpc, wire.admission("manual", "queued"))
            session.state.first { it.running }
            wire.terminal("other", "Foreign final.")
            session.state.first { !it.running }
            runCurrent()
            assertEquals(VoicePhase.Thinking, voice.chat.value.phase, "foreign idle cannot settle owned queued Talk")
            assertEquals(emptyList<String>(), gateway.speakBodies.value)
            wire.event("message.start", "{}")
            wire.terminal("manual", "Owned final.")
            wire.terminal("manual", "Owned final.")
            voice.chat.first { it.phase == VoicePhase.Ready }
            runCurrent()
            assertEquals(listOf("Owned final."), gateway.speakBodies.value)
        }
    }

    @Test fun queuedCancellationSettlesOnlyItsOwnerWithoutEndingTheActiveTurn() = runTest {
        manual(canonical = true) { wire, voice, session, gateway ->
            val rpc = wire.submit.receive()
            wire.event("message.start", "{}")
            wire.result(rpc, wire.admission("manual", "queued"))
            session.state.first { it.running }
            wire.cancelled("foreign-queued")
            runCurrent()
            assertEquals(true, session.state.value.running)
            assertEquals(VoicePhase.Thinking, voice.chat.value.phase)
            wire.cancelled("manual")
            voice.chat.first { it.phase == VoicePhase.Ready }
            assertEquals(true, session.state.value.running, "queued cancellation cannot end the active turn")
            assertEquals(emptyList<String>(), gateway.speakBodies.value)
        }
    }

    @Test fun canonicalReconcilesBothTerminalsBeforeAck() = runTest {
        manual(canonical = true) { wire, voice, session, gateway ->
            val rpc = wire.submit.receive()
            wire.event("message.start", "{}")
            wire.terminal("other", "Foreign final.")
            wire.event("message.start", "{}")
            wire.terminal("manual", "Owned final.")
            wire.terminal("manual", "Owned final.")
            session.state.first { s -> !s.running && s.messages.filterIsInstance<ChatMessage.Assistant>().any { it.text == "Owned final." } }
            runCurrent()
            assertEquals(emptyList<String>(), gateway.speakBodies.value)
            wire.result(rpc, wire.admission("manual", "terminal"))
            runCurrent()
            assertEquals(false, session.state.value.running, "terminal before ACK must not reopen Running")
            voice.chat.first { it.phase == VoicePhase.Ready }
            assertEquals(listOf("Owned final."), gateway.speakBodies.value)
        }
    }

    @Test fun canonicalEndWhileQueuedRetiresLateAndRepeatedOwnedTerminal() = runTest {
        manual(canonical = true) { wire, voice, session, gateway ->
            wire.result(wire.submit.receive(), wire.admission("old", "queued"))
            session.state.first { it.running }
            wire.terminal("other", "Foreign final.")
            session.state.first { !it.running }
            runCurrent()
            assertEquals(VoicePhase.Thinking, voice.chat.value.phase)
            voice.end()
            voice.chat.first { it.phase == VoicePhase.Ready }
            wire.event("message.start", "{}")
            wire.terminal("old", "Late old reply.")
            wire.terminal("old", "Late old reply.")
            runCurrent()
            assertEquals(emptyList<String>(), gateway.speakBodies.value)
            voice.sendNext()
            wire.result(wire.submit.receive(), wire.admission("new", "started"))
            session.state.first { it.running }
            wire.terminal("old", "Late old reply.")
            wire.event("message.start", "{}")
            wire.terminal("new", "New reply.")
            voice.chat.first { it.phase == VoicePhase.Ready }
            assertEquals(listOf("New reply."), gateway.speakBodies.value)
        }
    }

    @Test fun canonicalPreAckBufferOverflowFailsClosedWithoutHoldingManual() = runTest {
        manual(canonical = true) { wire, voice, session, gateway ->
            val rpc = wire.submit.receive()
            repeat(12) { i ->
                wire.event("message.start", "{}")
                wire.terminal("foreign-$i", "Foreign response $i.")
            }
            wire.event("message.start", "{}")
            wire.terminal("manual", "Own response after overflow.")
            session.state.first { s -> !s.running && s.messages.filterIsInstance<ChatMessage.Assistant>().any { it.text == "Own response after overflow." } }
            wire.result(rpc, wire.admission("manual", "terminal"))
            runCurrent()
            assertEquals(VoicePhase.Ready, voice.chat.value.phase)
            assertEquals(emptyList<String>(), gateway.speakBodies.value)
            assertEquals(false, session.state.value.running)
        }
    }

    @Test fun standalonePreStartErrorBeforeAckSettlesSilentlyAndNextTurnReads() = runTest { legacyEarlyFailure(beforeAck = true) }

    @Test fun standalonePreStartErrorAfterAckSettlesSilentlyAndNextTurnReads() = runTest { legacyEarlyFailure(beforeAck = false) }

    private suspend fun TestScope.legacyEarlyFailure(beforeAck: Boolean) {
        manual(canonical = false) { wire, voice, session, gateway ->
            val rpc = wire.submit.receive()
            val ack = """{"status":"streaming"}"""
            if (!beforeAck) {
                wire.result(rpc, ack)
                session.state.first { it.running }
            }
            wire.event("message.complete", """{"text":"Early refusal.","status":"error","error":"agent initialization failed"}""")
            session.state.first { s -> !s.running && s.messages.filterIsInstance<ChatMessage.Assistant>().any { it.text == "Early refusal." } }
            if (beforeAck) wire.result(rpc, ack)
            runCurrent()
            assertEquals(VoicePhase.Ready, voice.chat.value.phase, "pre-start error must settle with no second terminal")
            assertEquals(emptyList<String>(), gateway.speakBodies.value)
            assertEquals(false, session.state.value.running)

            voice.sendNext()
            wire.result(wire.submit.receive(), ack)
            session.state.first { it.running }
            wire.event("message.start", "{}")
            wire.event("message.complete", """{"text":"Next reply.","status":"complete"}""")
            voice.chat.first { it.phase == VoicePhase.Ready }
            assertEquals(listOf("Next reply."), gateway.speakBodies.value, "early error must not leak a pending start")
        }
    }

    @Test fun standaloneStartAndTerminalMayBothPrecedeStreamingAck() = runTest {
        manual(canonical = false) { wire, voice, session, gateway ->
            val rpc = wire.submit.receive()
            wire.event("message.start", "{}")
            wire.event("message.delta", """{"text":"Displayed draft only."}""")
            wire.event("message.complete", """{"text":"Owned final.","status":"complete"}""")
            wire.finalizedDraft(session)
            assertEquals(emptyList<String>(), gateway.speakBodies.value)
            wire.result(rpc, """{"status":"streaming"}""")
            voice.chat.first { it.phase == VoicePhase.Ready }
            assertEquals(listOf("Owned final."), gateway.speakBodies.value)
        }
    }

    @Test fun standaloneForeignRuntimeIsNotAnOwnedCompletionAndSilenceMarkerStaysSilent() = runTest {
        manual(canonical = false) { wire, voice, session, gateway ->
            wire.result(wire.submit.receive(), """{"status":"streaming"}""")
            session.state.first { it.running }
            wire.event("message.start", "{}")
            wire.event("message.complete", """{"text":"Foreign final.","status":"complete"}""", runtime = "neighbour")
            wire.event("message.complete", """{"text":"NO_REPLY","status":"complete"}""")
            voice.chat.first { it.phase == VoicePhase.Ready }
            assertEquals(emptyList<String>(), gateway.speakBodies.value)
        }
    }
}
