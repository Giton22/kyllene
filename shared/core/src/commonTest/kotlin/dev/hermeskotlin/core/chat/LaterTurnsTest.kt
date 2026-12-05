package dev.hermeskotlin.core.chat

import dev.hermeskotlin.core.rpc.FakeGateway
import dev.hermeskotlin.core.rpc.FakeTransport
import dev.hermeskotlin.core.rpc.event
import dev.hermeskotlin.core.rpc.json
import dev.hermeskotlin.core.sessions.SessionMessage
import dev.hermeskotlin.core.sessions.SessionsApi
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * A chat's later finals ([ChatSession.laterTurns]) on the real [ChatSession] over a fake gateway, with fixture
 * frames shaped as the pinned Hermes gateway publishes them (a wake's `message.start` naming `display_kind`; a cron
 * result written into a local chat as an `internal_notification` note whose `display_metadata.completion_note` names
 * `cron`, its turn ending without a word). No request, job or tool identity links anything: the acknowledgement and the
 * later final share nothing. Wake finals and cron notes are told apart by kind.
 */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class LaterTurnsTest {

    private class Rig(val chat: ChatSession, val gw: FakeGateway, val told: MutableList<ChatSession.LaterTurn>) {
        val socket: FakeTransport get() = gw.socket
    }

    private val lenient = Json { ignoreUnknownKeys = true }

    private var history = """{"session_id":"stored-1","messages":[]}"""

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

    /** The voice request and its acknowledgement: this device's own turn, which Talk reads, never told here. */
    private suspend fun Rig.ownCanonicalTurn() {
        val owner = ChatSession.ManualReply()
        assertTrue(chat.sendManual("Remind me in 15 minutes", owner))
        socket.push(stamped("message.start", "own", 2, "{}"))
        socket.push(stamped("message.complete", "own", 2, """{"admission_id":"own","text":"Set.","status":"complete"}"""))
        owner.settlement.first { it == ChatSession.ManualReply.Settlement.Settled }
        assertEquals("Set.", chat.takeManualFinal(owner))
    }

    private fun Rig.wake(admission: String, generation: Long, text: String, status: String = "complete") {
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
    fun theAcknowledgementIsntToldAndALaterWakesOwnFinalIsToldOnceSharingNoRequestOrJob() = runTest(timeout = 10.seconds) {
        val r = rig(canonical = true)
        r.ownCanonicalTurn()
        r.wake("wake1", 4, "15 minutes have passed.")
        settled(r)
        assertEquals(listOf<ChatSession.LaterTurn>(ChatSession.LaterTurn.Final("admission:wake1", "15 minutes have passed.", ChatSession.LaterTurn.Kind.Wake)), r.told)
        // Its end told again (a replay), its start too: nothing more.
        r.wake("wake1", 4, "15 minutes have passed.")
        settled(r)
        assertEquals(1, r.told.size)
        // Another, distinct, later final: told as well, whichever request or work it came of.
        r.wake("wake2", 5, "The build finished.")
        settled(r)
        assertEquals("admission:wake2", (r.told.last() as ChatSession.LaterTurn.Final).identity)
    }

    @Test
    fun aFailedOrWordlessWakeTellsNoFinal() = runTest(timeout = 10.seconds) {
        val r = rig(canonical = true)
        r.wake("wake1", 4, "Partial output", status = "error")
        settled(r)
        assertTrue(r.told.isEmpty())
    }

    @Test
    fun anotherDevicesPromptIsAnotherInputNotAFinal() = runTest(timeout = 10.seconds) {
        val r = rig(canonical = true)
        r.socket.push(stamped("message.start", "other", 3, "{}"))
        r.socket.push(stamped("message.complete", "other", 3, """{"admission_id":"other","text":"Someone else's answer.","status":"complete"}"""))
        settled(r)
        assertEquals(listOf<ChatSession.LaterTurn>(ChatSession.LaterTurn.OtherInput("another input")), r.told)
    }

    @Test
    fun anEndWhoseStartThisSocketDidntSeeOrAcrossAGapTellsNothing() = runTest(timeout = 10.seconds) {
        val r = rig(canonical = true)
        // Resumed or replayed on attach: only its end arrives.
        r.socket.push(stamped("message.complete", "earlier", 3, """{"admission_id":"earlier","text":"Old reply.","status":"complete"}"""))
        settled(r)
        r.socket.push(stamped("message.start", "wake2", 4, """{"display_kind":"process_complete","display_text":"done","text":"x"}"""))
        r.socket.push("""{"jsonrpc":"2.0","method":"event","params":{"type":"session.replay_gap","session_id":"rt1","payload":{}}}""")
        r.socket.push(stamped("message.complete", "wake2", 4, """{"admission_id":"wake2","text":"After the gap.","status":"complete"}"""))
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
        assertEquals(listOf<ChatSession.LaterTurn>(ChatSession.LaterTurn.Final("note:stored-1:9", "15 minutes have passed.", ChatSession.LaterTurn.Kind.CronNote)), r.told)
        // Read again on another wordless end: the same note isn't told twice.
        r.socket.push(stamped("message.start", "cron2", 5, "{}"))
        r.socket.push(stamped("message.complete", "cron2", 5, """{"admission_id":"cron2","text":"","status":"complete"}"""))
        settled(r)
        assertEquals(ChatSession.LaterTurn.OtherInput("a wordless turn left no note"), r.told.last())
        assertEquals(1, r.told.count { it is ChatSession.LaterTurn.Final })
    }

    @Test
    fun aWordlessTurnWhoseNewRowsHoldNoCronNoteIsAnotherInput() = runTest(timeout = 10.seconds) {
        val r = rig(canonical = true)
        // A watch-pattern note (another producer), and a failure notice of cron's: neither is a result to read.
        history = rows(cronNote(8, "Pattern matched.", producer = "watch_match"), cronNote(9, "The job failed.", category = "diagnostic"))
        r.socket.push(stamped("message.start", "n1", 4, "{}"))
        r.socket.push(stamped("message.complete", "n1", 4, """{"admission_id":"n1","text":"","status":"complete"}"""))
        settled(r)
        assertEquals(listOf<ChatSession.LaterTurn>(ChatSession.LaterTurn.OtherInput("a wordless turn left no note")), r.told)
    }

    @Test
    fun onTheLegacyGatewayAWakeAfterTheOwnTurnIsToldByItsOwnStartAndEnd() = runTest(timeout = 10.seconds) {
        val r = rig(canonical = false)
        val owner = ChatSession.ManualReply()
        assertTrue(r.chat.sendManual("Remind me in 15 minutes", owner))
        r.socket.push(event("message.start", "rt1"))
        r.socket.push(event("message.complete", "rt1", """{"text":"Set.","status":"complete"}"""))
        r.chat.state.first { !it.running && it.messages.any { m -> m is ChatMessage.Assistant && m.text.contains("Set.") } }
        assertEquals("Set.", r.chat.takeManualFinal(owner))
        r.socket.push(event("message.start", "rt1", """{"display_kind":"process_complete","display_text":"done","text":"x"}"""))
        r.socket.push(event("message.complete", "rt1", """{"text":"15 minutes have passed.","status":"complete"}"""))
        settled(r)
        val told = r.told.single() as ChatSession.LaterTurn.Final
        assertEquals("15 minutes have passed." to ChatSession.LaterTurn.Kind.Wake, told.body to told.kind)
        // Only its end again: no start seen for it, nothing told.
        r.socket.push(event("message.complete", "rt1", """{"text":"15 minutes have passed.","status":"complete"}"""))
        settled(r)
        assertEquals(1, r.told.size)
    }

    @Test
    fun theNoteRuleReadsOnlyTheRowsOwnKindAndProducer() {
        fun row(s: String) = lenient.decodeFromString(SessionMessage.serializer(), s)
        assertEquals("15 minutes have passed.", TranscriptRows.cronNoteBody(row(cronNote(9, "15 minutes have passed."))))
        assertNull(TranscriptRows.cronNoteBody(row(cronNote(9, "x", producer = "completion"))))
        assertNull(TranscriptRows.cronNoteBody(row(cronNote(9, "x", category = "diagnostic"))))
        // Cron's exact wrapper but no note metadata: not one, whatever the text says.
        val bare = """{"id":9,"role":"user","content":${JsonPrimitive("Cronjob Response: r\n(job_id: a)\n-------------\n\nHi")},"display_kind":"internal_notification"}"""
        assertNull(TranscriptRows.cronNoteBody(row(bare)))
        // An assistant's reply that says the same is not one either.
        assertNull(TranscriptRows.cronNoteBody(row("""{"id":9,"role":"assistant","content":"Cronjob Response: r"}""")))
    }
}
