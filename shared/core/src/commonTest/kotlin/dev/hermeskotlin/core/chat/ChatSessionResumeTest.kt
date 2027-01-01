package dev.hermeskotlin.core.chat

import dev.hermeskotlin.core.cache.InMemoryOfflineDao
import dev.hermeskotlin.core.cache.OfflineCache
import dev.hermeskotlin.core.cache.PlainSealer
import dev.hermeskotlin.core.connection.ConnectionState
import dev.hermeskotlin.core.connection.GatewayConnection
import kotlin.coroutines.EmptyCoroutineContext
import dev.hermeskotlin.core.rpc.FakeGateway
import dev.hermeskotlin.core.rpc.FakeTransport
import dev.hermeskotlin.core.rpc.isCall
import dev.hermeskotlin.core.rpc.json
import dev.hermeskotlin.core.rpc.param
import dev.hermeskotlin.core.sessions.SessionMessage
import dev.hermeskotlin.core.sessions.SessionsApi
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Instant

/** Picking the event stream up after a drop (`session.events.since`) and reading the transcript a page at a time. */
class ChatSessionResumeTest {

    private val url = FakeGateway.URL

    /** The stored transcript: odd ids are prompts `p<id>`, even ids replies `a<id>`. */
    private var transcript: List<String> = rowsUpTo(2)

    /** Every transcript read, as `limit/offset`. */
    private val reads = mutableListOf<String>()
    private var beforeRead: suspend () -> Unit = {}

    private fun rowsUpTo(last: Int) = (1..last).map { id ->
        if (id % 2 == 1) """{"id":$id,"role":"user","content":"p$id"}""" else """{"id":$id,"role":"assistant","content":"a$id"}"""
    }

    /** The gateway of the latest [connect]; its client reads [transcript] a page at a time. */
    private lateinit var gateway: FakeGateway

    private fun CoroutineScope.client() = gateway.client

    /** How the fake gateway answers (see [FakeGateway.answer]): socket, method, params. */
    private var answer: (FakeTransport, String, JsonObject) -> String? = { _, _, _ -> "{}" }

    /** The replay epoch the next connection's `gateway.ready` names. */
    private var epoch = "e1"

    /** Every connect opens a fresh transport, so a dropped link comes back; the latest is last. */
    private suspend fun connect(scope: CoroutineScope): Pair<GatewayConnection, List<FakeTransport>> {
        gateway = FakeGateway(scope).apply {
            answer = { call -> this@ChatSessionResumeTest.answer(call.socket, call.method, call.params) }
            ready = { """{"jsonrpc":"2.0","method":"event","params":{"type":"gateway.ready","payload":{"replay_epoch":"$epoch"}}}""" }
            http = { request ->
                require(request.url.encodedPath == "/api/sessions/stored-1/messages") { "unexpected ${request.url}" }
                val limit = request.url.parameters["limit"]!!.toInt()
                val offset = request.url.parameters["offset"]?.toInt() ?: 0
                reads += "$limit/$offset"
                beforeRead()
                // order=latest: the offset and limit count back from the newest row.
                val page = transcript.reversed().drop(offset).take(limit).reversed()
                json("""{"session_id":"stored-1","messages":[${page.joinToString(",")}]}""")
            }
            // Not waited on: the chat started next sees the link come up.
            start(awaitConnected = false)
        }
        return gateway.connection to gateway.sockets
    }

    private fun event(type: String, seq: Long?, payload: String = "{}", runtime: String = "rt1") =
        """{"jsonrpc":"2.0","method":"event","params":{"type":"$type","session_id":"$runtime",${seq?.let { "\"seq\":$it," } ?: ""}"payload":$payload}}"""

    private fun delta(seq: Long, text: String) = event("message.delta", seq, """{"text":"$text"}""")

    /** An event as `session.events.since` lists it. */
    private fun replayed(seq: Long, text: String) = """{"type":"message.delta","session_id":"rt1","seq":$seq,"payload":{"text":"$text"}}"""

    private fun since(vararg events: String, latest: Long, truncated: Boolean = false, epoch: String = "e1") =
        """{"events":[${events.joinToString(",")}],"latest_seq":$latest,"truncated":$truncated,"count":${events.size},"epoch":"$epoch","open_requests":[]}"""

    private fun ChatState.reply() = messages.last() as? ChatMessage.Assistant

    /**
     * A chat attached to rt1 with a turn streaming "Hel" (seqs 1-3), whose link then drops; [resume] answers the
     * `session.resume` that attaches it again.
     */
    private suspend fun droppedMidTurn(scope: CoroutineScope, resume: String = """{"session_id":"rt1","running":true}"""): Pair<ChatSession, List<FakeTransport>> {
        val base = answer
        var resumes = 0
        answer = { transport, method, params ->
            if (method == "session.resume") {
                if (resumes++ == 0) """{"session_id":"rt1","running":true}""" else resume
            } else {
                base(transport, method, params)
            }
        }
        val (connection, transports) = connect(scope)
        val chat = ChatSession(url, "stored-1", "Chat", connection, SessionsApi(scope.client()), scope)
        chat.start()
        chat.state.first { it.runtimeSessionId == "rt1" && it.historyLoaded }
        val first = transports.last()
        first.push(event("message.start", 1))
        first.push(delta(2, "He"))
        first.push(delta(3, "l"))
        chat.state.first { it.reply()?.text == "Hel" }
        first.serverClose(1006)
        chat.state.first { it.runtimeSessionId == null }
        return chat to transports
    }

    private suspend fun pauseNextHistory(): CompletableDeferred<Unit> {
        val reading = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        beforeRead = {
            beforeRead = {}
            reading.complete(Unit)
            release.await()
        }
        reading.await()
        return release
    }

    @Test
    fun aCompletionDuringReconnectHistoryClearsTheLiveReply() = runTest {
        val (chat, sockets) = droppedMidTurn(
            backgroundScope,
            """{"session_id":"rt2","running":true,"inflight":{"assistant":"Partial"}}""",
        )
        val release = pauseNextHistory()

        // An unrelated session's completion must stay out of this chat.
        sockets.last().push(event("message.complete", null, """{"text":"Other reply","status":"complete"}""", "other"))
        sockets.last().push(event("message.delta", 1, """{"text":" reply"}""", "rt2"))
        sockets.last().push(event("message.complete", 2, """{"text":"Final answer","status":"complete"}""", "rt2"))
        runCurrent()
        transcript = rowsUpTo(3) + """{"id":4,"role":"assistant","content":"Final answer"}"""
        release.complete(Unit)
        runCurrent()

        val state = chat.state.value
        assertEquals("rt2", state.runtimeSessionId)
        assertFalse(state.running)
        assertEquals(listOf("a2", "Final answer"), state.messages.filterIsInstance<ChatMessage.Assistant>().map { it.text })
    }

    @Test
    fun deltasDuringReconnectHistoryKeepTheirOrder() = runTest {
        val (chat, sockets) = droppedMidTurn(
            backgroundScope,
            """{"session_id":"rt2","running":true,"inflight":{"assistant":"Hel"}}""",
        )
        val release = pauseNextHistory()
        sockets.last().push(event("message.delta", 1, """{"text":"lo"}""", "rt2"))
        sockets.last().push(event("message.delta", 1, """{"text":"lo"}""", "rt2"))
        sockets.last().push(event("message.delta", 2, """{"text":" world"}""", "rt2"))
        runCurrent()
        release.complete(Unit)
        runCurrent()
        assertEquals("Hello world", chat.state.value.reply()?.text)
        assertTrue(chat.state.value.running)
    }

    @Test
    fun aSecondDisconnectDiscardsTheAbandonedResumesEvents() = runTest {
        val (chat, sockets) = droppedMidTurn(
            backgroundScope,
            """{"session_id":"rt2","running":true,"inflight":{"assistant":"Hel"}}""",
        )
        val release = pauseNextHistory()
        val abandoned = sockets.last()
        abandoned.push(event("message.complete", 1, """{"text":"Stale completion","status":"complete"}""", "rt2"))
        runCurrent()
        abandoned.serverClose(1006)
        chat.state.first { it.attachment is Attachment.Detached }
        release.complete(Unit)
        chat.state.first { sockets.size == 3 && it.runtimeSessionId == "rt2" }
        assertTrue(chat.state.value.running)
        assertFalse(chat.state.value.messages.any { (it as? ChatMessage.Assistant)?.text == "Stale completion" })
    }

    /** A turn that started at 100 (gateway clock) and saved its first step, text and a tool call, at [at]. */
    private fun savedFirstStep(at: Int = 105) = rowsUpTo(3) + listOf(
        """{"id":4,"role":"assistant","content":"Running it. First I need the address.","timestamp":$at,""" +
            """"tool_calls":[{"id":"t1","type":"function","function":{"name":"terminal","arguments":"{}"}}]}""",
        """{"id":5,"role":"tool","tool_call_id":"t1","content":"ok","timestamp":$at}""",
    )

    /** stored-1 opened while its turn runs, `session.resume` answering [resume]; the chat and its socket. */
    private suspend fun openMidTurn(scope: CoroutineScope, resume: String): Pair<ChatSession, FakeTransport> {
        answer = { _, method, _ -> if (method == "session.resume") resume else "{}" }
        val (connection, transports) = connect(scope)
        val chat = ChatSession(url, "stored-1", "Chat", connection, SessionsApi(scope.client()), scope)
        chat.start()
        chat.state.first { it.runtimeSessionId == "rt1" && it.historyLoaded }
        return chat to transports.last()
    }

    private val lenient = Json { ignoreUnknownKeys = true }

    private fun ChatState.replies(text: String) = messages.filterIsInstance<ChatMessage.Assistant>().filter { text in it.text }

    private fun midTurn(assistant: String, startedAt: Int? = 100) =
        """{"session_id":"rt1","running":true,${startedAt?.let { "\"turn_started_at\":$it," } ?: ""}"inflight":{"user":"p3","assistant":"$assistant","streaming":true}}"""

    @Test
    fun aChatOpenedMidTurnShowsTheStepsAlreadySavedOnce() = runTest {
        transcript = savedFirstStep()
        val (chat, socket) = openMidTurn(backgroundScope, midTurn("Running it. First I need the address."))

        val reply = chat.state.value.replies("First I need the address").single()
        assertTrue(reply.streaming)
        assertEquals(listOf("t1"), reply.tools.map { it.id }, "the saved step's tool call was lost")
        // The rest of the turn still lands on that one reply.
        socket.push(delta(1, " Found it."))
        val more = chat.state.first { it.replies("Found it").isNotEmpty() }
        assertEquals("Running it. First I need the address. Found it.", more.replies("First I need").single().text)
    }

    @Test
    fun aLiveCopyAheadOfTheSavedStepsKeepsItsText() = runTest {
        transcript = savedFirstStep()
        val (chat, _) = openMidTurn(backgroundScope, midTurn("Running it. First I need the address.Got it: the address works."))

        val reply = chat.state.value.replies("First I need the address").single()
        assertEquals("Running it. First I need the address.Got it: the address works.", reply.text)
        assertEquals(listOf("t1"), reply.tools.map { it.id })
    }

    @Test
    fun aReplyFromBeforeTheTurnStaysApart() = runTest {
        // The same words answered the previous turn, saved before this one started.
        transcript = savedFirstStep(at = 90)
        val (chat, _) = openMidTurn(backgroundScope, midTurn("Running it. First I need the address."))

        assertEquals(2, chat.state.value.replies("First I need the address").size)
    }

    @Test
    fun aDifferentLiveReplyStaysApart() = runTest {
        transcript = savedFirstStep()
        val (chat, _) = openMidTurn(backgroundScope, midTurn("Something else entirely."))

        val state = chat.state.value
        assertEquals(1, state.replies("First I need the address").size)
        assertEquals(1, state.replies("Something else entirely").size)
    }

    @Test
    fun aTurnWhosePromptDoesntShowFoldsItsSavedStepsToo() = runTest {
        // A turn started by a hidden prompt (a goal going on, say): its saved step follows the last turn's answer
        // with no prompt between them.
        transcript = rowsUpTo(1) + listOf(
            """{"id":2,"role":"assistant","content":"The last answer.","timestamp":90}""",
            """{"id":3,"role":"user","content":"Keep going.","display_kind":"hidden","timestamp":100}""",
            """{"id":4,"role":"assistant","content":"Checking the goal.","timestamp":105,""" +
                """"tool_calls":[{"id":"t1","type":"function","function":{"name":"terminal","arguments":"{}"}}]}""",
        )
        val (chat, _) = openMidTurn(backgroundScope, midTurn("Checking the goal."))

        val state = chat.state.first { it.replies("Checking the goal").size == 1 }
        val reply = state.replies("Checking the goal").single()
        assertTrue(reply.streaming)
        assertEquals(listOf("t1"), reply.tools.map { it.id }, "the saved step's tool call was lost")
        assertFalse(state.replies("The last answer").single().streaming)
    }

    @Test
    fun aSavedCallWithNoResultYetStillRunsUntilItEnds() = runTest {
        // Opened while the step's call runs: its row is saved, its result isn't yet.
        transcript = savedFirstStep().dropLast(1)
        val (chat, socket) = openMidTurn(backgroundScope, midTurn("Running it. First I need the address."))

        // The rows are laid out again once session.resume names the turn's start; then the call shows running.
        chat.state.first { it.replies("First I need the address").singleOrNull()?.tools?.singleOrNull()?.running == true }

        socket.push(event("tool.complete", 1, """{"tool_id":"t1","result":"ok"}"""))
        val done = chat.state.first { s -> s.replies("First I need the address").single().tools.single().let { !it.running } }
        assertEquals("ok", done.replies("First I need the address").single().tools.single().output)
    }

    @Test
    fun theRunningTurnsSavedStepsStartAReplyOfTheirOwn() {
        val rows = listOf(
            """{"id":1,"role":"assistant","content":"The last answer.","timestamp":90}""",
            """{"id":2,"role":"user","content":"[System: the goal goes on]","timestamp":100}""",
            """{"id":3,"role":"assistant","content":"Checking the goal.","timestamp":105}""",
        ).map { lenient.decodeFromString<SessionMessage>(it) }

        assertEquals(1, historyToMessages(rows).size, "without a running turn the steps stay one reply")
        assertEquals(listOf("The last answer.", "Checking the goal."), historyToMessages(rows, turnStartedAt = 100.0).map { (it as ChatMessage.Assistant).text })
    }

    @Test
    fun aGatewayWithoutTheTurnsStartFoldsNothing() = runTest {
        // Nothing says the saved reply is this turn's, so both stay rather than risk hiding one.
        transcript = savedFirstStep()
        val (chat, _) = openMidTurn(backgroundScope, midTurn("Running it. First I need the address.", startedAt = null))

        assertEquals(2, chat.state.value.replies("First I need the address").size)
    }

    @Test
    fun scrollingUpMidTurnKeepsTheSavedStepsInTheLiveReply() = runTest {
        // A long chat: the newest page leaves older rows to load, and its turn is running with a step saved.
        transcript = rowsUpTo(HISTORY_PAGE + 21) + listOf(
            """{"id":${HISTORY_PAGE + 22},"role":"assistant","content":"Running it. First I need the address.","timestamp":105,""" +
                """"tool_calls":[{"id":"t1","type":"function","function":{"name":"terminal","arguments":"{}"}}]}""",
        )
        val (chat, _) = openMidTurn(backgroundScope, midTurn("Running it. First I need the address."))
        assertTrue(chat.state.value.olderMessages)

        chat.loadOlder()

        val reply = chat.state.value.replies("First I need the address").single()
        assertTrue(reply.streaming)
        assertEquals(listOf("t1"), reply.tools.map { it.id })
    }

    @Test
    fun replayedToolStartsKeepTheirOrderWithoutUsingReconnectTime() = runTest {
        answer = { _, method, _ ->
            when (method) {
                "session.events.since" -> since(
                    """{"type":"tool.start","session_id":"rt1","seq":4,"payload":{"tool_id":"replayed","name":"terminal"}}""",
                    """{"type":"tool.complete","session_id":"rt1","seq":5,"payload":{"tool_id":"replayed","summary":"done"}}""",
                    latest = 5,
                )
                else -> "{}"
            }
        }
        val (chat, transports) = droppedMidTurn(backgroundScope)
        chat.state.first { it.reply()?.tools?.singleOrNull()?.completed == true }
        val socket = transports.last()
        socket.push(event("tool.start", 6, """{"tool_id":"live","name":"read_file"}"""))

        val tools = chat.state.first { it.reply()?.tools?.size == 2 }.reply()!!.tools
        assertEquals(listOf("replayed", "live"), tools.map { it.id })
        assertEquals(null, tools.first().startedAt)
        assertTrue(tools.last().startedAt != null)
    }

    @Test
    fun aTurnThatEndedWhileAwayShowsItsAnswerOnce() = runTest {
        // Opened mid-turn; the link drops, the turn ends meanwhile, and the gateway can't replay what was missed.
        transcript = savedFirstStep()
        var resumes = 0
        answer = { _, method, _ ->
            when (method) {
                "session.resume" -> if (resumes++ == 0) midTurn("Running it. First I need the address.") else """{"session_id":"rt2","running":false}"""
                "session.events.since" -> since(latest = 99, truncated = true)
                else -> "{}"
            }
        }
        val (connection, transports) = connect(backgroundScope)
        val chat = ChatSession(url, "stored-1", "Chat", connection, SessionsApi(backgroundScope.client()), backgroundScope)
        chat.start()
        chat.state.first { it.runtimeSessionId == "rt1" && it.historyLoaded }
        transcript = savedFirstStep() + listOf(
            """{"id":6,"role":"assistant","content":"Found it: the address works.","timestamp":110}""",
        )
        transports.last().serverClose(1006)

        val back = chat.state.first { it.runtimeSessionId == "rt2" && !it.running && it.replies("Found it").isNotEmpty() }
        val answer = back.replies("First I need the address").single()
        assertFalse(answer.streaming)
        assertTrue("Found it" in answer.text)
        assertEquals(listOf("t1"), answer.tools.map { it.id })
    }

    @Test
    fun aLeftOverReplyOfAnEarlierTurnTakesInNothing() = runTest {
        // This turn's first step has only a tool call; the live reply open is an older turn's, not the gateway's copy.
        transcript = rowsUpTo(3) + listOf(
            """{"id":4,"role":"assistant","content":"","timestamp":105,"tool_calls":[{"id":"t9","type":"function","function":{"name":"terminal","arguments":"{}"}}]}""",
        )
        val merged = (historyToMessages(transcript.map { lenient.decodeFromString<SessionMessage>(it) }) +
            ChatMessage.Assistant("live-0", text = "An older answer, half sent", streaming = true))
            .withSavedStepsInLiveReply(turnStartedAt = 100.0, inflightText = "")

        assertEquals(2, merged.filterIsInstance<ChatMessage.Assistant>().count { it.tools.any { t -> t.id == "t9" } || it.streaming })
        assertTrue((merged.last() as ChatMessage.Assistant).tools.isEmpty())
    }

    @Test
    fun textStreamedOntoAToolOnlyStepStaysOneReplyWhenScrollingUp() = runTest {
        // Opened while the turn's first step, a tool call with reasoning and no text yet, runs: the gateway's copy is
        // empty. Text and more reasoning stream on after that, and then older rows load.
        transcript = rowsUpTo(HISTORY_PAGE + 21) + listOf(
            """{"id":${HISTORY_PAGE + 22},"role":"assistant","content":"","reasoning":"Look it up.","timestamp":105,""" +
                """"tool_calls":[{"id":"t1","type":"function","function":{"name":"terminal","arguments":"{}"}}]}""",
        )
        val (chat, socket) = openMidTurn(backgroundScope, midTurn(""))
        socket.push(delta(1, "Found it."))
        socket.push(event("reasoning.delta", 2, """{"text":" Then check it."}"""))
        chat.state.first { it.messages.any { m -> m is ChatMessage.Assistant && "Then check it" in m.reasoning } }

        chat.loadOlder()

        val replies = chat.state.value.messages.filterIsInstance<ChatMessage.Assistant>().filter { it.tools.any { t -> t.id == "t1" } }
        val reply = replies.single()
        assertTrue(reply.streaming)
        assertEquals("Found it.", reply.text)
        assertEquals(1, Regex("Look it up").findAll(reply.reasoning).count(), "the saved reasoning came again: ${reply.reasoning}")
        assertTrue("Then check it" in reply.reasoning)
    }

    @Test
    fun aNoteOfThisDeviceBetweenTheSavedStepAndTheLiveReplyDoesntPartThem() {
        val rows = savedFirstStep().map { lenient.decodeFromString<SessionMessage>(it) }
        val merged = (historyToMessages(rows) + ChatMessage.Notice("n1", "Reconnected") +
            ChatMessage.Assistant("live-0", text = "Running it. First I need the address.", streaming = true))
            .withSavedStepsInLiveReply(turnStartedAt = 100.0, inflightText = "Running it. First I need the address.")

        val reply = merged.filterIsInstance<ChatMessage.Assistant>().single { "First I need the address" in it.text }
        assertTrue(reply.streaming)
        assertEquals(listOf("t1"), reply.tools.map { it.id })
        assertTrue(merged.any { it is ChatMessage.Notice && it.key == "n1" })
    }

    @Test
    fun foldingSavedStepsKeepsOnlyCommentaryMissingFromLiveText() {
        val rows = listOf(
            """{"id":2,"role":"assistant","content":"Starting.","timestamp":101,
                "display_commentary":["Checking.\r\n\r\nMore detail.","Looking.\r\nStill looking.","More detail","Only in history."]}""",
        ).map { lenient.decodeFromString<SessionMessage>(it) }
        val saved = historyToMessages(rows, turnStartedAt = 100.0)
        val live = ChatMessage.Assistant(
            "live-0", text = "Starting.\n\nChecking.\n\nMore detail.\n\nLooking.\nStill looking.\n\nDone.",
            streaming = true,
        )

        val merged = (saved + live).withSavedStepsInLiveReply(100.0, live.text, turnReplyKey = live.key)
        val reply = assertIs<ChatMessage.Assistant>(merged.single())
        assertEquals(live.text, reply.text)
        assertEquals(listOf("More detail", "Only in history."), reply.commentary)
    }

    @Test
    fun foldingSavedStepsRecognizesCommentaryRunTogetherWithOtherSentences() {
        val row = lenient.decodeFromString<SessionMessage>(
            """{"id":2,"role":"assistant","timestamp":101,"display_commentary":["Checking."]}""",
        )
        val saved = historyToMessages(listOf(row), turnStartedAt = 100.0)
        val examples = listOf(
            "Checking.Done." to emptyList(),
            "Earlier.Checking.\n\nDone." to emptyList(),
            "Earlier.Checking.Done." to emptyList(),
            "Earlier. Checking. Done." to emptyList(),
            "Earlier.\nChecking.\n\nDone." to emptyList(),
            "Earlier. Checking. CI is green." to emptyList(),
            "Earlier. Checking. 3 suites ran." to emptyList(),
            "e.g. checking. Done." to listOf("Checking."),
            "Checking.com" to listOf("Checking."),
            "Checking.COM" to listOf("Checking."),
            "See https://example.Checking.Com/path" to listOf("Checking."),
            "Run `Example.Checking.Parser`." to listOf("Checking."),
            "```\nExample.Checking.Parser\n```" to listOf("Checking."),
            "Still Checking." to listOf("Checking."),
        )

        examples.forEach { (text, expected) ->
            val live = ChatMessage.Assistant("live-0", text = text, streaming = true)
            val folded = (saved + live).withSavedStepsInLiveReply(100.0, live.text, turnReplyKey = live.key)
            val reply = assertIs<ChatMessage.Assistant>(folded.single())
            assertEquals(text, reply.text)
            assertEquals(expected, reply.commentary, text)
        }
    }

    @Test
    fun savedCommentaryTheStreamAlreadyShowsIsntRepeated() {
        // The stream had it as reply text (message.interim), spaced and line-ended its own way.
        val saved = ChatMessage.Assistant("s1", commentary = listOf("Step one.\r\n\r\nStep two.", "Not streamed yet."), timestamp = 101.0)
        val live = ChatMessage.Assistant("live-0", text = "Looking. Step one.\n\nStep two.\n\nStill going.", streaming = true)

        val reply = (listOf(saved, live).withSavedStepsInLiveReply(100.0, "Looking.", turnReplyKey = "live-0").single()) as ChatMessage.Assistant

        assertEquals(listOf("Not streamed yet."), reply.commentary)
    }

    @Test
    fun aFoldAgainKeepsTheLiveCopyOfARunningTool() {
        // Folded once; the saved row came again while its tool still ran, with no result row yet.
        val rows = savedFirstStep().dropLast(1).map { lenient.decodeFromString<SessionMessage>(it) }
        val saved = historyToMessages(rows, turnStartedAt = 100.0)
        val savedTool = (saved.last() as ChatMessage.Assistant).tools.single()
        val live = ChatMessage.Assistant(
            "live-0",
            text = "Running it. First I need the address.",
            tools = listOf(savedTool.copy(running = true)),
            streaming = true,
        )
        val merged = (saved + live).withSavedStepsInLiveReply(100.0, "Running it.", turnReplyKey = "live-0")

        assertTrue((merged.last() as ChatMessage.Assistant).tools.single().running)
    }

    @Test
    fun aSavedResultEndsALiveCopyStillRunning() {
        // The call's end went while the link was down and wasn't replayed; the saved row has its result.
        val saved = historyToMessages(savedFirstStep().map { lenient.decodeFromString<SessionMessage>(it) })
        val savedTool = (saved.last() as ChatMessage.Assistant).tools.single()
        val live = ChatMessage.Assistant(
            "live-0",
            text = "Running it. First I need the address.",
            tools = listOf(savedTool.copy(running = true, output = null, completed = false, startedAt = 104.0)),
            streaming = true,
        )
        val tool = ((saved + live).withSavedStepsInLiveReply(100.0, "Running it.", turnReplyKey = "live-0").last() as ChatMessage.Assistant)
            .tools.single()

        assertFalse(tool.running)
        assertEquals(savedTool.output, tool.output)
        assertTrue(tool.completed)
        assertEquals(104.0, tool.startedAt)
    }

    @Test
    fun aSavedEmptyResultEndsALiveCopyStillRunning() {
        // As above, with a call that printed nothing: its result row is there, its output empty.
        val rows = savedFirstStep().dropLast(1) + """{"id":5,"role":"tool","tool_call_id":"t1","content":"","timestamp":105}"""
        val saved = historyToMessages(rows.map { lenient.decodeFromString<SessionMessage>(it) }, turnStartedAt = 100.0)
        val savedTool = (saved.last() as ChatMessage.Assistant).tools.single()
        val live = ChatMessage.Assistant(
            "live-0",
            text = "Running it. First I need the address.",
            tools = listOf(savedTool.copy(running = true, completed = false)),
            streaming = true,
        )
        val tool = ((saved + live).withSavedStepsInLiveReply(100.0, "Running it.", turnReplyKey = "live-0").last() as ChatMessage.Assistant)
            .tools.single()

        assertFalse(tool.running, "a call that ended with nothing to say kept running")
    }

    @Test
    fun anEndTheLiveCopyGotStaysOverAnOlderSavedRow() {
        // The rows were read before the call's result was saved; the live copy got the end itself since.
        val saved = historyToMessages(savedFirstStep().dropLast(1).map { lenient.decodeFromString<SessionMessage>(it) }, turnStartedAt = 100.0)
        val savedTool = (saved.last() as ChatMessage.Assistant).tools.single()
        assertTrue(savedTool.running)
        val live = ChatMessage.Assistant(
            "live-0",
            text = "Running it. First I need the address.",
            tools = listOf(savedTool.copy(running = false, completed = true)),
            streaming = true,
        )
        val tool = ((saved + live).withSavedStepsInLiveReply(100.0, "Running it.", turnReplyKey = "live-0").last() as ChatMessage.Assistant)
            .tools.single()

        assertFalse(tool.running, "a call that ended ran again")
        assertTrue(tool.completed, "an empty completion was lost")
    }

    @Test
    fun aStepSavedAfterTextStreamedOnStillFoldsIn() = runTest {
        // Opened while the turn's first step, a tool call with no text, ran and wasn't saved yet; text streams on,
        // then the step's row is saved and read.
        transcript = rowsUpTo(3)
        val (chat, socket) = openMidTurn(backgroundScope, midTurn(""))
        socket.push(delta(1, "Found it."))
        chat.state.first { it.replies("Found it").isNotEmpty() }
        transcript = rowsUpTo(3) + listOf(
            """{"id":4,"role":"assistant","content":"","timestamp":105,"tool_calls":[{"id":"t1","type":"function","function":{"name":"terminal","arguments":"{}"}}]}""",
        )
        // Another client's turn starting reads the transcript again.
        socket.push(event("message.start", 2))

        val state = chat.state.first { s -> s.messages.any { it is ChatMessage.Assistant && it.tools.any { t -> t.id == "t1" } } }
        val reply = state.messages.filterIsInstance<ChatMessage.Assistant>().single { it.tools.any { t -> t.id == "t1" } }
        assertTrue(reply.streaming)
        assertEquals("Found it.", reply.text)
    }

    @Test
    fun aDropMidTurnPicksUpFromTheLastEventWithoutDuplicates() = runTest {
        answer = { transport, method, _ ->
            when (method) {
                // Live frames already on their way as the replay is asked for: the overlap must not show twice.
                "session.events.since" -> since(replayed(3, "l"), replayed(4, "lo"), replayed(5, " wor"), latest = 5).also {
                    transport.push(delta(5, " wor"))
                    transport.push(delta(6, "ld"))
                }
                else -> "{}"
            }
        }
        val (chat, transports) = droppedMidTurn(backgroundScope)
        val readsBefore = reads.size

        val done = chat.state.first { it.reply()?.text?.endsWith("ld") == true }

        assertEquals("Hello world", done.reply()?.text)
        val ask = transports.last().sent.value.first { it.isCall("session.events.since") }
        assertEquals("rt1", ask.param("session_id"))
        assertEquals("3", ask.param("last_seen"))
        // The seqs count in gateway.ready's epoch here; gateways up to v0.22.2 refuse either key (4000).
        assertFalse("replay_epoch" in ask["params"]!!.jsonObject)
        assertFalse("last_sequence" in ask["params"]!!.jsonObject)
        assertEquals(readsBefore, reads.size, "the transcript was read again although the replay filled the gap")

        // The rest of the turn streams on, and a frame sent twice is shown once.
        transports.last().push(delta(6, "ld"))
        transports.last().push(delta(7, "!"))
        transports.last().push(event("message.complete", 8, """{"text":"Hello world!","status":"complete"}"""))
        val finished = chat.state.first { !it.running && it.reply()?.streaming == false }
        assertEquals("Hello world!", finished.reply()?.text)
    }

    @Test
    fun aTurnThatEndedWhileAwayEndsFromTheReplay() = runTest {
        answer = { _, method, _ ->
            when (method) {
                "session.events.since" -> since(
                    replayed(4, "lo"),
                    """{"type":"message.complete","session_id":"rt1","seq":5,"payload":{"text":"Hello","status":"complete"}}""",
                    latest = 5,
                )
                else -> "{}"
            }
        }
        val (chat, _) = droppedMidTurn(backgroundScope, resume = """{"session_id":"rt1","running":false}""")

        val done = chat.state.first { !it.running && it.reply()?.streaming == false }

        assertEquals("Hello", done.reply()?.text)
        assertEquals(1, done.messages.count { it is ChatMessage.Assistant && it.text == "Hello" })
    }

    @Test
    fun aRingThatLostEventsFallsBackToTheTranscriptAndTheGatewaysCopy() = runTest {
        answer = { _, method, _ ->
            when (method) {
                "session.events.since" -> since(replayed(700, "x"), latest = 700, truncated = true)
                else -> "{}"
            }
        }
        val (chat, transports) = droppedMidTurn(
            backgroundScope,
            resume = """{"session_id":"rt1","running":true,"inflight":{"assistant":"Hello wor"}}""",
        )
        val readsBefore = reads.size

        val caught = chat.state.first { it.reply()?.text == "Hello wor" }

        assertTrue(reads.size > readsBefore, "the transcript wasn't reloaded after a replay with a hole")
        assertTrue(caught.reply()!!.streaming)
        // Live events go on from there, whatever their seq.
        transports.last().push(delta(701, "ld"))
        assertEquals("Hello world", chat.state.first { it.reply()?.text?.endsWith("ld") == true }.reply()?.text)
    }

    @Test
    fun aGatewayBeforeTheSessionAuthorityIsAskedOnlyWhatItTakes() = runTest {
        // Up to v0.22.2 the request contract forbids extra params: a replay_epoch or last_sequence gets a 4000.
        answer = { _, method, params ->
            when {
                method != "session.events.since" -> "{}"
                "replay_epoch" in params || "last_sequence" in params -> "error:4000"
                else -> since(replayed(4, "lo"), latest = 4)
            }
        }
        val (chat, _) = droppedMidTurn(backgroundScope)
        val readsBefore = reads.size

        assertEquals("Hello", chat.state.first { it.reply()?.text == "Hello" }.reply()?.text)
        assertEquals(readsBefore, reads.size)
    }

    @Test
    fun aGapTheRingCantFillReloadsAsBefore() = runTest {
        answer = { _, method, _ -> if (method == "session.events.since") since(latest = 99, truncated = true) else "{}" }
        val (chat, _) = droppedMidTurn(
            backgroundScope,
            resume = """{"session_id":"rt1","running":true,"inflight":{"assistant":"Hello"}}""",
        )

        assertEquals("Hello", chat.state.first { it.reply()?.text == "Hello" }.reply()?.text)
    }

    @Test
    fun aStepSavedWhileTheReplayCantBeHadShowsOnce() = runTest {
        // The turn saved a step past what streamed here ("Hel") while the link was down, and the gap can't be replayed.
        transcript = rowsUpTo(3) + listOf(
            """{"id":4,"role":"assistant","content":"Hello","timestamp":105,""" +
                """"tool_calls":[{"id":"t1","type":"function","function":{"name":"terminal","arguments":"{}"}}]}""",
        )
        answer = { _, method, _ -> if (method == "session.events.since") since(latest = 99, truncated = true) else "{}" }
        val (chat, _) = droppedMidTurn(
            backgroundScope,
            resume = """{"session_id":"rt1","running":true,"turn_started_at":100,"inflight":{"assistant":"Hello wor"}}""",
        )

        val caught = chat.state.first { it.reply()?.text == "Hello wor" }

        val reply = caught.messages.filterIsInstance<ChatMessage.Assistant>().single { it.text.startsWith("Hello") }
        assertTrue(reply.streaming)
        assertEquals(listOf("t1"), reply.tools.map { it.id }, "the saved step's tool call was lost")
    }

    @Test
    fun aRestartedGatewayIsNotAskedForEventsItNeverSent() = runTest {
        val (chat, transports) = droppedMidTurn(
            backgroundScope,
            resume = """{"session_id":"rt1","running":true,"inflight":{"assistant":"Hello"}}""",
        )
        // Set while the link is down: the next gateway.ready names a new run.
        epoch = "e2"

        chat.state.first { it.runtimeSessionId == "rt1" && it.reply()?.text == "Hello" }

        assertFalse(transports.last().sent.value.any { it.isCall("session.events.since") })
    }

    @Test
    fun aChatTheGatewayNoLongerHasStopsShowingATurn() = runTest {
        // Its bot was deleted mid-turn: the turn never completes, and resuming is refused.
        val (chat, _) = droppedMidTurn(backgroundScope, resume = "error:4007")

        val gone = chat.state.first { it.attachment is Attachment.Failed }

        assertFalse(gone.running)
    }

    @Test
    fun stoppingATurnWhoseChatIsGoneStopsShowingIt() = runTest {
        var resumes = 0
        answer = { _, method, _ ->
            when (method) {
                // Attached mid-turn; by the time Stop is pressed, the bot and its chat were deleted elsewhere.
                "session.resume" -> if (resumes++ == 0) """{"session_id":"rt1","running":true}""" else "error:4007"
                "session.interrupt" -> "error:4007"
                else -> "{}"
            }
        }
        val (connection, _) = connect(backgroundScope)
        val chat = ChatSession(url, "stored-1", "Chat", connection, SessionsApi(client()), backgroundScope)
        chat.start()
        chat.state.first { it.runtimeSessionId == "rt1" && it.running }

        chat.interrupt()

        assertFalse(chat.state.first { it.attachment is Attachment.Failed }.running)
    }

    @Test
    fun aTurnThatEndedOnAReapedRuntimeLeavesNoStaleLiveReply() = runTest {
        // The gateway let the runtime go while we were away: a new one, nothing to replay, the turn in the transcript.
        transcript = rowsUpTo(4)
        val (chat, transports) = droppedMidTurn(backgroundScope, resume = """{"session_id":"rt2","running":false}""")

        val back = chat.state.first { it.runtimeSessionId == "rt2" }

        assertEquals(listOf("row-1", "row-2", "row-3", "row-4"), back.messages.map { it.key })
        assertFalse(back.messages.any { it is ChatMessage.Assistant && it.streaming })
        assertFalse(transports.last().sent.value.any { it.isCall("session.events.since") })
    }

    @Test
    fun aChatCreatedHereCatchesUpAfterADropToo() = runTest {
        answer = { _, method, _ ->
            when (method) {
                "session.create" -> """{"session_id":"rt1","stored_session_id":"stored-1","info":{}}"""
                "prompt.submit" -> """{"status":"streaming"}"""
                "session.resume" -> """{"session_id":"rt1","running":true}"""
                "session.events.since" -> since(replayed(3, "lo"), latest = 3)
                else -> "{}"
            }
        }
        val (connection, transports) = connect(backgroundScope)
        connection.state.first { it is ConnectionState.Connected }
        val chat = ChatSession(url, null, null, connection, SessionsApi(backgroundScope.client()), backgroundScope)
        chat.start()
        assertTrue(chat.send("hi"))
        val first = transports.last()
        first.push(event("message.start", 1))
        first.push(delta(2, "Hel"))
        chat.state.first { it.reply()?.text == "Hel" }
        first.serverClose(1006)

        assertEquals("Hello", chat.state.first { it.reply()?.text == "Hello" }.reply()?.text)
        assertEquals("2", transports.last().sent.value.first { it.isCall("session.events.since") }.param("last_seen"))
    }

    /**
     * A chat created here running its own turn: a segment, then a tool, streamed (seqs 1-4). [since] answers
     * `session.events.since`.
     */
    private suspend fun ownTurnPastATool(scope: CoroutineScope, since: String): Pair<ChatSession, FakeTransport> {
        answer = { _, method, _ ->
            when (method) {
                "session.create" -> """{"session_id":"rt1","stored_session_id":"stored-1","info":{}}"""
                "prompt.submit" -> """{"status":"streaming"}"""
                "session.events.since" -> since
                else -> "{}"
            }
        }
        val (connection, transports) = connect(scope)
        connection.state.first { it is ConnectionState.Connected }
        val chat = ChatSession(url, null, null, connection, SessionsApi(scope.client()), scope)
        chat.start()
        assertTrue(chat.send("hi"))
        val socket = transports.last()
        socket.push(event("message.start", 1))
        socket.push(delta(2, "Looking it up."))
        socket.push(event("tool.start", 3, """{"tool_id":"t1","name":"terminal","context":"ls"}"""))
        socket.push(event("tool.complete", 4, """{"tool_id":"t1","name":"terminal","summary":"ok"}"""))
        chat.state.first { s -> s.messages.any { it is ChatMessage.Assistant && it.tools.any { t -> t.id == "t1" && !t.running } } }
        return chat to socket
    }

    @Test
    fun aFinalWhoseDeltasFellInAGapTheRingCantFillStillShows() = runTest {
        // The final response's deltas (seqs 5-7) never arrive and can't be replayed; only the turn's end does.
        val (chat, socket) = ownTurnPastATool(backgroundScope, since(latest = 99, truncated = true))

        socket.push(event("message.complete", 8, """{"text":"Found it.","status":"complete"}"""))

        val done = chat.state.first { !it.running && it.replies("Found it.").isNotEmpty() }
        val reply = done.replies("Found it.").single()
        assertEquals("Looking it up.\n\nFound it.", reply.text)
        assertEquals(listOf("t1"), reply.tools.map { it.id })
    }

    @Test
    fun aFinalMissedWhileOutOfSightShowsWhenTheTurnEnds() = runTest {
        // Back in sight mid-turn, the replay fails, so the reply goes on from what showed; the final never streamed here.
        val (chat, socket) = ownTurnPastATool(backgroundScope, since(latest = 99, truncated = true))

        chat.resync()
        socket.awaitSent { it.isCall("session.events.since") }
        testScheduler.runCurrent()
        socket.push(event("message.complete", 9, """{"text":"Found it.","status":"complete"}"""))

        val done = chat.state.first { !it.running && it.replies("Found it.").isNotEmpty() }
        assertEquals("Looking it up.\n\nFound it.", done.replies("Found it.").single().text)
    }

    @Test
    fun aGapInTheLiveStreamIsFilledBeforeWhatFollowsIt() = runTest {
        answer = { _, method, _ ->
            when (method) {
                "session.resume" -> """{"session_id":"rt1","running":false}"""
                "session.events.since" -> since(replayed(2, "b"), replayed(3, "c"), latest = 4)
                else -> "{}"
            }
        }
        val (connection, transports) = connect(backgroundScope)
        val chat = ChatSession(url, "stored-1", "Chat", connection, SessionsApi(backgroundScope.client()), backgroundScope)
        chat.start()
        chat.state.first { it.runtimeSessionId == "rt1" && it.historyLoaded }

        transports.last().push(event("message.delta", 1, """{"text":"a"}"""))
        chat.state.first { it.reply()?.text == "a" }
        transports.last().push(delta(4, "d"))

        assertEquals("abcd", chat.state.first { it.reply()?.text == "abcd" }.reply()?.text)
        assertEquals("1", transports.last().sent.value.first { it.isCall("session.events.since") }.param("last_seen"))
    }

    /** A chat attached to rt1 with a turn streaming "Hel" (seqs 1-3) on a link that stays up. */
    private suspend fun streamingHel(scope: CoroutineScope, clock: Clock = Clock.System): Pair<ChatSession, FakeTransport> {
        val base = answer
        answer = { transport, method, params ->
            if (method == "session.resume") """{"session_id":"rt1","running":true}""" else base(transport, method, params)
        }
        val (connection, transports) = connect(scope)
        val chat = ChatSession(url, "stored-1", "Chat", connection, SessionsApi(scope.client()), scope, clock = clock)
        chat.start()
        chat.state.first { it.runtimeSessionId == "rt1" && it.historyLoaded }
        val socket = transports.last()
        socket.push(event("message.start", 1))
        socket.push(delta(2, "He"))
        socket.push(delta(3, "l"))
        chat.state.first { it.reply()?.text == "Hel" }
        return chat to socket
    }

    @Test
    fun toolsHeldBehindAGapUseTheirOriginalLiveReceiptTime() = runTest {
        var now = 100L
        val clock = object : Clock { override fun now() = Instant.fromEpochSeconds(now) }
        answer = { _, method, _ -> if (method == "session.events.since") null else "{}" }
        val (chat, socket) = streamingHel(backgroundScope, clock)
        val first = """{"tool_id":"first","name":"terminal"}"""
        socket.push(event("tool.start", 5, first))
        val ask = socket.awaitSent { it.isCall("session.events.since") }

        now = 103
        socket.push(event("tool.start", 6, """{"tool_id":"second","name":"read_file"}"""))
        testScheduler.runCurrent()
        now = 200
        val replay = since(
            replayed(4, "lo"),
            """{"type":"tool.start","session_id":"rt1","seq":5,"payload":$first}""",
            latest = 5,
        )
        socket.push("""{"jsonrpc":"2.0","id":${ask["id"]},"result":$replay}""")

        val tools = chat.state.first { it.reply()?.tools?.size == 2 }.reply()!!.tools
        assertEquals(listOf("first", "second"), tools.map { it.id })
        assertEquals(listOf(100.0, 103.0), tools.map { it.startedAt })
    }

    @Test
    fun comingBackInSightPicksUpWhatWasMissedWithoutDuplicates() = runTest {
        // Answered by hand below, after the live frames.
        answer = { _, method, _ -> if (method == "session.events.since") null else "{}" }
        val (chat, socket) = streamingHel(backgroundScope)
        // The turn starting read the transcript again; that read is done before counting.
        testScheduler.runCurrent()
        val readsBefore = reads.size

        chat.resync()
        val ask = socket.awaitSent { it.isCall("session.events.since") }
        // The next live frames arrive, in order, while the replay is on its way: they must not show twice.
        socket.push(delta(4, "lo"))
        socket.push(delta(5, " wor"))
        testScheduler.runCurrent()
        socket.push("""{"jsonrpc":"2.0","id":${ask["id"]},"result":${since(replayed(4, "lo"), replayed(5, " wor"), latest = 5)}}""")
        testScheduler.runCurrent()
        socket.push(delta(6, "ld"))

        assertEquals("Hello world", chat.state.first { it.reply()?.text?.endsWith("ld") == true }.reply()?.text)
        assertEquals("3", socket.sent.value.first { it.isCall("session.events.since") }.param("last_seen"))
        assertEquals(readsBefore, reads.size, "the transcript was read again although the replay filled the gap")
    }

    @Test
    fun comingBackInSightTwiceAsksOnceWhileTheFirstRuns() = runTest {
        val (chat, socket) = streamingHel(backgroundScope)
        // Not answered yet, so the second ask comes while the first still runs.
        gateway.answer = { call -> if (call.method == "session.events.since") null else "{}" }

        chat.resync()
        val ask = socket.awaitSent { it.isCall("session.events.since") }
        chat.resync()
        testScheduler.runCurrent()
        socket.push("""{"jsonrpc":"2.0","id":${ask["id"]},"result":${since(replayed(4, "lo"), latest = 4)}}""")

        assertEquals("Hello", chat.state.first { it.reply()?.text == "Hello" }.reply()?.text)
        assertEquals(1, socket.sent.value.count { it.isCall("session.events.since") })
    }

    @Test
    fun comingBackInSightMidTurnWithoutAReplayKeepsTheReply() = runTest {
        answer = { _, method, _ -> if (method == "session.events.since") since(latest = 99, truncated = true) else "{}" }
        val (chat, socket) = streamingHel(backgroundScope)
        // The turn starting read the transcript again; that read is done before counting.
        testScheduler.runCurrent()
        val readsBefore = reads.size

        chat.resync()
        socket.sent.first { sent -> sent.any { it.isCall("session.events.since") } }
        // Live events still go through once the ask failed.
        socket.push(delta(4, "lo"))

        val after = chat.state.first { it.reply()?.text == "Hello" }
        assertTrue(after.running)
        assertEquals(readsBefore, reads.size, "a stale turn was laid over a fresh transcript")
    }

    @Test
    fun anIdleChatComingBackInSightReadsTheTranscriptAgain() = runTest {
        answer = { _, method, _ -> if (method == "session.resume") """{"session_id":"rt1","running":false}""" else "{}" }
        val (connection, _) = connect(backgroundScope)
        val chat = ChatSession(url, "stored-1", "Chat", connection, SessionsApi(backgroundScope.client()), backgroundScope)
        chat.start()
        chat.state.first { it.runtimeSessionId == "rt1" && it.historyLoaded && it.messages.size == 2 }
        // A turn ran and ended while the app was away, its events never reaching this socket.
        transcript = rowsUpTo(4)

        chat.resync()

        assertEquals(listOf("row-1", "row-2", "row-3", "row-4"), chat.state.first { it.messages.size == 4 }.messages.map { it.key })
    }

    @Test
    fun anIdleChatWithNothingToResumeFromReloadsTheTranscript() = runTest {
        answer = { _, method, _ -> if (method == "session.resume") """{"session_id":"rt1","running":false}""" else "{}" }
        val (connection, transports) = connect(backgroundScope)
        val chat = ChatSession(url, "stored-1", "Chat", connection, SessionsApi(backgroundScope.client()), backgroundScope)
        chat.start()
        chat.state.first { it.runtimeSessionId == "rt1" && it.historyLoaded }
        transcript = rowsUpTo(4)
        val dropped = transports.last()
        dropped.serverClose(1006)

        val back = chat.state.first { it.messages.size == 4 }

        assertEquals(listOf("p1", "a2", "p3", "a4"), back.messages.map { (it as? ChatMessage.User)?.text ?: (it as ChatMessage.Assistant).text })
        assertFalse(transports.last().sent.value.any { it.isCall("session.events.since") })
    }

    /** A chat over a long transcript, attached and showing its newest page. */
    private suspend fun longChat(scope: CoroutineScope, rows: Int, stored: List<String> = rowsUpTo(rows)): Pair<ChatSession, List<FakeTransport>> {
        transcript = stored
        answer = { _, method, _ -> if (method == "session.resume") """{"session_id":"rt1","running":false}""" else "{}" }
        val (connection, transports) = connect(scope)
        val chat = ChatSession(url, "stored-1", "Chat", connection, SessionsApi(scope.client()), scope)
        chat.start()
        chat.state.first { it.runtimeSessionId == "rt1" && it.historyLoaded }
        return chat to transports
    }

    private fun ChatState.keys() = messages.map { it.key }

    private fun wakes(count: Int) = (3 until 3 + count).map { id ->
        if (id % 2 == 1) """{"id":$id,"role":"user","display_kind":"internal_notification","content":"Wake"}"""
        else """{"id":$id,"role":"assistant","content":"[SILENT]"}"""
    }

    @Test
    fun aChatOpensPastSilentWakesWithoutScrolling() = runTest {
        val stored = rowsUpTo(2) + wakes(120)
        val (chat, _) = longChat(backgroundScope, stored.size, stored)
        testScheduler.runCurrent()

        assertEquals(listOf("row-1", "row-2"), chat.state.value.keys())
        assertFalse(chat.state.value.olderMessages)
    }

    @Test
    fun aHiddenSubmissionIsNotAVisiblePrompt() = runTest {
        val hidden = """{"id":63,"role":"user","display_kind":"hidden","display_metadata":{"submission_id":"wake"}}"""
        val stored = rowsUpTo(2) + wakes(60) + hidden
        val (chat, _) = longChat(backgroundScope, stored.size, stored)
        testScheduler.runCurrent()

        assertEquals("row-1", chat.state.value.messages.first().key)
        assertEquals("row-2", chat.state.value.messages[1].key)
    }

    @Test
    fun aLongSilentHistoryStopsAtTheReadLimit() = runTest {
        val stored = wakes(HISTORY_PAGE + 9 * HISTORY_PAGE_MAX)
        val (chat, _) = longChat(backgroundScope, stored.size, stored)
        testScheduler.runCurrent()

        assertTrue(chat.state.value.olderMessages)
        assertEquals(9, reads.size)
    }

    @Test
    fun aSingleVisibleReplyNeedsNoExtraPage() = runTest {
        val stored = wakes(120) + """{"id":123,"role":"assistant","content":"Here"}"""
        val (chat, _) = longChat(backgroundScope, stored.size, stored)
        testScheduler.runCurrent()

        assertEquals(listOf("row-123"), chat.state.value.keys())
        assertEquals(listOf("$HISTORY_PAGE/0"), reads)
    }

    @Test
    fun anEntirelySilentChatStopsAtTheBeginning() = runTest {
        val (chat, _) = longChat(backgroundScope, 120, wakes(120))
        testScheduler.runCurrent()

        assertTrue(chat.state.value.messages.isEmpty())
        assertFalse(chat.state.value.olderMessages)
        assertEquals(2, reads.size)
    }

    @Test
    fun aFailedReadPastSilentWakesDoesNotRetry() = runTest {
        beforeRead = { if (reads.size > 1) error("Offline") }
        val (chat, _) = longChat(backgroundScope, 120, wakes(120))
        testScheduler.runCurrent()

        assertTrue(chat.state.value.olderMessages)
        assertTrue(chat.state.value.error != null)
        assertEquals(2, reads.size)
    }

    @Test
    fun aLongChatOpensOnItsNewestPageFromATurnStart() = runTest {
        val (chat, _) = longChat(backgroundScope, 150)

        val state = chat.state.value
        assertEquals("${HISTORY_PAGE}/0", reads.first())
        assertTrue(state.olderMessages)
        // Rows 91-150, from the first prompt: 91 is one.
        assertEquals("row-91", state.messages.first().key)
        assertEquals("row-150", state.messages.last().key)
    }

    @Test
    fun scrollingUpLoadsOlderPagesAboveWithoutDisturbingTheShownOnes() = runTest {
        val (chat, _) = longChat(backgroundScope, 150)
        val shown = chat.state.value.keys()

        chat.loadOlder()

        val more = chat.state.value
        assertEquals("${HISTORY_PAGE}/60", reads.last())
        assertEquals((31..150).map { "row-$it" }, more.keys())
        assertEquals(shown, more.keys().takeLast(shown.size))
        assertTrue(more.olderMessages)
        assertFalse(more.loadingOlder)

        chat.loadOlder()

        val all = chat.state.value
        assertEquals((1..150).map { "row-$it" }, all.keys())
        assertFalse(all.olderMessages)
        // Nothing older to ask for.
        val readsSoFar = reads.size
        chat.loadOlder()
        assertEquals(readsSoFar, reads.size)
    }

    /** Background turns the bot kept silent about, two rows each, from row [first] on. */
    private fun silentTurns(first: Int, count: Int) = (0 until count).flatMap {
        val id = first + it * 2
        listOf(
            """{"id":$id,"role":"user","content":"[IMPORTANT: Background process p$id heartbeat]","display_kind":"internal_notification"}""",
            """{"id":${id + 1},"role":"assistant","content":"NO_REPLY"}""",
        )
    }

    @Test
    fun olderPagesThatComeToNoMessageAreReadPast() = runTest {
        val (chat, _) = longChat(backgroundScope, 200, rowsUpTo(10) + silentTurns(first = 11, count = 90) + rowsUpTo(200).takeLast(10))
        assertEquals((191..200).map { "row-$it" }, chat.state.value.keys())
        assertTrue(chat.state.value.olderMessages)

        chat.loadOlder()

        assertEquals(((1..10) + (191..200)).map { "row-$it" }, chat.state.value.keys())
        // The hidden rows before a page's first prompt come with the page before it.
        assertEquals(listOf("60/0", "60/10", "500/70"), reads)
        assertFalse(chat.state.value.olderMessages)
        assertFalse(chat.state.value.loadingOlder)
    }

    @Test
    fun aLongSilentStretchTakesAnotherAskAfterTheReadLimit() = runTest {
        val (chat, _) = longChat(backgroundScope, 6010, silentTurns(first = 1, count = 3000) + rowsUpTo(6010).takeLast(10))

        chat.loadOlder()
        assertEquals(9, reads.size)
        assertTrue(chat.state.value.olderMessages)
        assertFalse(chat.state.value.loadingOlder)

        chat.loadOlder()
        assertFalse(chat.state.value.olderMessages)
    }

    @Test
    fun anOlderPageStartsAtAPromptSoNoTurnIsCutInTwo() = runTest {
        // An even count: the newest page (rows 92-151) opens on a reply, so it starts at 93 instead.
        val (chat, _) = longChat(backgroundScope, 151)
        assertEquals("row-93", chat.state.value.messages.first().key)

        chat.loadOlder()

        // Read from the 59 rows loaded back: rows 33-92, from the prompt at 33.
        assertEquals("${HISTORY_PAGE}/59", reads.last())
        assertEquals((33..151).map { "row-$it" }, chat.state.value.keys())
    }

    @Test
    fun aLongTurnAboveRowsWrittenSinceIsLoadedWhole() = runTest {
        // A prompt at 1, one turn of 79 steps (2-80), then short turns from 81 on.
        fun turns(last: Int) = (1..last).map { id ->
            if (id == 1 || (id > 80 && id % 2 == 1)) """{"id":$id,"role":"user","content":"p$id"}""" else """{"id":$id,"role":"assistant","content":"a$id"}"""
        }
        val (chat, _) = longChat(backgroundScope, 90, turns(90))
        assertEquals("row-81", chat.state.value.messages.first().key)
        // A turn streamed live since: its rows are stored, but the loaded ones weren't read again.
        transcript = turns(92)

        repeat(4) { if (chat.state.value.olderMessages) chat.loadOlder() }

        val state = chat.state.value
        assertFalse(state.olderMessages)
        assertEquals(listOf("row-1", "row-2") + (81..90).map { "row-$it" }, state.keys())
        // Every step of the long turn, none skipped past.
        assertEquals((2..80).joinToString("\n\n") { "a$it" }, (state.messages[1] as ChatMessage.Assistant).text)
    }

    @Test
    fun aReplyIsPartialUntilTheStartOfItsTurnIsLoaded() = runTest {
        // One turn of 119 steps after its prompt: two pages.
        val (chat, _) = longChat(backgroundScope, 120, (1..120).map { id ->
            """{"id":$id,"role":"${if (id == 1) "user" else "assistant"}","content":"m$id"}"""
        })
        assertEquals("row-61", chat.state.value.partialReplyKey)

        chat.loadOlder()

        assertEquals(listOf("row-1", "row-2"), chat.state.value.keys())
        assertNull(chat.state.value.partialReplyKey)
    }

    @Test
    fun aReplyWhosePromptIsLoadedIsNotPartial() = runTest {
        val (chat, _) = longChat(backgroundScope, 150)

        assertTrue(chat.state.value.olderMessages)
        assertNull(chat.state.value.partialReplyKey)
    }

    @Test
    fun aChatThatBeginsWithAReplyIsPartialOnlyInASavedCopy() {
        val reply = ChatState(messages = listOf(ChatMessage.Assistant("row-1", text = "Hi")))

        assertNull(reply.partialReplyKey)
        // The copy doesn't say whether the chat goes back further.
        assertEquals("row-1", reply.copy(savedCopyAt = 1).partialReplyKey)
    }

    @Test
    fun reloadingTheNewestPageKeepsTheOlderPagesScrolledTo() = runTest {
        val (chat, _) = longChat(backgroundScope, 150)
        chat.loadOlder()
        transcript = rowsUpTo(152)

        chat.retry()

        val state = chat.state.first { it.messages.last().key == "row-152" }
        assertEquals("${HISTORY_PAGE}/0", reads.last())
        assertEquals((31..152).map { "row-$it" }, state.keys())
        assertTrue(state.olderMessages)
    }

    @Test
    fun aNewestPageThatNoLongerMeetsTheLoadedRowsStartsOver() = runTest {
        val (chat, _) = longChat(backgroundScope, 150)
        transcript = rowsUpTo(300)

        chat.retry()

        val state = chat.state.first { it.messages.last().key == "row-300" }
        assertEquals((241..300).map { "row-$it" }, state.keys())
        assertTrue(state.olderMessages)
        chat.loadOlder()
        assertEquals((181..300).map { "row-$it" }, chat.state.value.keys())
    }

    @Test
    fun loadingEverythingReadsTheWholeTranscript() = runTest {
        val (chat, _) = longChat(backgroundScope, 1_200)

        assertTrue(chat.loadAllHistory())

        val state = chat.state.value
        assertFalse(state.olderMessages)
        assertEquals("row-1", state.messages.first().key)
        assertEquals(1_200, state.messages.size)
        assertTrue(reads.drop(1).all { it.startsWith("$HISTORY_PAGE_MAX/") })
    }

    /** Sends [text] on a long chat whose gateway takes the prompt but drops the link before answering. */
    private suspend fun lostReply(scope: CoroutineScope, text: String, arrives: Boolean): SendOutcome {
        val (chat, transports) = longChat(scope, 150)
        val base = answer
        answer = { transport, method, params -> if (method == "prompt.submit") null else base(transport, method, params) }
        val transport = transports.last()
        val sending = scope.async { chat.submit(text) }
        transport.awaitSent { it.isCall("prompt.submit") }
        if (arrives) transcript = transcript + """{"id":151,"role":"user","content":"$text"}"""
        transport.serverClose(1006)
        return sending.await().also { outcome ->
            if (outcome == SendOutcome.Sent) assertEquals("row-151", chat.state.value.messages.last().key)
        }
    }

    @Test
    fun deliveryIsCheckedAgainstThePagedTranscript() = runTest {
        // 30 prompts are shown out of 75: the count lines up with the loaded stretch, not the whole transcript.
        assertEquals(SendOutcome.Sent, lostReply(backgroundScope, "deploy it", arrives = true))
    }

    @Test
    fun aPromptMissingFromThePagedTranscriptIsHandedBack() = runTest {
        // "p149" is already shown; the same text again never arrived.
        assertEquals(SendOutcome.NotSent, lostReply(backgroundScope, "p149", arrives = false))
    }

    @Test
    fun resyncKeepsOlderLoadedPagesWhenNewestPageOverlapsBeforeItsFirstPrompt() = runTest {
        // Turn 119 spans rows 120..160; rows 21..140 are loaded (user navigated up once). While asleep, rows
        // 141..160 finish turn 119 and turn 161 adds 161..180. Newest page 121..180 overlaps rows (at 121..140)
        // only before fromFirstTurn() trims it to 161..180.
        fun storedRows(last: Int) = (1..last).map { id ->
            when {
                id in 120..160 -> """{"id":$id,"role":"assistant","content":"a$id"}"""
                id == 161 || (id < 120 && id % 2 == 1) -> """{"id":$id,"role":"user","content":"p$id"}"""
                else -> """{"id":$id,"role":"assistant","content":"a$id"}"""
            }
        }
        val (chat, _) = longChat(backgroundScope, 140, storedRows(140))
        chat.loadOlder()
        assertEquals("row-21", chat.state.value.messages.first().key)

        transcript = storedRows(180)
        chat.resync()

        val state = chat.state.first { it.messages.any { m -> m.key == "row-161" } }
        assertEquals("row-21", state.messages.first().key)
        assertTrue(state.olderMessages)
    }

    @Test
    fun switchingAwayAndBackPreservesRunningTurnStartOnSessionAuthority() = runTest {
        val gateway = FakeGateway(backgroundScope, reconnects = false).apply {
            ready = { """{"jsonrpc":"2.0","method":"event","params":{"type":"gateway.ready","payload":{"session_authority":true}}}""" }
            http = { req ->
                val sid = req.url.encodedPath.substringAfter("/api/sessions/").substringBefore("/")
                if (sid == "s1") {
                    json("""{"session_id":"s1","messages":[{"id":1,"role":"user","content":"count","timestamp":1000.0}]}""")
                } else {
                    json("""{"session_id":"$sid","messages":[]}""")
                }
            }
            answer = { call ->
                when (call.method) {
                    "session.resume" -> {
                        val id = call.param("session_id").orEmpty()
                        """{"session_id":"$id","stored_session_id":"$id","running":true}"""
                    }
                    else -> "{}"
                }
            }
        }
        val connection = gateway.start()
        val host = ChatHost(connection, SessionsApi(gateway.client), backgroundScope)

        val first = host.open(FakeGateway.URL, "s1", "Chat 1", profile = "work")
        val firstReady = first.state.first { it.running && it.historyLoaded && it.turnStartedAtMillis != null }
        assertEquals(1_000_000L, firstReady.turnStartedAtMillis)

        // Switch away to another running chat (whose history has no prompt timestamp), then come back to s1.
        val second = host.open(FakeGateway.URL, "s2", "Chat 2", profile = "work")
        val secondStart = second.state.first { it.running && it.turnStartedAtMillis != null }.turnStartedAtMillis
        val reopened = host.open(FakeGateway.URL, "s1", "Chat 1", profile = "work")
        val reopenedState = reopened.state.first { it.running && it.turnStartedAtMillis != null }
        assertEquals(1_000_000L, reopenedState.turnStartedAtMillis)

        // Switching back to s2 restores the stashed turn start from ChatHost even with an empty transcript.
        val reopenedSecond = host.open(FakeGateway.URL, "s2", "Chat 2", profile = "work")
        val reopenedSecondState = reopenedSecond.state.first { it.running && it.turnStartedAtMillis != null }
        assertEquals(secondStart, reopenedSecondState.turnStartedAtMillis)
    }

    @Test
    fun inferredTurnStartWalksPastSavedToolStepsButStopsAtCompletedReply() {
        val runningTurn = listOf(
            ChatMessage.User(key = "u1", text = "old", timestamp = 100.0),
            ChatMessage.Assistant(key = "a1", text = "done", timestamp = 110.0),
            ChatMessage.User(key = "u2", text = "count to 120", timestamp = 200.0),
            ChatMessage.Assistant(
                key = "a2",
                text = "",
                tools = listOf(ToolActivity(id = "t1", name = "terminal", running = false)),
                streaming = false,
                timestamp = 205.0,
            ),
            ChatMessage.Assistant(key = "live-1", text = "", streaming = true),
        )
        assertEquals(200_000L, inferredTurnStartedAtMillis(runningTurn, maxMillis = 300_000L))

        val afterCompletedReply = listOf(
            ChatMessage.User(key = "u1", text = "old", timestamp = 100.0),
            ChatMessage.Assistant(key = "a1", text = "final answer", streaming = false, timestamp = 110.0),
            ChatMessage.Assistant(key = "live-1", text = "", streaming = true),
        )
        assertEquals(null, inferredTurnStartedAtMillis(afterCompletedReply, maxMillis = 300_000L))

        val stepWithInterimTextAndTools = listOf(
            ChatMessage.User(key = "u1", text = "old", timestamp = 100.0),
            ChatMessage.Assistant(key = "a1", text = "done", timestamp = 110.0),
            ChatMessage.User(key = "u2", text = "check status", timestamp = 200.0),
            ChatMessage.Assistant(
                key = "a2",
                text = "Let me check that for you.",
                tools = listOf(ToolActivity(id = "t1", name = "terminal", running = false)),
                streaming = false,
                timestamp = 205.0,
            ),
            ChatMessage.Assistant(key = "live-1", text = "", streaming = true),
        )
        assertEquals(200_000L, inferredTurnStartedAtMillis(stepWithInterimTextAndTools, maxMillis = 300_000L))
    }

    @Test
    fun stashedTurnStartIsConsumedWhenTurnEndsAndDoesNotPoisonLaterReconnect() = runTest {
        var resumes = 0
        answer = { _, method, _ ->
            when (method) {
                "session.resume" -> if (resumes++ == 0) {
                    """{"session_id":"rt1","running":true}"""
                } else {
                    """{"session_id":"rt2","running":true}"""
                }
                else -> "{}"
            }
        }
        transcript = emptyList()
        val (connection, transports) = connect(backgroundScope)
        val chat = ChatSession(
            url, "stored-1", "Chat", connection, SessionsApi(backgroundScope.client()), backgroundScope,
            initialTurnStartedAtMillis = 50_000L,
        )
        chat.start()
        val firstTurn = chat.state.first { it.runtimeSessionId == "rt1" && it.running }
        assertEquals(50_000L, firstTurn.turnStartedAtMillis)

        // Turn 1 ends cleanly; the stashed start must be consumed.
        transports.last().push(event("message.complete", 1, """{"text":"done"}"""))
        chat.state.first { !it.running }

        // Socket drops and reconnects into a brand-new Turn 2 (no server timestamp, no transcript timestamp).
        epoch = "e2"
        transports.last().serverClose(1006)
        val secondTurn = chat.state.first { it.runtimeSessionId == "rt2" && it.running }
        assertTrue(secondTurn.turnStartedAtMillis != null && secondTurn.turnStartedAtMillis != 50_000L)
    }

    @Test
    fun staleOfflineCacheDoesNotLockTurnStartBeforeFreshTranscriptArrives() = runTest {
        val cache = OfflineCache(InMemoryOfflineDao(), PlainSealer, EmptyCoroutineContext) { 90_000L }
        cache.saveTranscript(
            url, null, "stored-1",
            listOf(SessionMessage(id = 1, role = "user", content = JsonPrimitive("old prompt"), timestamp = 100.0)),
            "Chat",
        )
        val gate = CompletableDeferred<Unit>()
        beforeRead = { gate.await() }
        transcript = listOf(
            """{"id":1,"role":"user","content":"old prompt","timestamp":100.0}""",
            """{"id":2,"role":"assistant","content":"old answer","timestamp":110.0}""",
            """{"id":3,"role":"user","content":"new prompt","timestamp":200.0}""",
        )
        answer = { _, method, _ ->
            when (method) {
                "session.resume" -> """{"session_id":"rt1","running":true}"""
                else -> "{}"
            }
        }
        val (connection, _) = connect(backgroundScope)
        val chat = ChatSession(url, "stored-1", "Chat", connection, SessionsApi(backgroundScope.client()), backgroundScope, cache = cache)
        chat.start()
        // Wait for cached transcript + resume before releasing fresh HTTP fetch.
        chat.state.first { it.runtimeSessionId == "rt1" && it.running && it.savedCopyAt != null }
        gate.complete(Unit)

        val fresh = chat.state.first { it.savedCopyAt == null && it.messages.any { m -> m is ChatMessage.User && m.text == "new prompt" } }
        assertEquals(200_000L, fresh.turnStartedAtMillis)
    }

    @Test
    fun legacyTurnStartedAtTakesPrecedenceOverStashedAndInferredTimestamps() = runTest {
        transcript = listOf("""{"id":1,"role":"user","content":"go","timestamp":100.0}""")
        answer = { _, method, _ ->
            when (method) {
                "session.resume" -> """{"session_id":"rt1","running":true,"turn_started_at":150.0}"""
                else -> "{}"
            }
        }
        val (connection, _) = connect(backgroundScope)
        val chat = ChatSession(
            url, "stored-1", "Chat", connection, SessionsApi(backgroundScope.client()), backgroundScope,
            initialTurnStartedAtMillis = 80_000L,
        )
        chat.start()
        val ready = chat.state.first { it.runtimeSessionId == "rt1" && it.historyLoaded }
        assertEquals(150_000L, ready.turnStartedAtMillis)
    }
}
