package dev.hermeskotlin.core.chat

import dev.hermeskotlin.core.network.HermesJson
import dev.hermeskotlin.core.rpc.GatewayEvent
import dev.hermeskotlin.core.sessions.SessionMessage
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SubagentsTest {

    private fun event(type: String, payload: String = "{}") =
        GatewayEvent(type, HermesJson.parseToJsonElement(payload), sessionId = "rt", seq = null)

    private val twoTasks = """{"tool_id":"d1","name":"delegate_task","args":{"tasks":[{"goal":"Read the docs"},{"goal":"Write tests"}]}}"""

    private val delegating = ChatState(running = true).reduce(event("tool.start", twoTasks))

    private fun ChatState.call() = messages.filterIsInstance<ChatMessage.Assistant>().single().tools.single { it.name == "delegate_task" }

    private fun ChatState.rows() = subagentRows(call(), subagents)

    @Test
    fun backgroundDispatchKeepsTranscriptIdsEvenWhenOneTaskWasRefused() {
        val result = HermesJson.parseToJsonElement(
            """{"status":"dispatched","goals":["Refused","Read","Write"],"subagent_ids":[null,"child-b"],"refused":[{"task_index":0,"status":"error","error":"No available backend"}]}""",
        )
        val tasks = delegatedTasks(null, result)
        val rows = subagentRows(ToolActivity("delegate", "delegate_task", running = false, tasks = tasks), emptyList())
        assertEquals(listOf(null, null, "child-b"), rows.map { it.transcriptId })
        assertTrue(rows.all { it.subagentId == null })
        assertTrue(rows.first().refused)
        assertEquals(SubagentStatus.Failed, rows.first().status)
        assertEquals("No available backend", rows.first().summary)
        assertEquals(2, rows.count { !it.refused })
    }

    @Test
    fun onlyTheRequestedChildIsAcceptedAndProjectedToolRowsAreShown() {
        val wire = HermesJson.parseToJsonElement(
            """{"session_id":"parent","subagent_id":"child","available":true,"running":false,"reset":true,"next_cursor":"opaque","rows":[
                {"row_kind":"message","role":"user","text":"Read the docs","row_id":1},
                {"row_kind":"message","role":"tool","name":"terminal","args":{"command":"ls"},"tool_call_id":"call-a"},
                {"row_kind":"message","role":"assistant","text":"Done","display_commentary":["I found the file."]},
                {"row_kind":"compaction","role":"system","text":"Internal summary"}]}""",
        ) as JsonObject
        assertNull(decodeSubagentTranscript(wire, "parent", "other"))
        val page = requireNotNull(decodeSubagentTranscript(wire, "parent", "child"))
        assertEquals("opaque", page.nextCursor)
        val messages = subagentTranscriptMessages(page.rows)
        assertEquals("Read the docs", (messages[0] as ChatMessage.User).text)
        val reply = messages[1] as ChatMessage.Assistant
        assertEquals("Done", reply.text)
        assertEquals(listOf("I found the file."), reply.commentary)
        assertEquals("", reply.reasoning)
        assertEquals("terminal", reply.tools.single().name)
        assertEquals(2, messages.size)
    }

    @Test
    fun projectedResultsKeepDistinctOccurrencesAcrossPages() {
        fun decode(rows: String): SubagentTranscriptPage {
            val payload = HermesJson.parseToJsonElement(
                """{"session_id":"parent","subagent_id":"child","available":true,"rows":$rows}""",
            ) as JsonObject
            return requireNotNull(decodeSubagentTranscript(payload, "parent", "child"))
        }
        val first = decode(
            """[{"role":"tool","name":"write_file","tool_call_id":"repeat","args":{"path":"a"},"content":"first write"}]""",
        )
        val second = decode(
            """[{"role":"tool","name":"write_file","tool_call_id":"repeat","truncated":true,"text":"second write"}]""",
        )
        val tools = subagentTranscriptMessages(first.rows + second.rows).filterIsInstance<ChatMessage.Assistant>().single().tools
        assertEquals(2, tools.map { it.id }.distinct().size)
        assertEquals(listOf("first write", "second write"), tools.map { it.output })
        assertEquals("a", tools.first().input)
    }

    @Test
    fun transcriptPollingRecoversWithTheLastCursorAndMergesReplayedRows() = runTest {
        val first = SessionMessage(id = 10, role = "assistant", content = JsonPrimitive("First"))
        val updated = first.copy(content = JsonPrimitive("Updated"))
        val second = SessionMessage(id = 11, role = "assistant", content = JsonPrimitive("Second"))
        val tool = SessionMessage(role = "tool", toolName = "read_file", content = JsonPrimitive("Result"))
        fun page(cursor: String?, running: Boolean, vararg rows: SessionMessage) =
            SubagentTranscriptPage(rows.toList(), cursor, reset = false, available = true, running = running, hasRows = rows.isNotEmpty())
        val reads = listOf(
            page("first", true, first, tool),
            SubagentTranscriptRead.Retryable,
            page(null, true, first, tool),
            page("first", true, updated),
            page("last", false, second),
            page("last", false, second),
        ).iterator()
        val cursors = mutableListOf<String?>()
        var rows = emptyList<SessionMessage>()
        pollSubagentTranscript(
            load = { cursor ->
                cursors += cursor
                reads.next()
            },
            isChildLive = { true },
        ) { available, current ->
            assertTrue(available)
            rows = current
        }

        assertEquals(listOf(null, "first", "first", "first", "first", "last"), cursors)
        assertEquals(listOf(updated, tool, second), rows)
    }

    @Test
    fun pollingRetriesAnInitialTransientFailureButStopsOnUnsupported() = runTest {
        var attempts = 0
        var result: Boolean? = null
        pollSubagentTranscript(
            load = { if (++attempts == 1) SubagentTranscriptRead.Retryable else SubagentTranscriptRead.Unsupported },
            isChildLive = { true },
        ) { available, _ -> result = available }

        assertEquals(2, attempts)
        assertEquals(false, result)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun transcriptPollingPausesWhileIdleAndResumesImmediatelyOnReturn() = runTest {
        val idle = MutableStateFlow(false)
        val first = SessionMessage(id = 1, role = "assistant", content = JsonPrimitive("Step 1"))
        val second = SessionMessage(id = 2, role = "assistant", content = JsonPrimitive("Step 2"))
        var loads = 0
        val cursors = mutableListOf<String?>()
        var latestRows = emptyList<SessionMessage>()
        val job = launch {
            pollSubagentTranscript(
                load = { cursor ->
                    cursors += cursor
                    when (++loads) {
                        1 -> SubagentTranscriptPage(listOf(first), "c1", reset = false, available = true, running = true, hasRows = true)
                        2 -> SubagentTranscriptPage(emptyList(), "c1", reset = false, available = true, running = true, hasRows = false)
                        3 -> SubagentTranscriptPage(listOf(second), "c2", reset = false, available = true, running = false, hasRows = true)
                        else -> SubagentTranscriptPage(emptyList(), "c2", reset = false, available = true, running = false, hasRows = false)
                    }
                },
                isChildLive = { true },
                idle = idle,
            ) { _, rows -> latestRows = rows }
        }

        // First load advances to c1, second stalls on c1 and enters the 2 s wait.
        runCurrent()
        assertEquals(2, loads)
        assertEquals(listOf(first), latestRows)

        // Going idle pauses the 2 s poll completely while keeping cursor and rows intact.
        idle.value = true
        advanceTimeBy(60_000)
        runCurrent()
        assertEquals(2, loads)

        // Leaving idle polls immediately with cursor c1, advances to c2, and finishes cleanly.
        idle.value = false
        runCurrent()
        assertEquals(4, loads)
        assertEquals(listOf(null, "c1", "c1", "c2"), cursors)
        assertEquals(listOf(first, second), latestRows)
        assertTrue(job.isCompleted)
    }

    @Test
    fun aDelegationListsItsTasksBeforeAnySubagentStarts() {
        val rows = delegating.rows()
        assertEquals(listOf("Read the docs", "Write tests"), rows.map { it.goal })
        assertTrue(rows.all { it.status == SubagentStatus.Running })
    }

    @Test
    fun liveEventsFillInEachTask() {
        val state = delegating
            .reduce(event("subagent.start", """{"subagent_id":"s1","goal":"Write tests","task_index":1,"model":"m"}"""))
            .reduce(event("subagent.tool", """{"subagent_id":"s1","goal":"Write tests","tool_name":"terminal","tool_preview":"gradle test"}"""))
            .reduce(event("subagent.complete", """{"subagent_id":"s1","goal":"Write tests","status":"completed","summary":"All green.","duration_seconds":12.5}"""))
        val row = state.rows()[1]
        assertEquals("s1", row.key)
        assertEquals(SubagentStatus.Done, row.status)
        assertEquals(listOf("terminal: gradle test"), row.activity)
        assertEquals("All green.", row.summary)
        assertEquals("m", row.model)
        assertNull(row.subagentId) // finished, nothing to stop
        assertEquals(SubagentStatus.Running, state.rows()[0].status)
    }

    @Test
    fun thinkingIsTheLiveGlanceNotTheLog() {
        val thinking = delegating
            .reduce(event("subagent.start", """{"subagent_id":"s1","goal":"Read the docs"}"""))
            .reduce(event("subagent.thinking", """{"subagent_id":"s1","text":"(o_o) pondering..."}"""))
            .reduce(event("subagent.progress", """{"subagent_id":"s1","text":"[set 1] terminal"}"""))
        assertEquals("(o_o) pondering...", thinking.rows()[0].thinking)
        assertTrue(thinking.rows()[0].activity.isEmpty())
        val tooling = thinking.reduce(event("subagent.tool", """{"subagent_id":"s1","tool_name":"terminal","tool_preview":"ls"}"""))
        assertNull(tooling.rows()[0].thinking)
        assertEquals(listOf("terminal: ls"), tooling.rows()[0].activity)
    }

    @Test
    fun aRunningSubagentCanBeStopped() {
        val state = delegating.reduce(event("subagent.start", """{"subagent_id":"s1","goal":"Read the docs"}"""))
        assertEquals("s1", state.rows()[0].subagentId)
    }

    @Test
    fun aSubagentsOwnChildrenNestUnderIt() {
        val state = delegating
            .reduce(event("subagent.start", """{"subagent_id":"s1","goal":"Read the docs"}"""))
            .reduce(event("subagent.start", """{"subagent_id":"s2","parent_id":"s1","goal":"Skim chapter 2","depth":1}"""))
        val row = state.rows()[0]
        assertEquals(listOf("Skim chapter 2"), row.children.map { it.goal })
        assertEquals(2, state.rows().size)
    }

    @Test
    fun theActiveRosterNestsChildrenAndLeavesOutWhatTheGatewayNoLongerLists() {
        fun snapshot(json: String) = HermesJson.parseToJsonElement(json) as JsonObject
        val state = delegating
            .reduce(event("subagent.start", """{"subagent_id":"s1","goal":"Read the docs"}"""))
            .reduce(event("subagent.start", """{"subagent_id":"s2","parent_id":"s1","goal":"Skim chapter 2","depth":1}"""))
            .reduce(event("subagent.start", """{"subagent_id":"s3","goal":"Write tests"}"""))
        // s3's end was missed, but the roster no longer lists it.
        val rows = state.activeSubagentRows(listOf(
            snapshot("""{"subagent_id":"s1","goal":"Read the docs","status":"running"}"""),
            snapshot("""{"subagent_id":"s2","parent_id":"s1","depth":1,"goal":"Skim chapter 2","status":"running"}"""),
        ))
        assertEquals(listOf("s1"), rows.map { it.key })
        assertEquals(listOf("s2"), rows.single().children.map { it.key })

        // A child whose parent has ended still shows, on its own.
        val orphan = state.activeSubagentRows(listOf(snapshot("""{"subagent_id":"s2","parent_id":"s1","depth":1,"status":"running"}""")))
        assertEquals(listOf("Skim chapter 2"), orphan.map { it.goal })

        // Parents that name each other have no top; both are still listed.
        val loop = ChatState().activeSubagentRows(listOf(
            snapshot("""{"subagent_id":"a","parent_id":"b","status":"running"}"""),
            snapshot("""{"subagent_id":"b","parent_id":"a","status":"running"}"""),
        ))
        assertEquals(listOf("a", "b"), loop.map { it.key })

        // With no roster, the events decide.
        val ended = state.reduce(event("subagent.complete", """{"subagent_id":"s3","status":"completed"}"""))
        assertEquals(listOf("s1"), ended.activeSubagentRows(null).map { it.key })
    }

    @Test
    fun anUnknownEndIsAFailureNotAForeverSpinner() {
        val state = delegating.reduce(event("subagent.complete", """{"subagent_id":"s1","goal":"Read the docs","status":"weird"}"""))
        assertEquals(SubagentStatus.Failed, state.rows()[0].status)
    }

    @Test
    fun theResultSettlesTasksNoSubagentReported() {
        val state = delegating.reduce(
            event(
                "tool.complete",
                """{"tool_id":"d1","name":"delegate_task","result":{"results":[
                    {"task_index":0,"status":"completed","summary":"Done reading."},
                    {"task_index":1,"status":"timeout","summary":"Timed out"}]}}""",
            ),
        )
        val rows = state.rows()
        assertEquals(listOf(SubagentStatus.Done, SubagentStatus.Failed), rows.map { it.status })
        assertEquals("Done reading.", rows[0].summary)
    }

    @Test
    fun aBackgroundDelegationIsNotShownAsRunning() {
        val state = delegating.reduce(
            event("tool.complete", """{"tool_id":"d1","name":"delegate_task","result":{"status":"dispatched","goals":["Read the docs","Write tests"]}}"""),
        )
        assertTrue(state.rows().all { it.status == SubagentStatus.Unwatched })
    }

    @Test
    fun aStoredDelegationReadsItsArgumentsAndResult() {
        val args = """{"goal":"Find the bug"}"""
        val result = """{"results":[{"task_index":0,"status":"failed","summary":null,"error":"No access"}]}"""
        val rows = listOf(
            SessionMessage(id = 1, role = "assistant", content = JsonPrimitive(""), toolCalls = buildJsonArray {
                add(buildJsonObject {
                    put("id", "c1")
                    put("function", buildJsonObject { put("name", "delegate_task"); put("arguments", args) })
                })
            }),
            SessionMessage(id = 2, role = "tool", content = JsonPrimitive(result), toolCallId = "c1"),
        )
        val call = (historyToMessages(rows).single() as ChatMessage.Assistant).tools.single()
        val shown = subagentRows(call, emptyList()).single()
        assertEquals("Find the bug", shown.goal)
        assertEquals(SubagentStatus.Failed, shown.status)
        assertEquals("No access", shown.summary)
    }

    @Test
    fun aBackgroundReportSettlesItsCardAndShowsAsALine() {
        val args = """{"tasks":[{"goal":"Run date"},{"goal":"List files"}]}"""
        val dispatched = """{"status":"dispatched","mode":"background","count":2,"delegation_id":"deleg_ab12","goals":["Run date","List files"]}"""
        val report = listOf(
            "[ASYNC DELEGATION BATCH COMPLETE — deleg_ab12]",
            "A background fan-out unit finished.",
            "",
            "Role: leaf   Model: m   Total duration: 9.1s",
            "",
            "--- ✓ TASK 1/2: Run date  (status=completed, api_calls=2, 7.0s) ---",
            "Sat Oct  3 11:26:48 UTC 2026",
            "Full live transcript (complete tool/assistant trace): /opt/data/task-0.log",
            "",
            "--- ✗ TASK 2/2: List files  (status=timeout, 9.1s) ---",
            "(no summary — status=timeout)",
        ).joinToString("\n")
        val rows = listOf(
            SessionMessage(id = 1, role = "user", content = JsonPrimitive("Delegate two things")),
            SessionMessage(id = 2, role = "assistant", content = JsonPrimitive(""), toolCalls = buildJsonArray {
                add(buildJsonObject {
                    put("id", "c1")
                    put("function", buildJsonObject { put("name", "delegate_task"); put("arguments", args) })
                })
            }),
            SessionMessage(id = 3, role = "tool", content = JsonPrimitive(dispatched), toolCallId = "c1"),
            SessionMessage(id = 4, role = "assistant", content = JsonPrimitive("Both are running.")),
            SessionMessage(id = 5, role = "user", content = JsonPrimitive(report)),
        )
        val messages = historyToMessages(rows)
        val call = messages.filterIsInstance<ChatMessage.Assistant>().first().tools.single()
        val shown = subagentRows(call, emptyList())
        assertEquals(listOf(SubagentStatus.Done, SubagentStatus.Failed), shown.map { it.status })
        assertEquals("Sat Oct  3 11:26:48 UTC 2026", shown[0].summary)
        assertNull(shown[1].summary) // "(no summary — status=timeout)" only repeats the status
        val line = messages.last() as ChatMessage.Notice
        assertEquals("2 background tasks finished, 1 failed", line.text)
        assertTrue(line.stored)
        assertTrue(messages.none { it is ChatMessage.User && it.text.startsWith("[ASYNC") })
    }

    @Test
    fun aSnapshotListedBeforeTheTranscriptStillFindsItsTask() {
        val listed = ChatState().withSubagentSnapshots(
            listOf(HermesJson.parseToJsonElement("""{"subagent_id":"s9","goal":"Write tests","status":"running","last_tool":"terminal"}""") as JsonObject),
        )
        val state = listed.copy(messages = delegating.messages)
        val row = state.rows()[1]
        assertEquals("s9", row.key)
        assertEquals(listOf("terminal"), row.activity)
    }

    @Test
    fun aSecondDelegationDoesNotClaimTheFirstOnesSubagents() {
        val first = delegating
            .reduce(event("subagent.start", """{"subagent_id":"s1","goal":"Read the docs"}"""))
            .reduce(event("tool.complete", """{"tool_id":"d1","name":"delegate_task","result":{"results":[{"task_index":0,"status":"completed"},{"task_index":1,"status":"completed"}]}}"""))
            .reduce(event("tool.start", """{"tool_id":"d2","name":"delegate_task","args":{"goal":"Another job"}}"""))
            .reduce(event("subagent.start", """{"subagent_id":"s2","goal":"Another job"}"""))
        val second = first.messages.filterIsInstance<ChatMessage.Assistant>().single().tools.single { it.id == "d2" }
        assertEquals(listOf("s2"), subagentRows(second, first.subagents).map { it.key })
    }
}
