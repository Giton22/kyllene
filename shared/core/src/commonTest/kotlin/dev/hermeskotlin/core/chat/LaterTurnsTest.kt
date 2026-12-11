package dev.hermeskotlin.core.chat

import dev.hermeskotlin.core.rpc.FakeGateway
import dev.hermeskotlin.core.rpc.FakeTransport
import dev.hermeskotlin.core.rpc.event
import dev.hermeskotlin.core.rpc.json
import dev.hermeskotlin.core.sessions.SessionMessage
import dev.hermeskotlin.core.sessions.SessionsApi
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * A chat's replies ([ChatSession.laterTurns]) on the real [ChatSession] over a fake gateway, with fixture
 * frames shaped as the Hermes gateway publishes them (a turn it starts itself names a `display_kind` on its
 * `message.start`; a cron result is written into a local chat as an `internal_notification` note whose
 * `display_metadata.completion_note` names `cron`, its turn ending without a word). No request, job or tool identity
 * links anything: the acknowledgement and the later result share nothing. Each is told by its own identity, the
 * turn's admission or the note's stored row.
 */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class LaterTurnsTest {

    private class Rig(val chat: ChatSession, val gw: FakeGateway, val told: MutableList<ChatSession.LaterTurn>) {
        val socket: FakeTransport get() = gw.socket
    }

    private val lenient = Json { ignoreUnknownKeys = true }

    private var history = """{"session_id":"stored-1","messages":[]}"""

    /** What the gateway answers `session.events.since` with; null: it has no replay. */
    private var replay: String? = null

    private suspend fun TestScope.rig(canonical: Boolean): Rig {
        val gw = FakeGateway(backgroundScope, reconnects = true).apply {
            ready = {
                if (canonical) """{"jsonrpc":"2.0","method":"event","params":{"type":"gateway.ready","payload":{"session_authority":true}}}"""
                else FakeGateway.QUIET_READY
            }
            answer = { call ->
                when (call.method) {
                    "session.resume" -> """{"session_id":"rt1","running":false,"execution_generation":1}"""
                    "prompt.submit" -> if (canonical) """{"admission_id":"own","status":"queued","authority_epoch":1}""" else """{"status":"streaming"}"""
                    "session.events.since" -> replay ?: "{}"
                    else -> "{}"
                }
            }
            http = { json(history) }
            start(awaitConnected = true)
        }
        val chat = ChatSession(FakeGateway.URL, "stored-1", "Chat", gw.connection, SessionsApi(gw.client), backgroundScope)
        chat.start()
        chat.state.first { it.runtimeSessionId == "rt1" && it.historyLoaded }
        val told = mutableListOf<ChatSession.LaterTurn>()
        backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) { chat.laterTurns.collect { told += it } }
        return Rig(chat, gw, told)
    }

    private fun stamped(type: String, admission: String, generation: Long, payload: String) =
        """{"jsonrpc":"2.0","method":"event","params":{"type":"$type","session_id":"rt1","admission_id":"$admission",""" +
            """"authority_epoch":1,"execution_generation":$generation,"payload":$payload}}"""

    /** The request and its acknowledgement: this device's own turn, told as its own. */
    private suspend fun Rig.ownCanonicalTurn() {
        assertTrue(chat.send("Remind me in 15 minutes"))
        socket.push(stamped("message.start", "own", 2, "{}"))
        socket.push(stamped("message.complete", "own", 2, """{"admission_id":"own","text":"Set.","status":"complete"}"""))
        chat.state.first { !it.running && it.messages.any { m -> m is ChatMessage.Assistant && m.text.contains("Set.") } }
    }

    private fun Rig.gatewayTurn(admission: String, generation: Long, text: String, status: String = "complete") {
        socket.push(stamped("message.start", admission, generation, """{"display_kind":"process_complete","display_text":"Process finished","text":"(internal)"}"""))
        socket.push(stamped("message.complete", admission, generation, """{"admission_id":"$admission","text":"$text","status":"$status"}"""))
    }

    private suspend fun TestScope.settled(r: Rig) {
        repeat(3) {
            r.chat.state.first { !it.running }
            runCurrent()
            testScheduler.advanceUntilIdle()
        }
    }

    private fun cronNote(id: Long, body: String, producer: String = "cron", category: String? = null): String {
        val text = "Cronjob Response: reminder\n(job_id: 0a1b2c3d4e5f)\n-------------\n\n$body"
        val metadata = buildString {
            append("""{"completion_note":[${JsonPrimitive("""["$producer","local:chat","u$id"]""")}]""")
            category?.let { append(""","notification_category":"$it"""") }
            append("}")
        }
        return """{"id":$id,"role":"user","content":${JsonPrimitive(text)},"display_kind":"internal_notification","display_metadata":$metadata}"""
    }

    private fun rows(vararg row: String) = """{"session_id":"stored-1","messages":[${row.joinToString(",")}]}"""
    private val prompt6 = """{"id":6,"role":"user","content":"Remind me in 15 minutes"}"""
    private val ack7 = """{"id":7,"role":"assistant","content":"Set."}"""

    @Test
    fun twoSessionsOnTheSameConnectionShareALegacyVoiceTurnKey() = runTest(timeout = 10.seconds) {
        assertSharedVoiceTurnKey(rig(canonical = false), event("message.start", "rt1"))
    }

    @Test
    fun twoSessionsOnTheSameConnectionShareAnAuthorityVoiceTurnKey() = runTest(timeout = 10.seconds) {
        assertSharedVoiceTurnKey(rig(canonical = true), stamped("message.start", "own", 2, "{}"))
    }

    private suspend fun TestScope.assertSharedVoiceTurnKey(r: Rig, start: String) {
        val watch = ChatSession(FakeGateway.URL, "stored-1", "Chat", r.gw.connection, SessionsApi(r.gw.client), backgroundScope)
        watch.start()
        watch.state.first { it.runtimeSessionId == "rt1" && it.historyLoaded }

        r.socket.push(start)
        val phoneTurn = assertNotNull(r.chat.state.first { it.running }.voiceTurn)
        val watchTurn = assertNotNull(watch.state.first { it.running }.voiceTurn)
        assertEquals(phoneTurn, watchTurn)
    }

    @Test
    fun theAcknowledgementIsToldAsOwnAndALaterTurnTheGatewayStartsTellsItsFinalByItsAdmission() = runTest(timeout = 10.seconds) {
        val r = rig(canonical = true)
        r.ownCanonicalTurn()
        settled(r)
        assertEquals(listOf<ChatSession.LaterTurn>(ChatSession.LaterTurn.Final("admission:own", "Set.", own = true)), r.told)
        r.gatewayTurn("bg1", 4, "15 minutes have passed.")
        settled(r)
        assertEquals(ChatSession.LaterTurn.Final("admission:bg1", "15 minutes have passed."), r.told.last())
        // Only its end again (a frame sent twice): no start seen for it, nothing more.
        r.socket.push(stamped("message.complete", "bg1", 4, """{"admission_id":"bg1","text":"15 minutes have passed.","status":"complete"}"""))
        settled(r)
        assertEquals(2, r.told.size)
        // Another, distinct, later final: told as well, whichever request or work it came of.
        r.gatewayTurn("bg2", 5, "The build finished.")
        settled(r)
        assertEquals("admission:bg2", (r.told.last() as ChatSession.LaterTurn.Final).identity)
    }

    @Test
    fun aFailedOrWordlessGatewayTurnTellsNoFinal() = runTest(timeout = 10.seconds) {
        val r = rig(canonical = true)
        r.gatewayTurn("bg1", 4, "Partial output", status = "error")
        settled(r)
        // One that ends without a word is no result either, nor anyone's input.
        r.gatewayTurn("bg2", 5, "")
        settled(r)
        assertTrue(r.told.isEmpty(), "told: ${r.told}")
    }

    @Test
    fun aTurnAcrossAHoleInTheEventsThatTheGatewayCantFillTellsNothing() = runTest(timeout = 10.seconds) {
        val r = rig(canonical = false)
        r.socket.push(event("message.start", "rt1", """{"display_kind":"process_complete","display_text":"done","text":"x"}""", seq = 5))
        r.chat.state.first { it.running }
        // Frame 6 never came, and the gateway has no replay of it: what ends now may be another turn's.
        r.socket.push(event("message.complete", "rt1", """{"text":"After the hole.","status":"complete"}""", seq = 7))
        settled(r)
        assertTrue(r.told.isEmpty(), "told: ${r.told}")
    }

    @Test
    fun anotherDevicesPromptIsAnotherInputNotAFinal() = runTest(timeout = 10.seconds) {
        val r = rig(canonical = true)
        r.socket.push(stamped("message.start", "other", 3, "{}"))
        r.socket.push(stamped("message.complete", "other", 3, """{"admission_id":"other","text":"Someone else's answer.","status":"complete"}"""))
        settled(r)
        assertEquals(listOf<ChatSession.LaterTurn>(ChatSession.LaterTurn.OtherInput), r.told)
    }

    @Test
    fun aSpokenAnswerMakesTheForeignAdmissionItsOwn() = runTest(timeout = 10.seconds) {
        val r = rig(canonical = true)
        r.socket.push(stamped("message.start", "other", 3, "{}"))
        r.socket.push(stamped("clarify.request", "other", 3, """{"prompt_id":"q1","execution_generation":3,"question":"Which room?"}"""))
        val request = r.chat.state.first { it.inputRequests.isNotEmpty() }.inputRequests.single() as InputRequest.Clarify
        assertTrue(r.chat.answer(request, InputAnswers.clarify(request, listOf(listOf("Kitchen"))), spoken = true))
        r.socket.push(stamped("message.complete", "other", 3, """{"text":"Kitchen it is.","status":"complete"}"""))
        settled(r)
        assertEquals(listOf<ChatSession.LaterTurn>(ChatSession.LaterTurn.Final("admission:other", "Kitchen it is.", own = true)), r.told)
    }

    @Test
    fun aForeignTurnCanFinishWhileTheSpokenAnswerRpcIsPending() = runTest(timeout = 10.seconds) {
        val r = rig(canonical = true)
        val canned = r.gw.answer
        r.gw.answer = { if (it.method == "clarify.respond") null else canned(it) }
        r.socket.push(stamped("message.start", "other", 3, "{}"))
        r.socket.push(stamped("clarify.request", "other", 3, """{"prompt_id":"q1","execution_generation":3,"question":"Which room?"}"""))
        val request = r.chat.state.first { it.inputRequests.isNotEmpty() }.inputRequests.single() as InputRequest.Clarify
        val answer = async { r.chat.answer(request, InputAnswers.clarify(request, listOf(listOf("Kitchen"))), spoken = true) }
        runCurrent()
        val call = r.gw.sent("clarify.respond").single()

        r.socket.push(stamped("message.complete", "other", 3, """{"text":"Kitchen it is.","status":"complete"}"""))
        r.chat.state.first { !it.running }
        runCurrent()
        assertFalse(answer.isCompleted)
        assertEquals(listOf<ChatSession.LaterTurn>(ChatSession.LaterTurn.Final("admission:other", "Kitchen it is.", own = true)), r.told)

        r.socket.push("""{"jsonrpc":"2.0","id":${call["id"]},"result":{"status":"resolved"}}""")
        assertTrue(answer.await())
    }

    @Test
    fun aRefusedSpokenAnswerLeavesTheTurnForeign() = runTest(timeout = 10.seconds) {
        val r = rig(canonical = true)
        val canned = r.gw.answer
        r.gw.answer = { if (it.method == "clarify.respond") it.error(-32000) else canned(it) }
        r.socket.push(stamped("message.start", "other", 3, "{}"))
        r.socket.push(stamped("clarify.request", "other", 3, """{"prompt_id":"q1","execution_generation":3,"question":"Which room?"}"""))
        val request = r.chat.state.first { it.inputRequests.isNotEmpty() }.inputRequests.single() as InputRequest.Clarify
        assertFalse(r.chat.answer(request, InputAnswers.clarify(request, listOf(listOf("Kitchen"))), spoken = true))
        assertEquals(1, r.gw.sent("clarify.respond").size)

        r.socket.push(stamped("message.complete", "other", 3, """{"text":"Someone else answered.","status":"complete"}"""))
        settled(r)
        assertEquals(listOf<ChatSession.LaterTurn>(ChatSession.LaterTurn.OtherInput), r.told)
    }

    @Test
    fun theChatClosingIsToldAsNothingMoreToWaitFor() = runTest(timeout = 10.seconds) {
        val r = rig(canonical = true)
        r.chat.stop()
        runCurrent()
        assertEquals(listOf<ChatSession.LaterTurn>(ChatSession.LaterTurn.Closed), r.told)
        assertTrue(r.chat.stopped)
    }

    @Test
    fun anEndWhoseStartWasntSeenTellsNothing() = runTest(timeout = 10.seconds) {
        val r = rig(canonical = true)
        // Resumed or replayed on attach: only its end arrives.
        r.socket.push(stamped("message.complete", "earlier", 3, """{"admission_id":"earlier","text":"Old reply.","status":"complete"}"""))
        settled(r)
        assertTrue(r.told.isEmpty(), "told: ${r.told}")
    }

    @Test
    fun aTurnSeenStartingIsToldWhenItEndsAfterAGapOrOnTheNextSocket() = runTest(timeout = 10.seconds) {
        val r = rig(canonical = true)
        // Its start was seen live; events were lost before its end: the admission says the end is that turn's.
        r.socket.push(stamped("message.start", "bg2", 4, """{"display_kind":"process_complete","display_text":"done","text":"x"}"""))
        r.chat.state.first { it.running }
        val resumes = r.gw.sent("session.resume").size
        r.socket.push("""{"jsonrpc":"2.0","method":"event","params":{"type":"session.replay_gap","session_id":"rt1","payload":{}}}""")
        // Taken up again after the gap, as the chat does (session.resume); then the turn's end comes.
        repeat(3) {
            runCurrent()
            testScheduler.advanceUntilIdle()
        }
        assertTrue(r.gw.sent("session.resume").size > resumes)
        r.socket.push(stamped("message.complete", "bg2", 4, """{"admission_id":"bg2","text":"After the gap.","status":"complete"}"""))
        settled(r)
        assertEquals(listOf<ChatSession.LaterTurn>(ChatSession.LaterTurn.Final("admission:bg2", "After the gap.")), r.told)

        // Seen starting, then the socket drops (the app out of view, say); its end comes on the next socket.
        r.socket.push(stamped("message.start", "bg3", 5, """{"display_kind":"process_complete","display_text":"done","text":"x"}"""))
        r.chat.state.first { it.running }
        val first = r.socket
        first.serverClose(1006)
        r.chat.state.first { r.gw.sockets.size == 2 && it.runtimeSessionId == "rt1" }
        runCurrent()
        r.socket.push(stamped("message.complete", "bg3", 5, """{"admission_id":"bg3","text":"After the drop.","status":"complete"}"""))
        settled(r)
        assertEquals(ChatSession.LaterTurn.Final("admission:bg3", "After the drop."), r.told.last())
        // An end without a start seen is still nothing: history isn't replayed as new.
        r.socket.push(stamped("message.complete", "never", 6, """{"admission_id":"never","text":"Old reply.","status":"complete"}"""))
        settled(r)
        assertEquals(2, r.told.size, "told: ${r.told}")
    }

    @Test
    fun thisDevicesTurnSentAgainAfterADropIsStillItsOwn() = runTest(timeout = 10.seconds) {
        val r = rig(canonical = true)
        assertTrue(r.chat.send("Remind me in 15 minutes"))
        r.socket.push(stamped("message.start", "own", 2, "{}"))
        r.chat.state.first { it.running }
        r.socket.serverClose(1006)
        r.chat.state.first { r.gw.sockets.size == 2 && it.runtimeSessionId == "rt1" }
        runCurrent()
        // The gateway sends its start again on the new socket: not someone else's input.
        r.socket.push(stamped("message.start", "own", 2, "{}"))
        r.socket.push(stamped("message.complete", "own", 2, """{"admission_id":"own","text":"Set.","status":"complete"}"""))
        settled(r)
        assertEquals(listOf<ChatSession.LaterTurn>(ChatSession.LaterTurn.Final("admission:own", "Set.", own = true)), r.told)
    }

    @Test
    fun aSessionThatTakesTheChatOverTellsTheEndOfATurnSeenStartingInTheOneBefore() = runTest(timeout = 10.seconds) {
        val r = rig(canonical = true)
        r.socket.push(stamped("message.start", "bg4", 4, """{"display_kind":"process_complete","display_text":"done","text":"x"}"""))
        r.chat.state.first { it.running }
        runCurrent()
        // The chat is switched away mid-turn: another session of it takes over.
        r.chat.stop()
        val next = ChatSession(FakeGateway.URL, "stored-1", "Chat", r.gw.connection, SessionsApi(r.gw.client), backgroundScope)
        next.start()
        next.state.first { it.runtimeSessionId == "rt1" && it.historyLoaded }
        r.chat.handLaterStartsTo(next)
        val told = mutableListOf<ChatSession.LaterTurn>()
        backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) { next.laterTurns.collect { told += it } }
        r.socket.push(stamped("message.complete", "bg4", 4, """{"admission_id":"bg4","text":"Done while you were away.","status":"complete"}"""))
        next.state.first { !it.running }
        repeat(3) { runCurrent() }
        assertEquals(listOf<ChatSession.LaterTurn>(ChatSession.LaterTurn.Final("admission:bg4", "Done while you were away.")), told)
    }

    @Test
    fun aTurnWhoseMissedFrameTheGatewaySendsAgainIsStillTold() = runTest(timeout = 10.seconds) {
        val r = rig(canonical = false)
        r.socket.push(event("message.start", "rt1", """{"display_kind":"process_complete","display_text":"done","text":"x"}""", seq = 5))
        r.chat.state.first { it.running }
        // Frame 6 is missing when 7 comes, and the gateway sends it again: the turn's events are whole.
        replay = """{"events":[{"type":"message.delta","session_id":"rt1","seq":6,"payload":{"text":"15 minutes"}}],"latest_seq":6,"truncated":false,"count":1,"open_requests":[]}"""
        r.socket.push(event("message.complete", "rt1", """{"text":"15 minutes have passed.","status":"complete"}""", seq = 7))
        settled(r)
        assertEquals(listOf<ChatSession.LaterTurn>(ChatSession.LaterTurn.Final("legacy:rt1:0", "15 minutes have passed.")), r.told)
    }

    @Test
    fun backInSightWithNoReplayTheTurnSeenStartingIsntTold() = runTest(timeout = 10.seconds) {
        val r = rig(canonical = false)
        r.socket.push(event("message.start", "rt1", """{"display_kind":"process_complete","display_text":"done","text":"x"}""", seq = 5))
        r.chat.state.first { it.running }
        // The app comes back in sight and asks what it missed; the gateway can't say.
        r.chat.resync()
        repeat(3) { runCurrent() }
        r.socket.push(event("message.complete", "rt1", """{"text":"Whose reply is this?","status":"complete"}""", seq = 6))
        settled(r)
        assertTrue(r.told.isEmpty(), "told: ${r.told}")
    }

    @Test
    fun aCronResultNoteIsToldByItsOwnKindAndRowAndANoteThereOnOpeningIsNot() = runTest(timeout = 10.seconds) {
        // On opening, the chat already holds a reminder's note: history, never told.
        history = rows(cronNote(5, "An earlier reminder."))
        val r = rig(canonical = true)
        r.ownCanonicalTurn()
        // The job fires: its admission starts and ends without a word; the note is stored meanwhile.
        history = rows(cronNote(5, "An earlier reminder."), prompt6, ack7, cronNote(9, "15 minutes have passed."))
        r.socket.push(stamped("message.start", "cron1", 4, "{}"))
        r.socket.push(stamped("message.complete", "cron1", 4, """{"admission_id":"cron1","text":"","status":"complete"}"""))
        settled(r)
        assertEquals(
            listOf<ChatSession.LaterTurn>(
                ChatSession.LaterTurn.Final("admission:own", "Set.", own = true),
                ChatSession.LaterTurn.Final("note:stored-1:9", "15 minutes have passed."),
            ),
            r.told,
        )
        // Read again on another wordless end: the same note isn't told twice.
        r.socket.push(stamped("message.start", "cron2", 5, "{}"))
        r.socket.push(stamped("message.complete", "cron2", 5, """{"admission_id":"cron2","text":"","status":"complete"}"""))
        settled(r)
        assertEquals(ChatSession.LaterTurn.OtherInput, r.told.last())
        assertEquals(1, r.told.count { it is ChatSession.LaterTurn.Final && !it.own })
    }

    @Test
    fun aWordlessTurnWhoseNewRowsHoldNoCronNoteIsAnotherInput() = runTest(timeout = 10.seconds) {
        val r = rig(canonical = true)
        // A watch-pattern note (another producer), and a failure notice of cron's: neither is a result to read.
        history = rows(cronNote(8, "Pattern matched.", producer = "watch_match"), cronNote(9, "The job failed.", category = "diagnostic"))
        r.socket.push(stamped("message.start", "n1", 4, "{}"))
        r.socket.push(stamped("message.complete", "n1", 4, """{"admission_id":"n1","text":"","status":"complete"}"""))
        settled(r)
        assertEquals(listOf<ChatSession.LaterTurn>(ChatSession.LaterTurn.OtherInput), r.told)
    }

    @Test
    fun aNoteStoredBetweenTheFirstReadAndTheAttachIsToldOnceTheChatAttaches() = runTest(timeout = 10.seconds) {
        var resume: FakeGateway.Call? = null
        val gw = FakeGateway(backgroundScope, reconnects = true).apply {
            ready = { """{"jsonrpc":"2.0","method":"event","params":{"type":"gateway.ready","payload":{"session_authority":true}}}""" }
            answer = { call ->
                when (call.method) {
                    // Answered by the test: the chat attaches then.
                    "session.resume" -> {
                        resume = call
                        null
                    }
                    else -> "{}"
                }
            }
            http = { json(history) }
            start(awaitConnected = true)
        }
        val chat = ChatSession(FakeGateway.URL, "stored-1", "Chat", gw.connection, SessionsApi(gw.client), backgroundScope)
        chat.start()
        chat.state.first { it.historyLoaded }
        val told = mutableListOf<ChatSession.LaterTurn>()
        backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) { chat.laterTurns.collect { told += it } }
        // A reminder's note is stored after the chat's rows were first read and before it attached: no event tells it.
        history = rows(cronNote(9, "15 minutes have passed."))
        while (resume == null) delay(10)
        val held = resume!!
        held.socket.push(held.reply("""{"session_id":"rt1","running":false,"execution_generation":1}"""))
        chat.state.first { it.runtimeSessionId == "rt1" }
        runCurrent()
        testScheduler.advanceUntilIdle()
        assertEquals(listOf<ChatSession.LaterTurn>(ChatSession.LaterTurn.Final("note:stored-1:9", "15 minutes have passed.")), told)
    }

    @Test
    fun aNoteArrivingIsLookedForInTheStoredRowsWithNoTurnEndingForIt() = runTest(timeout = 10.seconds) {
        val r = rig(canonical = true)
        // The note's own turn starts (`internal_notification`) and nothing ends it: the note is told all the same.
        history = rows(cronNote(9, "15 minutes have passed."))
        r.socket.push(stamped("message.start", "n1", 4, """{"display_kind":"internal_notification"}"""))
        runCurrent()
        testScheduler.advanceUntilIdle()
        assertEquals(listOf<ChatSession.LaterTurn>(ChatSession.LaterTurn.Final("note:stored-1:9", "15 minutes have passed.")), r.told)
        // Its end, without a word, tells neither the note again nor another input.
        r.socket.push(stamped("message.complete", "n1", 4, """{"admission_id":"n1","text":"","status":"complete"}"""))
        settled(r)
        assertEquals(1, r.told.size)
    }

    @Test
    fun aRowWithoutTheGatewaysNoteMetadataIsNeverRead() = runTest(timeout = 10.seconds) {
        val r = rig(canonical = true)
        // Cron's wrapper, but the row doesn't name its producer in `completion_note`: shown, never read aloud.
        val bare = """{"id":9,"role":"user","content":${JsonPrimitive("Cronjob Response: reminder\n(job_id: 0a1b2c3d4e5f)\n-------------\n\n15 minutes have passed.")},"display_kind":"internal_notification"}"""
        history = rows(bare)
        r.socket.push(stamped("message.start", "n1", 4, """{"display_kind":"internal_notification"}"""))
        r.socket.push(stamped("message.complete", "n1", 4, """{"admission_id":"n1","text":"","status":"complete"}"""))
        settled(r)
        assertTrue(r.told.isEmpty(), "told: ${r.told}")
    }

    @Test
    fun onTheLegacyGatewayAGatewayTurnAfterTheOwnTurnIsToldByItsOwnStartAndEnd() = runTest(timeout = 10.seconds) {
        val r = rig(canonical = false)
        assertTrue(r.chat.send("Remind me in 15 minutes"))
        r.socket.push(event("message.start", "rt1"))
        r.socket.push(event("message.complete", "rt1", """{"text":"Set.","status":"complete"}"""))
        r.chat.state.first { !it.running && it.messages.any { m -> m is ChatMessage.Assistant && m.text.contains("Set.") } }
        settled(r)
        assertEquals(listOf<ChatSession.LaterTurn>(ChatSession.LaterTurn.Final("legacy:rt1:0", "Set.", own = true)), r.told)
        r.socket.push(event("message.start", "rt1", """{"display_kind":"process_complete","display_text":"done","text":"x"}"""))
        r.socket.push(event("message.complete", "rt1", """{"text":"15 minutes have passed.","status":"complete"}"""))
        settled(r)
        val told = r.told.last() as ChatSession.LaterTurn.Final
        assertEquals(Triple("legacy:rt1:1", "15 minutes have passed.", false), Triple(told.identity, told.body, told.own))
        // Only its end again: no start seen for it, nothing told.
        r.socket.push(event("message.complete", "rt1", """{"text":"15 minutes have passed.","status":"complete"}"""))
        settled(r)
        assertEquals(2, r.told.size)
    }

    @Test
    fun theNoteRuleReadsOnlyTheRowsOwnKindAndProducer() {
        fun row(s: String) = lenient.decodeFromString(SessionMessage.serializer(), s)
        assertEquals("15 minutes have passed.", TranscriptRows.cronNoteBody(row(cronNote(9, "15 minutes have passed."))))
        assertNull(TranscriptRows.cronNoteBody(row(cronNote(9, "x", producer = "completion"))))
        assertNull(TranscriptRows.cronNoteBody(row(cronNote(9, "x", category = "diagnostic"))))
        assertNull(TranscriptRows.cronNoteBody(row(cronNote(9, "(no reply)"))))
        // Cron's exact wrapper but no note metadata: not one, whatever the text says.
        val bare = """{"id":9,"role":"user","content":${JsonPrimitive("Cronjob Response: r\n(job_id: a)\n-------------\n\nHi")},"display_kind":"internal_notification"}"""
        assertNull(TranscriptRows.cronNoteBody(row(bare)))
        // An assistant's reply that says the same is not one either.
        assertNull(TranscriptRows.cronNoteBody(row("""{"id":9,"role":"assistant","content":"Cronjob Response: r"}""")))
    }
}
