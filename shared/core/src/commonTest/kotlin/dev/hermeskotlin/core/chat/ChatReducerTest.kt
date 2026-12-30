package dev.hermeskotlin.core.chat

import dev.hermeskotlin.core.network.HermesJson
import dev.hermeskotlin.core.rpc.GatewayEvent
import dev.hermeskotlin.core.sessions.SessionMessage
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class ChatReducerTest {

    @Test
    fun aSilentBackgroundTurnKeepsItsOwnToolsAndDoesNotChangeThePreviousReply() {
        for (kind in listOf("internal_notification", "process_complete", "async_delegation_complete")) {
            val rows = HermesJson.decodeFromString<List<SessionMessage>>("""[
                {"id":1,"role":"assistant","content":"Earlier reply"},
                {"id":2,"role":"user","display_kind":"$kind","content":"Background work"},
                {"id":3,"role":"assistant","tool_calls":[{"id":"t","function":{"name":"read_file"}}]},
                {"id":4,"role":"tool","tool_call_id":"t","content":"ok"},
                {"id":5,"role":"assistant","content":"NO_REPLY"}
            ]""")
            val replies = historyToMessages(rows).filterIsInstance<ChatMessage.Assistant>()
            assertEquals(2, replies.size, kind)
            assertEquals(1L, replies.first().reactionRowId)
            assertTrue(replies.first().tools.isEmpty())
            assertEquals("t", replies.last().tools.single().id)
            assertTrue(replies.last().silentBackground)
            assertEquals("", replies.last().text)
        }
    }

    @Test
    fun onlyAnExplicitSilentBackgroundResultLabelsTheToolList() {
        fun reply(kind: String, final: String, before: String = ""): ChatMessage.Assistant {
            val rows = HermesJson.decodeFromString<List<SessionMessage>>("""[
                {"role":"user","display_kind":"$kind","content":"Check"},
                {"role":"assistant","content":"$before","tool_calls":[{"id":"t","function":{"name":"search"}}]},
                {"role":"tool","tool_call_id":"t","content":"ok"},
                {"role":"assistant","content":"$final"}
            ]""")
            return historyToMessages(rows).filterIsInstance<ChatMessage.Assistant>().single()
        }
        assertTrue(reply("internal_notification", "[SILENT]").silentBackground)
        assertFalse(reply("", "NO_REPLY").silentBackground)
        assertFalse(reply("internal_notification", "").silentBackground)
        assertFalse(reply("internal_notification", "NO_REPLY is a marker").silentBackground)
        assertFalse(reply("internal_notification", "NO_REPLY", "Real reply").silentBackground)
    }

    @Test
    fun missingResultsAndInterruptedHistoryDoNotClaimSilence() {
        val rows = HermesJson.decodeFromString<List<SessionMessage>>("""[
            {"role":"user","display_kind":"internal_notification","content":"Check"},
            {"role":"assistant","tool_calls":[{"id":"a","function":{"name":"search"}}]},
            {"role":"tool","tool_call_id":"a","content":"ok"},
            {"role":"assistant","content":"NO_REPLY"}
        ]""")
        fun quiet(input: List<SessionMessage>) = historyToMessages(input).filterIsInstance<ChatMessage.Assistant>().last().silentBackground
        val failed = rows[2].copy(content = JsonPrimitive("""{"success":false}"""))
        val retry = rows[1].copy(toolCalls = HermesJson.parseToJsonElement("""[{"id":"b","function":{"name":"search"}}]"""))
        val recovered = rows.take(2) + failed + retry + rows[2].copy(toolCallId = "b") + rows.last()
        val summary = historyToMessages(recovered).filterIsInstance<ChatMessage.Assistant>().single()
        assertTrue(summary.silentBackground)
        assertEquals(listOf(true, false), summary.tools.map { it.failed })
        assertFalse(quiet(recovered.dropLast(1)))
        assertFalse(quiet(recovered.dropLast(2) + rows.last()))
        assertFalse(quiet(recovered.dropLast(1) + rows.last().copy(displayKind = "failed_turn")))
        val fromBot = rows.first().copy(content = JsonPrimitive("Message from 🤖 scribe (@scribe): ping"))
        val result = historyToMessages(listOf(fromBot) + rows.drop(1)).filterIsInstance<ChatMessage.Assistant>().single()
        assertTrue(result.silentBackground)
        assertEquals(null, result.repliedTo)
        assertFalse(quiet(rows.drop(1)))
        assertFalse(quiet(rows.dropLast(1)))
        assertFalse(quiet(rows.take(2) + rows.last()))
        assertFalse(quiet(rows.dropLast(1) + rows.last().copy(displayMetadata = HermesJson.parseToJsonElement("""{"interrupted":true}"""))))
        assertEquals(2, historyToMessages(rows + rows).filterIsInstance<ChatMessage.Assistant>().count { it.silentBackground })
    }

    @Test
    fun successfulBlankDeliveryRetiresOnlyTheBareStreamedMarker() {
        assertTrue(TranscriptRows.mayBeSilence("NO_"))
        assertTrue(TranscriptRows.mayBeSilence("*NO_"))
        assertTrue(TranscriptRows.mayBeSilence("NO_RE"))
        assertTrue(TranscriptRows.mayBeSilence("*NO_RE"))
        assertFalse(TranscriptRows.isSilence("+SILENT+"))
        assertTrue(TranscriptRows.mayBeSilence("NO_REPLY"))
        assertFalse(TranscriptRows.mayBeSilence("NO problem"))
        assertFalse(TranscriptRows.mayBeSilence("No,"))
        assertFalse(TranscriptRows.isSilence("~NO_REPLY~"))
        val live = ChatState().reduce(event("message.start"))
            .reduce(event("message.delta", """{"text":"NO"}"""))
            .reduce(event("message.delta", """{"text":"_REPLY"}"""))
        assertTrue(live.reduce(event("message.complete", """{"status":"complete","text":null}""")).messages.isEmpty())
        assertTrue(live.reduce(event("message.complete", """{"status":"complete","reasoning":"Quiet"}""")).messages.isEmpty())
        assertTrue(live.reduce(event("message.complete", """{"text":null}""")).messages.isEmpty())
        assertTrue(live.reduce(event("message.complete", """{"status":"complete","text":"NO_REPLY"}""")).messages.isEmpty())
        val delivered = ChatState().reduce(event("message.complete", """{"status":"complete","text":"No reply."}"""))
        assertEquals("No reply.", assertIs<ChatMessage.Assistant>(delivered.messages.single()).text)
        val stopped = live.reduce(event("message.complete", """{"status":"interrupted"}"""))
        assertEquals("NO_REPLY", assertIs<ChatMessage.Assistant>(stopped.messages.single()).text)
        val words = live.reduce(event("message.delta", """{"text":" is a marker"}""")).reduce(event("message.complete"))
        assertEquals("NO_REPLY is a marker", assertIs<ChatMessage.Assistant>(words.messages.single()).text)
    }

    @Test
    fun dismissedAutomationStaysHiddenThroughRoutineProgress() {
        val control = ControlFixtures.parse(ControlFixtures.GOAL_LOOP_HEARTBEAT)!!
        val hidden = ChatState(control = control, controlDismissed = true)
        val goal = control.goal!!
        val progress = control.copy(
            revision = "new",
            goal = goal.copy(turnsUsed = goal.turnsUsed + 1, updatedAt = 123.0),
            loop = control.loop!!.copy(ticksFired = 7, nextDueAt = 456.0),
            heartbeat = control.heartbeat!!.copy(fireCount = 8, lastFiredAt = 123.0),
        )
        val updated = hidden.withControl(progress)
        assertEquals(progress, updated.control)
        assertTrue(updated.controlDismissed)
        assertFalse(updated.withControl(control.copy(goal = goal.copy(title = "New goal"))).controlDismissed)
        assertFalse(updated.withControl(control.copy(loop = null)).controlDismissed)
        assertFalse(updated.withControl(null).controlDismissed)
    }

    @Test
    fun dismissedPlanStaysHiddenOnReplayButReturnsOnNewRevision() {
        val plan = TodoList(listOf(TodoItem("a", "Check", TodoStatus.Completed)), revision = 1)
        val hidden = ChatState(todos = plan, planDismissed = true)
        val replay = hidden.copy(running = true).withTodos(plan.copy())
        assertTrue(replay.todosLive)
        assertTrue(replay.planDismissed)
        assertFalse(replay.withTodos(plan.copy(revision = 2)).planDismissed)
    }

    @Test
    fun reopenedPdfReferenceRemainsOnePdfAttachment() {
        for ((reference, name) in mapOf(
            "`attachments/annual report.pdf`" to "annual report.pdf",
            "\"attachments/annual `report.pdf\"" to "annual `report.pdf",
            "'attachments/annual `\"report.pdf'" to "annual `\"report.pdf",
            "attachments/report.pdf" to "report.pdf",
        )) {
            val footer = "\n\n--- Attached Context ---\n\n📄 @file:$reference (3 tokens)\n```\nExtracted text\n```"
            // What the gateway writes for a PDF, which it doesn't inline (`_on_disk_reference_block`).
            val binary = "\n\n--- Attached Context ---\n\n📎 @file:$reference (application/pdf, 2.1 MB) — binary file, " +
                "not inlined as text. It is available on disk at `/home/u/work/attachments/$name`. Use your tools to work with it."
            for (text in listOf(
                "@file:$reference\n\nWhat's on page 61?",
                "What's on page 61?$footer",
                "@file:$reference\n\nWhat's on page 61?$footer",
                "What's on page 61?$binary",
                "@file:$reference\n\nWhat's on page 61?$binary",
            )) {
                val row = SessionMessage(role = "user", content = JsonPrimitive(text))
                val message = assertIs<ChatMessage.User>(historyToMessages(listOf(row)).single())
                assertEquals("What's on page 61?", message.text)
                assertEquals(1, message.attachments.size)
                assertEquals(name, message.attachments.single().name)
                assertEquals(AttachmentKind.Pdf, message.attachments.single().kind)
            }
        }
    }

    @Test
    fun historySeparatesProjectedReasoningAndCommentaryAfterCacheRoundTrip() {
        val row = HermesJson.decodeFromString<SessionMessage>("""{"role":"assistant","content":"Done.",
            "reasoning":"Summary\n\nUnredacted old commentary.","display_reasoning":"Summary",
            "display_commentary":["Public progress.","Public progress."," "]}""")
        val cached = HermesJson.decodeFromString<SessionMessage>(HermesJson.encodeToString(row))
        val reply = assertIs<ChatMessage.Assistant>(historyToMessages(listOf(cached)).single())
        assertEquals("Done.", reply.text)
        assertEquals("Summary", reply.reasoning)
        assertEquals(listOf("Public progress."), reply.commentary)
    }

    @Test
    fun emptyProjectedReasoningDoesNotRecoverSuppressedLegacyText() {
        val row = HermesJson.decodeFromString<SessionMessage>("""{"role":"assistant","content":"Done.",
            "reasoning":"Suppressed progress.","display_reasoning":"","display_commentary":[]}""")
        val reply = assertIs<ChatMessage.Assistant>(historyToMessages(listOf(row)).single())
        assertEquals("", reply.reasoning)
    }

    @Test
    fun commentaryRepeatedWithOtherLineEndsOrEdgeSpacesShowsOnce() {
        val row = HermesJson.decodeFromString<SessionMessage>("""{"role":"assistant","content":"Done.","display_reasoning":"",
            "display_commentary":["Progress.\r\nDone with it.","Progress.\nDone with it. "]}""")
        assertEquals(listOf("Progress.\r\nDone with it."), assertIs<ChatMessage.Assistant>(historyToMessages(listOf(row)).single()).commentary)
    }

    @Test
    fun adjacentSavedStepsDoNotRepeatTheSameCommentary() {
        val rows = HermesJson.decodeFromString<List<SessionMessage>>("""[
            {"role":"assistant","display_commentary":["Checking.\r\nMore detail."]},
            {"role":"assistant","content":"Done.","display_commentary":["Checking.\nMore detail.","Finishing."]}
        ]""")
        val reply = assertIs<ChatMessage.Assistant>(historyToMessages(rows).single())

        assertEquals(listOf("Checking.\r\nMore detail.", "Finishing."), reply.commentary)
    }

    @Test
    fun aStoredStoppedReplyReadsAsStopped() {
        fun rows(json: String) = HermesJson.decodeFromString<List<SessionMessage>>("[$json]")
        val user = """{"id":1,"role":"user","content":"next"}"""
        // The streamed part on its own, a later step of a reply with tools, and a stop during a tool (a hidden row).
        val alone = historyToMessages(rows("""$user,{"id":2,"role":"assistant","content":"Working","display_metadata":{"interrupted":true}}"""))
        assertEquals(TurnOutcome.Interrupted, assertIs<ChatMessage.Assistant>(alone.last()).outcome)
        assertEquals(2L, assertIs<ChatMessage.Assistant>(alone.last()).reactionRowId)
        val tool = """{"id":2,"role":"assistant","content":"Checking.","tool_calls":[{"id":"c1","function":{"name":"terminal","arguments":"{}"}}]},""" +
            """{"id":3,"role":"tool","tool_call_id":"c1","content":"ok"}"""
        val merged = historyToMessages(rows("""$user,$tool,{"id":4,"role":"assistant","content":"Then","display_metadata":{"interrupted":true}}"""))
        assertEquals(TurnOutcome.Interrupted, assertIs<ChatMessage.Assistant>(merged.last()).outcome)
        val hidden = historyToMessages(
            rows("""$user,$tool,{"id":4,"role":"assistant","content":"","display_kind":"hidden","display_metadata":{"interrupted":true}}"""),
        )
        assertEquals(TurnOutcome.Interrupted, assertIs<ChatMessage.Assistant>(hidden.last()).outcome)
        // A hidden row without the mark changes nothing, and one after a prompt doesn't mark the reply before it.
        val unmarked = historyToMessages(rows("""$user,$tool,{"id":4,"role":"assistant","content":"","display_kind":"hidden"}"""))
        assertEquals(null, assertIs<ChatMessage.Assistant>(unmarked.last()).outcome)
        val afterPrompt = historyToMessages(rows("""{"id":0,"role":"assistant","content":"Hi"},$user,""" +
            """{"id":2,"role":"assistant","content":"","display_kind":"hidden","display_metadata":{"interrupted":true}}"""))
        assertEquals(null, afterPrompt.filterIsInstance<ChatMessage.Assistant>().single().outcome)
        // A reply that wasn't stopped has no outcome.
        val done = historyToMessages(rows("""$user,{"id":2,"role":"assistant","content":"Done."}"""))
        assertEquals(null, assertIs<ChatMessage.Assistant>(done.last()).outcome)
    }

    @Test
    fun historyRetainsACommentaryOnlyAssistantRow() {
        val row = HermesJson.decodeFromString<SessionMessage>("""{"role":"assistant","content":"",
            "reasoning":"Old progress.","display_reasoning":"","display_commentary":["Public progress."]}""")
        val reply = assertIs<ChatMessage.Assistant>(historyToMessages(listOf(row)).single())
        assertEquals("", reply.text)
        assertEquals("", reply.reasoning)
        assertEquals(listOf("Public progress."), reply.commentary)
        val legacy = HermesJson.decodeFromString<SessionMessage>("""{"role":"assistant","reasoning":"Summary"}""")
        assertEquals("Summary", assertIs<ChatMessage.Assistant>(historyToMessages(listOf(legacy)).single()).reasoning)
    }

    @Test
    fun commentaryRepeatedAcrossTheStepsOfAReplyShowsOnce() {
        val rows = listOf(1.0, 2.0).map { at ->
            HermesJson.decodeFromString<SessionMessage>("""{"role":"assistant","content":"","timestamp":$at,
                "display_reasoning":"","display_commentary":["Running the tests."]}""")
        }
        assertEquals(listOf("Running the tests."), assertIs<ChatMessage.Assistant>(historyToMessages(rows).single()).commentary)
    }

    @Test
    fun fallbackLeavesOneBlankLineWhereCommentaryWasTakenOut() {
        val row = HermesJson.decodeFromString<SessionMessage>("""{"role":"assistant","content":"Done.",
            "reasoning":"Plan A\r\n\r\nProgress.\r\n\r\nPlan B","display_commentary":["Progress."]}""")
        assertEquals("Plan A\n\nPlan B", assertIs<ChatMessage.Assistant>(historyToMessages(listOf(row)).single()).reasoning)
    }

    @Test
    fun fallbackKeepsBlankLinesAwayFromTakenOutCommentary() {
        val row = HermesJson.decodeFromString<SessionMessage>("""{"role":"assistant","content":"Done.",
            "reasoning":"Plan\n```\na\n\n\nb\n```\n\nProgress.\n\nNext","display_commentary":["Progress."]}""")
        assertEquals("Plan\n```\na\n\n\nb\n```\n\nNext", assertIs<ChatMessage.Assistant>(historyToMessages(listOf(row)).single()).reasoning)
    }

    @Test
    fun olderHistoryKeepsReasoningAndDoesNotReadRawProviderSidecars() {
        val row = HermesJson.decodeFromString<SessionMessage>("""{"role":"assistant","content":"Done.",
            "reasoning":"Legacy summary.","display_reasoning":null,"display_commentary":null,
            "codex_message_items":[{"type":"message","phase":"commentary","content":[{"text":"Not a display projection."}]}]}""")
        assertEquals("Legacy summary.", assertIs<ChatMessage.Assistant>(historyToMessages(listOf(row)).single()).reasoning)
    }

    @Test
    fun fallbackDoesNotRepeatWholeLineCommentaryButKeepsPartialMatches() {
        val row = HermesJson.decodeFromString<SessionMessage>("""{"role":"assistant","content":"Done.",
            "reasoning":"Summary\r\n\r\nProgress.\r\nStill working.",
            "display_commentary":["Progress.\nStill working.","working."]}""")
        val reply = assertIs<ChatMessage.Assistant>(historyToMessages(listOf(row)).single())
        assertEquals("Summary", reply.reasoning)
        assertEquals(listOf("Progress.\nStill working.", "working."), reply.commentary)
    }

    @Test
    fun legacyReasoningOmitsBothShortAndOverlappingMultilineCommentary() {
        val row = HermesJson.decodeFromString<SessionMessage>("""{"role":"assistant","content":"Done.",
            "reasoning":"Checking.\r\n\r\nChecking.\r\nMore detail.\r\n\r\nSummary.",
            "display_commentary":["Checking.","Checking.\nMore detail."]}""")
        val reply = assertIs<ChatMessage.Assistant>(historyToMessages(listOf(row)).single())

        assertEquals("Summary.", reply.reasoning)
        assertEquals(listOf("Checking.", "Checking.\nMore detail."), reply.commentary)
    }

    @Test
    fun liveInterimRemainsReplyTextAndAlreadyStreamedIsNotRepeated() {
        // Most providers' interim is the step's own text, which a loaded chat shows as reply text too.
        val state = ChatState().reduce(event("message.interim", """{"text":"Public progress.","already_streamed":false}"""))
            .reduce(event("message.interim", """{"text":"Public progress.","already_streamed":true}"""))
        val reply = assertIs<ChatMessage.Assistant>(state.messages.single())
        assertEquals("Public progress.\n\n", reply.text)
        assertEquals("", reply.reasoning)
    }

    @Test
    fun aSilentEndingKeepsPublicProgressInHistory() {
        val row = HermesJson.decodeFromString<SessionMessage>("""{"role":"assistant","content":"NO_REPLY",
            "display_reasoning":"","display_commentary":["Checking the logs."]}""")
        val reply = assertIs<ChatMessage.Assistant>(historyToMessages(listOf(row)).single())
        assertEquals("", reply.text)
        assertEquals(listOf("Checking the logs."), reply.commentary)
    }

    @Test
    fun intentionalSilenceDoesNotBecomeAReasoningOnlyReply() {
        val row = HermesJson.decodeFromString<SessionMessage>("""{"role":"assistant","content":"NO_REPLY",
            "reasoning":"The agent chose silence."}""")
        assertTrue(historyToMessages(listOf(row)).isEmpty())
    }

    private fun event(type: String, payload: String = "{}") =
        GatewayEvent(type, HermesJson.parseToJsonElement(payload), sessionId = "rt", seq = null)

    private fun ChatState.apply(vararg events: GatewayEvent) = events.fold(this) { state, e -> state.reduce(e) }

    @Test
    fun theSessionAuthorityReleasesThePromptItsTurnStartNames() {
        val running = ChatState(
            running = true,
            messages = listOf(
                ChatMessage.User("u1", "write it"),
                ChatMessage.Assistant("a1", "Writing", streaming = true),
                ChatMessage.User("q1", "then test", queued = true, admissionId = "ad1"),
                ChatMessage.User("q2", "then ship", queued = true, admissionId = "ad2"),
            ),
        )
        // Another client's turn: neither of ours goes.
        val foreign = running.apply(
            event("message.complete", """{"text":"Writing done","status":"complete"}"""),
            GatewayEvent("message.start", HermesJson.parseToJsonElement("{}"), sessionId = "rt", seq = null, admissionId = "other"),
        )
        assertEquals(listOf(true, true), foreign.messages.filterIsInstance<ChatMessage.User>().drop(1).map { it.queued })
        assertEquals(listOf("other"), foreign.startedAdmissions)
        // Its start names the second: that one goes, though the first was queued earlier.
        val named = running.apply(
            event("message.complete", """{"text":"Writing done","status":"complete"}"""),
            GatewayEvent("message.start", HermesJson.parseToJsonElement("{}"), sessionId = "rt", seq = null, admissionId = "ad2"),
        )
        assertEquals(listOf(true, false), named.messages.filterIsInstance<ChatMessage.User>().drop(1).map { it.queued })
    }

    @Test
    fun aTurnStartBelowAReplyLeftOpenEndsThatTurn() {
        // A resume said the intro ran (a tool going), and its end was missed: the queued prompt's own start ends it.
        val missed = ChatState(
            running = true,
            todosLive = true,
            usage = SessionUsage(input = 900),
            turnStartUsage = SessionUsage(input = 100),
            messages = listOf(
                // The part a correction closed early, its tool still marked running.
                ChatMessage.Assistant("a-1", "Looking", tools = listOf(ToolActivity("t0", "search", running = true))),
                ChatMessage.User("c1", "shorter please"),
                ChatMessage.Assistant("a0", "Hi, I'm", streaming = true, tools = listOf(ToolActivity("t1", "terminal", running = true))),
                ChatMessage.User("q1", "first question", queued = true, admissionId = "ad1"),
            ),
        ).apply(GatewayEvent("message.start", HermesJson.parseToJsonElement("{}"), sessionId = "rt", seq = null, admissionId = "ad1"))
        val (early, intro) = missed.messages.filterIsInstance<ChatMessage.Assistant>().take(2)
        assertFalse(early.tools.single().running)
        assertFalse(intro.streaming)
        assertFalse(intro.tools.single().running)
        assertFalse(missed.messages.filterIsInstance<ChatMessage.User>().last().queued)
        // The new turn opens its own reply below the prompt and counts its usage from now, with no plan yet.
        assertTrue((missed.messages.last() as ChatMessage.Assistant).streaming)
        assertEquals(5, missed.messages.size)
        assertEquals(SessionUsage(input = 900), missed.turnStartUsage)
        assertFalse(missed.todosLive)
        assertTrue(missed.running)
    }

    @Test
    fun aQueuedPromptWhoseTurnEndedWaitsForNothing() {
        // Its start was missed or read before the "queued" reply; the turn's end names it by its submission.
        val ended = ChatState(
            running = true,
            messages = listOf(
                ChatMessage.User("q1", "then test", queued = true, submissionId = "s1"),
                ChatMessage.Assistant("a1", "Tested", streaming = true),
            ),
        ).apply(
            event("message.complete", """{"text":"Tested","status":"complete","persisted_turn":{"user_row_id":7,"submission_id":"s1"}}"""),
        )
        val prompt = ended.messages.first() as ChatMessage.User
        assertFalse(prompt.queued)
        assertEquals(7L, prompt.rowId)
    }

    @Test
    fun theNextTurnReleasesTheOldestQueuedPrompt() {
        val running = ChatState(
            running = true,
            messages = listOf(
                ChatMessage.User("u1", "write it"),
                ChatMessage.Assistant("a1", "Writing", streaming = true),
                ChatMessage.User("q1", "then test", queued = true),
                ChatMessage.User("q2", "then ship", queued = true),
            ),
        )
        // A start while the reply streams belongs to that turn; the queue keeps waiting.
        val still = running.apply(event("message.start"))
        assertEquals(listOf(true, true), still.messages.filterIsInstance<ChatMessage.User>().drop(1).map { it.queued })

        val next = still.apply(event("message.complete", """{"text":"Written","status":"complete"}"""), event("message.start"))
        assertEquals(listOf(false, true), next.messages.filterIsInstance<ChatMessage.User>().drop(1).map { it.queued })
        assertTrue(assertIs<ChatMessage.Assistant>(next.messages.last()).streaming)
    }

    @Test
    fun aReplyIsDatedWhenItsTurnEnds() {
        val streaming = ChatState(messages = listOf(ChatMessage.User("u", "hi", timestamp = 100.0)))
            .reduce(event("message.start"), now = 101.0)
            .reduce(event("message.delta", """{"text":"Hello"}"""), now = 102.0)
        // No time while it streams: it isn't finished yet.
        assertEquals(null, assertIs<ChatMessage.Assistant>(streaming.messages.last()).timestamp)

        val done = streaming.reduce(event("message.complete", """{"text":"Hello","status":"complete"}"""), now = 105.0)
        assertEquals(105.0, assertIs<ChatMessage.Assistant>(done.messages.last()).timestamp)
        assertEquals(100.0, assertIs<ChatMessage.User>(done.messages.first()).timestamp)
    }

    @Test
    fun streamedTurnBuildsOneReplyWithTools() {
        val state = ChatState(messages = listOf(ChatMessage.User("u", "list files"))).apply(
            event("message.start"),
            event("reasoning.delta", """{"text":"Let me look."}"""),
            event("tool.start", """{"tool_id":"t1","name":"terminal","context":"ls -la"}"""),
            event("status.update", """{"kind":"status","text":"running ls"}"""),
            event("tool.complete", """{"tool_id":"t1","name":"terminal","summary":"3 files","duration_s":0.4}"""),
            event("message.delta", """{"text":"There are "}"""),
            event("message.delta", """{"text":"3 files."}"""),
        )
        assertTrue(state.running)
        assertEquals("running ls", state.status)

        val done = state.reduce(event("message.complete", """{"text":"There are 3 files.","status":"complete"}"""))

        val reply = assertIs<ChatMessage.Assistant>(done.messages.last())
        assertEquals("There are 3 files.", reply.text)
        assertEquals("Let me look.", reply.reasoning)
        assertEquals(ToolActivity("t1", "terminal", "ls -la", running = false, summary = "3 files", durationSeconds = 0.4, completed = true), reply.tools.single())
        assertFalse(reply.streaming)
        assertFalse(done.running)
        assertEquals(null, done.status)
    }

    @Test
    fun interruptionDoesNotMarkAnUnfinishedCallCompleted() {
        val state = ChatState()
            .reduce(event("tool.start", """{"tool_id":"running","name":"terminal"}"""), now = 101.0)
            .reduce(event("message.complete", """{"status":"interrupted"}"""), now = 102.0)
        val tool = assertIs<ChatMessage.Assistant>(state.messages.single()).tools.single()
        assertEquals(101.0, tool.startedAt)
        assertFalse(tool.running)
        assertFalse(tool.completed)
    }

    @Test
    fun storedCallsNeedAResultForCompletionAndHaveNoPerCallStartTime() {
        val row = HermesJson.decodeFromString<SessionMessage>("""{"role":"assistant","timestamp":105,"tool_calls":[
            {"id":"finished","type":"function","function":{"name":"terminal","arguments":"{}"}},
            {"id":"missing","type":"function","function":{"name":"read_file","arguments":"{}"}}]}""")
        val result = HermesJson.decodeFromString<SessionMessage>(
            """{"role":"tool","tool_call_id":"finished","content":""}""",
        )
        val tools = assertIs<ChatMessage.Assistant>(historyToMessages(listOf(row, result)).single()).tools
        assertEquals(listOf(true, false), tools.map { it.completed })
        assertEquals(listOf(null, null), tools.map { it.startedAt })
    }

    @Test
    fun spinnerFramesStayOutOfTheReasoningButProviderWaitsShow() {
        val state = ChatState().apply(
            event("message.start"),
            event("thinking.delta", """{"text":"(>∀<☆)☆ musing..."}"""),
            event("reasoning.delta", """{"text":"Real thought."}"""),
            event("thinking.delta", """{"text":"⏳ still waiting on the provider (45s)"}"""),
        )
        assertEquals("Real thought.", assertIs<ChatMessage.Assistant>(state.messages.single()).reasoning)
        assertEquals("⏳ still waiting on the provider (45s)", state.status)
        assertEquals("(>∀<☆)☆ musing...", state.thinkingFrame)

        val done = state.reduce(event("message.complete", """{"text":"ok","status":"complete"}"""))
        assertEquals(null, done.thinkingFrame)
    }

    @Test
    fun aPromptQueuedMidTurnDoesNotSplitTheReply() {
        val streaming = ChatState().apply(event("message.start"), event("message.delta", """{"text":"Working"}"""))
        val queued = streaming.copy(messages = streaming.messages + ChatMessage.User("q", "also this", queued = true))

        val state = queued.apply(event("message.delta", """{"text":" on it"}"""), event("message.complete", """{"status":"complete"}"""))

        assertEquals(2, state.messages.size)
        assertEquals("Working on it", (state.messages[0] as ChatMessage.Assistant).text)
        assertIs<ChatMessage.User>(state.messages[1])
    }

    @Test
    fun nonStreamingProviderTakesTheFinalText() {
        val state = ChatState().apply(event("message.start"), event("message.complete", """{"text":"Hi!","status":"complete"}"""))
        assertEquals("Hi!", (state.messages.single() as ChatMessage.Assistant).text)
    }

    @Test
    fun emptyInterruptedTurnLeavesNoBubbleButErrorsDo() {
        val interrupted = ChatState().apply(event("message.start"), event("message.complete", """{"status":"interrupted"}"""))
        assertTrue(interrupted.messages.isEmpty())

        val failed = ChatState().apply(event("message.start"), event("message.complete", """{"status":"error","error":"Rate limited"}"""))
        val reply = assertIs<ChatMessage.Assistant>(failed.messages.single())
        assertEquals(TurnOutcome.Error, reply.outcome)
        assertEquals("Rate limited", reply.error)
    }

    @Test
    fun keysStayUniqueAcrossRemovedReplies() {
        val state = ChatState().apply(
            event("message.start"), event("message.complete", """{"status":"interrupted"}"""),
            event("message.start"), event("message.delta", """{"text":"a"}"""), event("message.complete"),
            event("message.start"), event("message.delta", """{"text":"b"}"""), event("message.complete"),
        )
        assertEquals(state.messages.size, state.messages.map { it.key }.toSet().size)
    }

    @Test
    fun titleAndModelFollowSessionEvents() {
        val state = ChatState().apply(
            event("session.title", """{"session_id":"stored","title":"Fix the build"}"""),
            event("session.info", """{"model":"claude-x","title":""}"""),
        )
        assertEquals("Fix the build", state.title)
        assertEquals("claude-x", state.model)
    }

    @Test
    fun afterACorrectionTheFinalTextDoesNotRepeatWhatWasShown() {
        val shown = ChatMessage.Assistant("a", text = "Hello there", tools = listOf(ToolActivity("t1", "terminal", running = true)))
        val state = ChatState(
            messages = listOf(ChatMessage.User("u", "greet"), shown, ChatMessage.User("c", "in French")),
            running = true,
            correctedReplyKey = "a",
        ).apply(
            event("tool.complete", """{"tool_id":"t1","summary":"ok"}"""),
            // A non-streaming provider: only the final text, which covers the whole turn.
            event("message.complete", """{"text":"Hello there Bonjour","status":"complete"}"""),
        )
        assertEquals(listOf("greet", "Hello there", "in French", "Bonjour"), state.messages.map {
            when (it) {
                is ChatMessage.User -> it.text
                is ChatMessage.Assistant -> it.text
                is ChatMessage.Command -> it.output
                is ChatMessage.Notice -> it.text
                is ChatMessage.Event -> it.event.toString()
            }
        })
        assertEquals("ok", assertIs<ChatMessage.Assistant>(state.messages[1]).tools.single().summary)
        assertEquals(null, state.correctedReplyKey)
    }
}
