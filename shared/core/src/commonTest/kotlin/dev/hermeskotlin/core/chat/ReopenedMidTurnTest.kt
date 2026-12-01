package dev.hermeskotlin.core.chat

import dev.hermeskotlin.core.rpc.FakeGateway
import dev.hermeskotlin.core.rpc.FakeTransport
import dev.hermeskotlin.core.rpc.json
import dev.hermeskotlin.core.sessions.ActiveSessions
import dev.hermeskotlin.core.sessions.SessionsApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * A chat left while its reply streams and opened again before the turn ends ([ChatHost.open] another chat, then this
 * one): the reply shows the whole turn so far and streams on, on the legacy gateway and on the session authority.
 */
class ReopenedMidTurnTest {

    private val url = FakeGateway.URL
    private lateinit var gateway: FakeGateway

    /** Stored rows of the chat left mid-turn: its prompt p3 is saved at submit, the reply isn't yet. */
    private var transcript = listOf(
        """{"id":1,"role":"user","content":"p1"}""",
        """{"id":2,"role":"assistant","content":"a2"}""",
        """{"id":3,"role":"user","content":"p3"}""",
    )

    private suspend fun start(scope: CoroutineScope, ready: String, answer: (FakeGateway.Call) -> String?): ChatHost {
        gateway = FakeGateway(scope).apply {
            this.answer = answer
            this.ready = { ready }
            http = { request ->
                when (request.url.encodedPath) {
                    "/api/sessions/stored-1/messages" -> json("""{"session_id":"stored-1","messages":[${transcript.joinToString(",")}]}""")
                    "/api/sessions/other/messages" -> json("""{"session_id":"other","messages":[]}""")
                    else -> error("unexpected ${request.url}")
                }
            }
            start(awaitConnected = false)
        }
        return ChatHost(gateway.connection, SessionsApi(gateway.client), scope)
    }

    private fun ChatState.reply() = messages.lastOrNull() as? ChatMessage.Assistant

    /** The reply once its text ends with [tail], or as it stands when it never does. */
    private suspend fun ChatSession.replyEndingWith(tail: String): String? =
        (withTimeoutOrNull(10_000) { state.first { it.reply()?.text?.endsWith(tail) == true } } ?: state.value).reply()?.text

    // --- Legacy gateway (tui_gateway) ---

    /** tui_gateway/session_history.py `_append_inflight_delta`: every delta of the turn, joined. */
    private var legacyInflight = ""
    private var legacySeq = 0L

    /** tui_gateway/prompt_turn.py `_emit_delta` -> `_emit("message.delta")`, seq stamped by event_replay.py. */
    private fun legacyDelta(text: String): String {
        legacyInflight += text
        return """{"jsonrpc":"2.0","method":"event","params":{"type":"message.delta","session_id":"rt1","seq":${++legacySeq},"payload":{"text":"$text"}}}"""
    }

    private fun legacyStart() =
        """{"jsonrpc":"2.0","method":"event","params":{"type":"message.start","session_id":"rt1","seq":${++legacySeq},"payload":{}}}"""

    /**
     * tui_gateway/session_registry.py `_live_session_payload` (v0.23.4) through `_resume_reuse_live`: the running
     * session's `inflight` snapshot (session_auto_continue.py `_inflight_snapshot`) carries the turn's text so far.
     */
    private fun legacyAnswer(call: FakeGateway.Call): String? = when (call.method) {
        "session.resume" -> when (call.param("session_id")) {
            "stored-1" -> """{"session_id":"rt1","session_key":"stored-1","resumed":"stored-1","messages":[],"messages_omitted":true,""" +
                """"message_count":3,"running":true,"turn_started_at":100.0,"status":"streaming","info":{},""" +
                """"inflight":{"assistant":"$legacyInflight","streaming":true,"user":"p3"}}"""
            else -> """{"session_id":"rt2","session_key":"other","resumed":"other","messages":[],"messages_omitted":true,""" +
                """"message_count":0,"running":false,"status":"idle","info":{},"inflight":null}"""
        }
        else -> "{}"
    }

    @Test
    fun legacyReopenedMidTurnShowsTheWholeReplySoFar() = runTest {
        val host = start(backgroundScope, FakeTransport.READY, ::legacyAnswer)
        val first = host.open(url, "stored-1", "Chat")
        first.state.first { it.runtimeSessionId == "rt1" && it.historyLoaded }
        val socket = gateway.sockets.last()
        socket.push(legacyStart())
        socket.push(legacyDelta("Hello "))
        socket.push(legacyDelta("wor"))
        first.state.first { it.reply()?.text == "Hello wor" }

        // Left for another chat; the turn streams on meanwhile, on the same socket.
        host.open(url, "other", "Other").state.first { it.runtimeSessionId == "rt2" }
        socket.push(legacyDelta("ld, "))

        val reopened = host.open(url, "stored-1", "Chat")
        reopened.state.first { it.runtimeSessionId == "rt1" && it.historyLoaded }
        socket.push(legacyDelta("how are"))

        assertEquals("Hello world, how are", reopened.replyEndingWith("how are"), "reply lost the text streamed before the reopen")
    }

    // --- Session authority (gateway/session_controls.py on /api/ws) ---

    private val sessionEpoch = "sess-epoch-1"
    private var sequence = 0L

    /** The authority's ring for stored-1 (session_events.py SessionEvents.publish): every frame's params, in seq order. */
    private val ring = mutableListOf<String>()

    /**
     * session_events.py `publish` (v0.23.4): the claim's execution stamp (session_authority.py `_stamp_claim`) goes
     * beside the payload of every frame of the turn, its `message.start` included; a prompt's start has an empty payload.
     */
    private fun publish(type: String, payload: String = "{}"): String {
        val params = """{"authority_epoch":1,"execution_generation":1,"admission_id":"adm-1","type":"$type","session_id":"stored-1","payload":$payload,""" +
            """"replay_epoch":"$sessionEpoch","seq":${++sequence}}"""
        ring += params
        return """{"jsonrpc":"2.0","method":"event","params":$params}"""
    }

    /** The ring dropped frames (event_replay.py `is_truncated`): every `since` answers `truncated`. */
    private var ringLost = false

    /** Frames stamped between the open's resume and its ring read: still streaming, they're published first. */
    private var streamedBeforeTheAsk = 0

    /** session_controls.py events_since + session_events.py SessionEvents.since (v0.23.4). */
    private fun since(params: JsonObject): String {
        val from = (params["last_sequence"] as? JsonPrimitive)?.longOrNull ?: (params["last_seen"] as? JsonPrimitive)?.longOrNull ?: 0
        val epoch = (params["replay_epoch"] as? JsonPrimitive)?.contentOrNull
        repeat(streamedBeforeTheAsk) { publish("thinking.delta", """{"text":""}""") }
        streamedBeforeTheAsk = 0
        // event_replay.py keeps the last _REPLAY_BUFFER_MAX (512) frames; asked from before them, `is_truncated`.
        val missing = epoch != sessionEpoch || from > sequence || from < sequence - 512 || ringLost
        val events = if (missing) emptyList() else ring.drop(from.toInt())
        return """{"events":[${events.joinToString(",")}],"latest_seq":$sequence,"last_sequence":$sequence,""" +
            """"epoch":"$sessionEpoch","replay_epoch":"$sessionEpoch","truncated":$missing,"snapshot_required":$missing,""" +
            """"count":${events.size},"open_requests":[]}"""
    }

    /** Whether stored-1's turn still runs, as its `session.resume` says. */
    private var turnRunning = true

    /**
     * session_controls.py `resume` (v0.23.4): no `inflight` and no `turn_started_at`; `last_sequence` is the ring's
     * watermark at attach (session_authority.py `attach`), so the turn's earlier frames are below it.
     */
    private fun authorityAnswer(call: FakeGateway.Call): String? = when (call.method) {
        "session.resume" -> {
            val sid = call.param("session_id")
            val running = sid == "stored-1" && turnRunning
            val (epoch, last) = if (sid == "stored-1") sessionEpoch to sequence else "other-epoch" to 0L
            """{"session_id":"$sid","stored_session_id":"$sid","messages":[],"messages_omitted":true,""" +
                """"running":$running,"authority_epoch":1,"replay_epoch":"$epoch","last_sequence":$last,""" +
                """"subscription_id":"sub-$sid","revision":1,"execution_generation":1,"pending":[],"prompts":[],"info":{},""" +
                """"pending_connection":null,"open_requests":[]}"""
        }
        "session.events.since" -> since(call.params)
        else -> "{}"
    }

    @Test
    fun authorityReopenedMidTurnShowsTheWholeReplySoFar() = runTest {
        val host = start(
            backgroundScope,
            """{"jsonrpc":"2.0","method":"event","params":{"type":"gateway.ready","payload":{"replay_epoch":"proc-epoch-1","session_authority":true}}}""",
            ::authorityAnswer,
        )
        val first = host.open(url, "stored-1", "Chat")
        first.state.first { it.runtimeSessionId == "stored-1" && it.historyLoaded }
        val socket = gateway.sockets.last()
        socket.push(publish("message.start"))
        socket.push(publish("message.delta", """{"text":"Hello "}"""))
        socket.push(publish("message.delta", """{"text":"wor"}"""))
        first.state.first { it.reply()?.text == "Hello wor" }

        // Left for another chat; the turn streams on meanwhile (the subscription stays: nothing detached it).
        host.open(url, "other", "Other").state.first { it.runtimeSessionId == "other" }
        socket.push(publish("message.delta", """{"text":"ld, "}"""))

        val reopened = host.open(url, "stored-1", "Chat")
        reopened.state.first { it.runtimeSessionId == "stored-1" && it.historyLoaded }
        socket.push(publish("message.delta", """{"text":"how are"}"""))

        assertEquals("Hello world, how are", reopened.replyEndingWith("how are"), "reply lost the text streamed before the reopen")
    }

    /** Opened for the first time on this device mid-turn (no earlier ChatSession saw the turn): the same. */
    @Test
    fun authorityOpenedMidTurnShowsTheWholeReplySoFar() = runTest {
        val host = start(
            backgroundScope,
            """{"jsonrpc":"2.0","method":"event","params":{"type":"gateway.ready","payload":{"replay_epoch":"proc-epoch-1","session_authority":true}}}""",
            ::authorityAnswer,
        )
        publish("message.start")
        publish("message.delta", """{"text":"Hello "}""")
        publish("message.delta", """{"text":"world, "}""")

        val chat = host.open(url, "stored-1", "Chat")
        chat.state.first { it.runtimeSessionId == "stored-1" && it.historyLoaded }
        gateway.sockets.last().push(publish("message.delta", """{"text":"how are"}"""))

        assertEquals("Hello world, how are", chat.replyEndingWith("how are"), "reply lost the text streamed before the open")
    }

    private val authorityReady =
        """{"jsonrpc":"2.0","method":"event","params":{"type":"gateway.ready","payload":{"replay_epoch":"proc-epoch-1","session_authority":true}}}"""

    /** Opens stored-1 mid-turn on the session authority, then streams [live] on; returns the chat. */
    private suspend fun openMidTurn(scope: CoroutineScope, vararg live: String): ChatSession {
        val host = start(scope, authorityReady, ::authorityAnswer)
        val chat = host.open(url, "stored-1", "Chat")
        chat.state.first { it.runtimeSessionId == "stored-1" && it.historyLoaded }
        live.forEach { gateway.sockets.last().push(publish("message.delta", """{"text":"$it"}""")) }
        return chat
    }

    /** gateway/run_turn_progress.py `_tool_lifecycle_payload` / `_tool_complete_payload`. */
    private fun toolPayload(id: String, result: String? = null) =
        """{"tool_id":"$id","name":"terminal","context":"ls","tool_call_id":"$id","tool_name":"terminal","args":{"command":"ls"}""" +
            (result?.let { ""","is_error":false,"result":"$it"}""" } ?: "}")

    /**
     * The turn saves each step as it goes (agent/turn_tool_round.py), and the ring repeats it: the reply shows the
     * saved call once, and the saved step folds into it.
     */
    @Test
    fun authorityOpenedMidTurnShowsASavedToolStepOnce() = runTest {
        transcript = transcript + listOf(
            """{"id":4,"role":"assistant","content":"Checking.","timestamp":200.0,"tool_calls":[{"id":"t1","type":"function","function":{"name":"terminal","arguments":"{\"command\":\"ls\"}"}}]}""",
            """{"id":5,"role":"tool","tool_call_id":"t1","content":"ok","timestamp":201.0}""",
        )
        publish("message.start")
        publish("message.delta", """{"text":"Checking. "}""")
        publish("tool.start", toolPayload("t1"))
        publish("tool.complete", toolPayload("t1", result = "ok"))
        publish("message.delta", """{"text":"Done so"}""")

        val chat = openMidTurn(backgroundScope, " far")

        assertEquals("Checking. Done so far", chat.replyEndingWith(" far"))
        val replies = chat.state.value.messages.dropWhile { (it as? ChatMessage.User)?.text != "p3" }.drop(1)
        assertEquals(1, replies.size, "the saved step shows apart from the live reply: $replies")
        assertEquals(listOf("t1"), (replies.single() as ChatMessage.Assistant).tools.map { it.id })
    }

    /**
     * A viewer attached live sees the call's output flagged (gateway/run_turn_progress.py `tool.output_risk`) and the
     * subagent it spawned (`subagent.*`): the reply rebuilt from the ring shows them too.
     */
    @Test
    fun authorityOpenedMidTurnKeepsTheRiskFlagAndSubagentsOfTheReplySoFar() = runTest {
        publish("message.start")
        publish("message.delta", """{"text":"Reading. "}""")
        publish("tool.start", toolPayload("t1"))
        publish("tool.complete", toolPayload("t1", result = "page"))
        publish("tool.output_risk", """{"tool_id":"t1","risk":"high","findings":["prompt injection"],"redacted":false}""")
        publish("subagent.start", """{"subagent_id":"s1","goal":"Read the docs","task_index":1}""")

        val chat = openMidTurn(backgroundScope, "Done")

        chat.replyEndingWith("Done")
        val tool = chat.state.value.reply()?.tools?.single { it.id == "t1" }
        assertEquals(listOf("prompt injection"), tool?.risk?.findings, "the rebuilt call lost its risk flag")
        assertEquals(listOf("s1"), chat.state.value.subagents.map { it.id }, "the rebuilt reply lost its subagent")
    }

    /**
     * The link drops after a rebuilt reply, and the turn ends meanwhile with its call left without a result (stopped):
     * the catch-up can't answer, so the chat reads the transcript again. The ended turn's saved step shows, its call
     * stopped, as a reply of a turn no longer running.
     */
    @Test
    fun authorityRebuiltTurnEndedWhileAwayShowsItsStepStopped() = runTest {
        transcript = transcript + listOf(
            """{"id":4,"role":"assistant","content":"Checking.","timestamp":200.0,"tool_calls":[{"id":"t1","type":"function","function":{"name":"terminal","arguments":"{\"command\":\"ls\"}"}}]}""",
        )
        publish("message.start")
        publish("message.delta", """{"text":"Checking. "}""")
        publish("tool.start", toolPayload("t1"))
        val chat = openMidTurn(backgroundScope, "more")
        chat.replyEndingWith("more")

        val dropped = gateway.sockets.last()
        publish("message.complete", """{"text":"Checking. more","status":"interrupted"}""")
        turnRunning = false
        ringLost = true
        dropped.serverClose(1006)

        val shown = withTimeoutOrNull(10_000) {
            chat.state.first { s ->
                gateway.sockets.last() !== dropped && !s.running && s.messages.any { it.key.startsWith("row-4") } &&
                    s.messages.filterIsInstance<ChatMessage.Assistant>().none { it.streaming }
            }
        } ?: chat.state.value
        val calls = shown.messages.filterIsInstance<ChatMessage.Assistant>().flatMap { it.tools }.filter { it.id == "t1" }
        assertEquals(listOf(false), calls.map { it.running }, "the ended turn's step: ${shown.messages}")
    }

    /** A ring that can't answer (truncated, snapshot_required) rebuilds nothing; the reply streams on from the open. */
    @Test
    fun authorityOpenedMidTurnWithTheRingLostStreamsOnFromTheOpen() = runTest {
        publish("message.start")
        publish("message.delta", """{"text":"Hello "}""")
        ringLost = true

        val chat = openMidTurn(backgroundScope, "how ", "are")

        assertEquals("how are", chat.replyEndingWith("are"))
    }

    /** The turn's start fell out of the ring: what the ring has is the middle of the reply, which isn't shown alone. */
    @Test
    fun authorityOpenedMidTurnWithoutTheStartShowsNoPartOfTheReply() = runTest {
        publish("message.delta", """{"text":"lo wor"}""")
        publish("message.delta", """{"text":"ld, "}""")

        val chat = openMidTurn(backgroundScope, "how are")

        assertEquals("how are", chat.replyEndingWith("how are"))
    }

    /** The turn the ring holds ended before the open (its running is the next one, not started yet): nothing of it is rebuilt. */
    @Test
    fun authorityOpenedAfterTheTurnEndedRebuildsNothing() = runTest {
        publish("message.start")
        publish("message.delta", """{"text":"old reply"}""")
        publish("message.complete", """{"text":"old reply","status":"complete"}""")

        val chat = openMidTurn(backgroundScope, "how are")

        assertEquals("how are", chat.replyEndingWith("how are"))
    }

    /**
     * A long chat, whose ring is full (600 seqs of an earlier turn), opened while the reply streams on: the [streamed]
     * frames stamped before the ring is read push its oldest out, and the reply is still rebuilt.
     */
    private suspend fun CoroutineScope.openLongChatMidTurn(streamed: Int): String? {
        publish("message.start")
        repeat(600) { publish("message.delta", """{"text":"."}""") }
        publish("message.complete", """{"text":"done","status":"complete"}""")
        publish("message.start")
        publish("message.delta", """{"text":"Hello "}""")
        publish("message.delta", """{"text":"world, "}""")
        streamedBeforeTheAsk = streamed
        return openMidTurn(this, "how are").replyEndingWith("how are")
    }

    @Test
    fun authorityOpenedMidTurnInALongChatShowsTheWholeReplySoFar() = runTest {
        assertEquals("Hello world, how are", backgroundScope.openLongChatMidTurn(streamed = 3))
    }

    /** More streamed in before the ask than the room left for it: the ring is read again from where it reaches now. */
    @Test
    fun authorityOpenedMidTurnInALongChatStreamingFastShowsTheWholeReplySoFar() = runTest {
        assertEquals("Hello world, how are", backgroundScope.openLongChatMidTurn(streamed = 200))
    }
    /**
     * The open's own attach turned down mid-turn (session_lifecycle.py `_reattach_refusal`), then made from the live list
     * (`session.active_list` names the turn running): the reply so far is still rebuilt from the ring, and streams on.
     */
    @Test
    fun authorityAttachedFromTheLiveListMidTurnShowsTheWholeReplySoFar() = runTest {
        publish("message.start")
        publish("message.delta", """{"text":"Hello "}""")
        publish("message.delta", """{"text":"world, "}""")
        var refused = true
        var listed = false
        val host = start(backgroundScope, authorityReady) { call ->
            when {
                call.method == "session.resume" && refused -> { refused = false; call.error(4009, "session disconnect interrupt settling") }
                call.method == "session.active_list" -> if (listed) """{"sessions":[{"id":"stored-1","session_key":"stored-1","status":"working"}]}"""
                    else """{"sessions":[]}"""
                else -> authorityAnswer(call)
            }
        }
        val active = ActiveSessions(gateway.connection, backgroundScope)
        val chat = ChatHost(gateway.connection, SessionsApi(gateway.client), backgroundScope, active = active).open(url, "stored-1", "Chat")
        chat.state.first { it.attachment is Attachment.Failed && it.historyLoaded }

        listed = true
        advanceTimeBy(10_001)
        runCurrent()
        chat.state.first { it.runtimeSessionId == "stored-1" }
        gateway.sockets.last().push(publish("message.delta", """{"text":"how are"}"""))

        assertEquals("Hello world, how are", chat.replyEndingWith("how are"), "reply lost the text streamed before the attach")
        assertEquals(2, gateway.sent("session.resume").size)
    }
}
