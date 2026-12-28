package dev.hermeskotlin.core.chat

import dev.hermeskotlin.core.rpc.FakeGateway
import dev.hermeskotlin.core.rpc.event
import dev.hermeskotlin.core.rpc.isCall
import dev.hermeskotlin.core.rpc.json
import dev.hermeskotlin.core.sessions.SessionsApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class ConnectionRequestTest {
    @Test
    fun onlyUnambiguousRemoteBrowserHandoffsCanOpenFromChat() {
        fun link(url: String): McpBrowserLink? {
            val row = target.replace("\"pending\"", """ "initiated","connect_url":"$url" """)
            val request = ConnectionRequest.parse(Json.parseToJsonElement(snapshot(1, row)).jsonObject)
            return requireNotNull(request).installs.single().browser
        }
        val start = "https://login.example.org/auth?redirect_uri="
        val remote = "https%3A%2F%2Fexample.org%2Fdone"
        assertEquals(start + remote, link(start + remote)?.url)
        assertEquals(null, link(start + "http://127.0.0.1:8181/callback"))
        assertEquals(null, link(start + remote + "&redirect_uri=" + remote))
        assertEquals(null, link("https://login.example.org/auth"))
        assertEquals(null, link("http://login.example.org/auth?redirect_uri=" + remote))
    }

    @Test
    fun unsupportedReplyAfterAnotherClientCompletesTheFirstServerStillDisablesTheSecond() = runTest(timeout = 5.seconds) {
        val other = target.replace("demo", "other")
        val (gw, chat) = open(snapshot(1, "$target,$other"))
        val sent = kotlinx.coroutines.CompletableDeferred<FakeGateway.Call>()
        gw.answer = { call ->
            if (call.method == "connection.respond") null.also { sent.complete(call) } else "{}"
        }
        val answer = async { chat.answerConnection(requireNotNull(chat.state.value.connectionRequest), "demo", true) }
        val call = sent.await()
        val connected = target.replace("pending", "connected")
        gw.socket.push(event("connection.update", "rt1", snapshot(2, "$connected,$other")))
        testScheduler.runCurrent()
        gw.socket.push(call.error(-32601))
        assertFalse(answer.await())
        val updated = requireNotNull(chat.state.value.connectionRequest)
        assertEquals(InstallState.Connected, updated.installs.first().state)
        assertFalse(updated.installs.last().actionable)
        assertFalse(updated.canContinue)
    }

    @Test
    fun resumedDeadlineUsesGatewayTimeDespiteDeviceClockSkew() = runTest(timeout = 5.seconds) {
        val card = snapshot(1).replace("4102444800.5", "1735689690")
        val (_, chat) = open(card, serverDate = "Wed, 01 Jan 2025 00:00:00 GMT")
        assertTrue(chat.answerConnection(requireNotNull(chat.state.value.connectionRequest), "demo", true))
        testScheduler.advanceTimeBy(92_000)
        assertEquals(null, chat.state.value.connectionRequest)
    }


    @Test
    fun rejectedAnswerAllowsCorrectionButExpiredRowsCannotBeAnswered() = runTest(timeout = 5.seconds) {
        val (gw, chat) = open(snapshot(1), """{"status":"error"}""")
        assertFalse(chat.answerConnection(requireNotNull(chat.state.value.connectionRequest), "demo", true))
        val updated = requireNotNull(chat.state.value.connectionRequest)
        assertTrue(updated.sending == null)
        assertFalse(chat.answerConnection(updated, "demo", false))
        assertEquals(2, gw.sent("connection.respond").size)
        gw.socket.push(event("connection.update", "rt1", snapshot(2, target.replace("pending", "expired"))))
        testScheduler.runCurrent()
        val expired = requireNotNull(chat.state.value.connectionRequest)
        assertFalse(expired.canContinue)
        assertFalse(expired.installs.single().actionable)
    }

    @Test
    fun unsupportedRepliesPreserveConnectedRowsAcrossSnapshots() = runTest(timeout = 5.seconds) {
        val rows = target + "," + target.replace("demo", "other").replace("pending", "connected")
        val (gw, chat) = open(snapshot(1, rows), "error:-32601")
        assertFalse(chat.answerConnection(requireNotNull(chat.state.value.connectionRequest), "demo", true))
        assertEquals(InstallState.Connected, chat.state.value.connectionRequest?.installs?.last()?.state)
        gw.socket.push(event("connection.update", "rt1", snapshot(2, rows)))
        testScheduler.runCurrent()
        val updated = requireNotNull(chat.state.value.connectionRequest)
        assertFalse(updated.installs.first().actionable)
        assertFalse(updated.canContinue)
    }

    private val target = """{"kind":"mcp","action":"install","name":"demo","state":"pending",""" +
        """"launch":{"kind":"stdio","target":"demo --serve","env":["LANG"],"cwd":"/tmp"}}"""
    private fun snapshot(seq: Int, rows: String = target, settled: Boolean = false) =
        """{"op_id":"abc","seq":$seq,"deadline_at":4102444800.5,"settled":$settled,"targets":[$rows]}"""

    private suspend fun TestScope.open(
        pending: String = "null",
        response: String = """{"status":"ok","settled":false}""",
        serverDate: String? = null,
    ): Pair<FakeGateway, ChatSession> {
        val gw = FakeGateway(backgroundScope).apply {
            ticketDate = serverDate
            ready = { """{"jsonrpc":"2.0","method":"event","params":{"type":"gateway.ready","payload":{"session_authority":true}}}""" }
            answer = { call ->
                when (call.method) {
                    "session.resume" -> """{"session_id":"rt1","running":true,"pending_connection":$pending}"""
                    "connection.respond" -> response
                    else -> "{}"
                }
            }
            http = { json("""{"session_id":"stored-1","messages":[]}""") }
            start(awaitConnected = true)
        }
        val chat = ChatSession(FakeGateway.URL, "stored-1", "DM", gw.connection, SessionsApi(gw.client), backgroundScope, profile = "github")
        chat.start()
        chat.state.first { it.runtimeSessionId == "rt1" }
        return gw to chat
    }

    private val keyed = target.replaceFirst("{", """{"required_env":[""" +
        """{"name":"KEY","prompt":"API key","secret":true,"required":true,"default":""},""" +
        """{"name":"USER","secret":false,"required":false,"default":"guest"}],""")

    @Test
    fun lateFailureCannotMarkTheNextRetryUnconfirmed() = runTest(timeout = 5.seconds) {
        val (gw, chat) = open(snapshot(1))
        val calls = mutableListOf<FakeGateway.Call>()
        gw.answer = { call ->
            if (call.method == "connection.respond") null.also { calls.add(call) } else "{}"
        }
        val initial = requireNotNull(chat.state.value.connectionRequest)
        val first = async { chat.answerConnection(initial, "demo", true) }
        testScheduler.runCurrent()
        gw.socket.push(event("connection.update", "rt1", snapshot(2, target.replace("pending", "failed"))))
        testScheduler.runCurrent()
        val retry = requireNotNull(chat.state.value.connectionRequest)
        val second = async { chat.answerConnection(retry, "demo", true) }
        testScheduler.runCurrent()
        gw.socket.push(calls.first().error(-32000))
        assertFalse(first.await())
        assertFalse(requireNotNull(chat.state.value.connectionRequest).unconfirmed)
        gw.socket.push(calls.last().reply("""{"status":"ok","settled":true}"""))
        assertTrue(second.await())
    }

    @Test
    fun approvalOnlySendsDeclaredValuesAndRetryUsesTheCorrection() = runTest(timeout = 5.seconds) {
        val (gw, chat) = open(snapshot(1, keyed))
        val card = requireNotNull(chat.state.value.connectionRequest)
        assertEquals("guest", card.installs.single().fields.last().initial)
        assertFalse(chat.answerConnection(card, "demo", true, mapOf("KEY" to " ")))
        assertFalse(chat.answerConnection(card, "demo", true, mapOf("KEY" to "one", "OTHER" to "bad")))
        assertTrue(chat.answerConnection(card, "demo", true, mapOf("KEY" to "one", "USER" to "")))
        gw.socket.push(event("connection.update", "rt1", snapshot(2, keyed.replace("pending", "initiated"))))
        testScheduler.runCurrent()
        val busy = requireNotNull(chat.state.value.connectionRequest)
        assertFalse(busy.canContinue)
        assertFalse(chat.answerConnection(busy, "demo", true, mapOf("KEY" to "two")))
        gw.socket.push(event("connection.update", "rt1", snapshot(3, keyed.replace("pending", "failed"))))
        testScheduler.runCurrent()
        val failed = requireNotNull(chat.state.value.connectionRequest)
        assertEquals(InstallState.Failed, failed.installs.single().state)
        assertTrue(chat.answerConnection(failed, "demo", true, mapOf("KEY" to "two")))
        val answers = gw.sent("connection.respond").map { it["params"]!!.jsonObject["result"] }
        assertEquals(listOf("one", "two").map {
            Json.parseToJsonElement("""{"targets":[{"name":"demo","status":"approved","env":{"KEY":"$it"}}]}""")
        }, answers)
    }

    @Test
    fun continueEndsOnlyTheVisibleOperationWithoutSubmittingFields() = runTest(timeout = 5.seconds) {
        val (gw, chat) = open(snapshot(1, "$keyed,null"))
        val unsafe = requireNotNull(chat.state.value.connectionRequest)
        assertFalse(chat.answerConnection(unsafe, null, false))
        gw.socket.push(event("connection.update", "rt1", snapshot(2, keyed)))
        testScheduler.runCurrent()
        val current = requireNotNull(chat.state.value.connectionRequest)
        assertTrue(chat.answerConnection(current, null, false))
        assertFalse(chat.answerConnection(current, null, false))
        val params = gw.sent("connection.respond").single()["params"]!!.jsonObject
        assertEquals(Json.parseToJsonElement("""{"settled_by":"continue"}"""), params["result"])
    }

    @Test
    fun malformedFieldsLeaveOtherInstallsAndConfirmedResultsIntact() = runTest(timeout = 5.seconds) {
        val bad = keyed.replaceFirst("\"KEY\"", "\"USER\"")
        val done = target.replace("demo", "done").replace("pending", "connected")
            .replaceFirst("{", """{"resolved":true,"discovery_error":"private",""")
        val (_, chat) = open(snapshot(1, "$bad,$done,${target.replace("demo", "other")}"))
        val rows = requireNotNull(chat.state.value.connectionRequest).installs
        assertEquals(null, rows.first().launch)
        assertEquals(InstallState.Unavailable, rows[1].state)
        assertFalse(rows.toString().contains("private"))
        assertEquals("other --serve", rows.last().launch)
    }

    @Test
    fun credentialInstallCanBeReviewedWithoutExposingSecretDefaults() = runTest(timeout = 5.seconds) {
        val (_, chat) = open(snapshot(1, keyed.replaceFirst("\"default\":\"\"", "\"default\":\"never-render\"")))
        val card = requireNotNull(chat.state.value.connectionRequest)
        assertEquals("demo --serve", card.installs.single().launch)
        assertFalse(card.toString().contains("never-render"))
    }

    @Test
    fun liveInstallAnswersOnlyTheSelectedServerAndWaitsForAnUpdate() = runTest(timeout = 5.seconds) {
        val (gw, chat) = open()
        gw.socket.push(event("connection.request", "rt1", snapshot(0)))
        testScheduler.runCurrent()
        val request = requireNotNull(chat.state.value.connectionRequest)
        assertEquals("demo --serve", request.installs.single().launch)
        assertTrue(chat.answerConnection(request, "demo", true))
        assertFalse(chat.answerConnection(request, "demo", true))
        val call = gw.socket.sent.value.single { it.isCall("connection.respond") }
        assertEquals(
            Json.parseToJsonElement("""{"owner":{"type":"session","session_id":"rt1"},"profile":"github",
                "op_id":"abc","result":{"targets":[{"name":"demo","status":"approved"}]}}"""),
            call["params"],
        )
        gw.socket.push(event("connection.update", "rt1", snapshot(1, settled = true)))
        testScheduler.runCurrent()
        assertTrue(chat.state.value.connectionRequest?.installs?.isEmpty() == true)
        assertFalse(chat.answerConnection(request, "demo", false))
    }

    @Test
    fun uniqueMixedCaseNameKeepsItsLaunchAndOriginalSpelling() = runTest(timeout = 5.seconds) {
        val (gw, chat) = open(snapshot(0, target.replaceFirst("demo", " GitHub ")))
        val request = requireNotNull(chat.state.value.connectionRequest)
        assertEquals("demo --serve", request.installs.single().launch)
        assertTrue(chat.answerConnection(request, " GitHub ", true))
        val params = gw.sent("connection.respond").single()["params"]!!.jsonObject
        assertEquals(Json.parseToJsonElement("""{"targets":[{"name":" GitHub ","status":"approved"}]}"""), params["result"])
    }

    @Test
    fun otherTargetUpdateDoesNotReopenAnAnswerWhileWaitingForItsReceipt() = runTest(timeout = 5.seconds) {
        val (gw, chat) = open(snapshot(0, "$target,${target.replace("demo", "other")}"))
        gw.answer = { call ->
            if (call.method == "connection.respond") {
                call.socket.push(event("connection.update", "rt1", snapshot(1)))
                "error:-32000"
            } else "{}"
        }
        val request = requireNotNull(chat.state.value.connectionRequest)
        assertFalse(chat.answerConnection(request, "demo", true))
        testScheduler.runCurrent()
        val updated = requireNotNull(chat.state.value.connectionRequest)
        assertEquals(1, updated.installs.size)
        assertTrue(updated.unconfirmed)
        assertFalse(chat.answerConnection(updated, "demo", true))
        assertEquals(1, gw.sent("connection.respond").size)
    }

    @Test
    fun olderResumeCannotReopenASettledServer() = runTest(timeout = 5.seconds) {
        val (gw, chat) = open(snapshot(1))
        gw.socket.push(event("connection.update", "rt1", snapshot(2, settled = true)))
        testScheduler.runCurrent()
        val first = gw.socket
        first.serverClose(1006)
        chat.state.first { it.runtimeSessionId == null }
        chat.state.first { it.runtimeSessionId == "rt1" && gw.socket !== first }
        assertTrue(chat.state.value.connectionRequest?.installs.isNullOrEmpty())
    }

    @Test
    fun settlementDuringResumeOutranksTheOlderPendingSnapshot() = runTest(timeout = 5.seconds) {
        val (gw, chat) = open(snapshot(1))
        val first = gw.socket
        first.serverClose(1006)
        chat.state.first { it.runtimeSessionId == null }
        gw.answer = { call ->
            if (call.method == "session.resume") {
                call.socket.push(event("connection.update", "rt1", snapshot(2, settled = true)))
                """{"session_id":"rt1","running":true,"pending_connection":${snapshot(1)}}"""
            } else "{}"
        }
        chat.state.first { it.runtimeSessionId == "rt1" && gw.socket !== first }
        assertTrue(chat.state.value.connectionRequest?.installs.isNullOrEmpty())
    }

    @Test
    fun resumeSkipsOneServerAndIgnoresOldAndOtherSessionFrames() = runTest(timeout = 5.seconds) {
        val second = target.replace("demo", "second")
        val (gw, chat) = open(snapshot(2, "$target,$second"))
        val request = requireNotNull(chat.state.value.connectionRequest)
        assertEquals(listOf("demo", "second"), request.installs.map { it.name })
        assertTrue(chat.answerConnection(request, "second", false))
        val params = gw.sent("connection.respond").single()["params"]!!.jsonObject
        assertEquals(Json.parseToJsonElement("""{"targets":[{"name":"second","status":"skipped"}]}"""), params["result"])

        gw.socket.push(event("connection.update", "rt1", snapshot(3)))
        gw.socket.push(event("connection.update", "rt1", snapshot(2, "$target,$second")))
        gw.socket.push(event("connection.update", "rt2", snapshot(4, settled = true)))
        val other = snapshot(4, settled = true).replaceFirst("{", """{"owner":{"type":"session","session_id":"rt2"},""")
        gw.socket.push(event("connection.update", "rt1", other))
        gw.socket.push(event("connection.update", "rt1", snapshot(5, settled = true).replace("abc", "other")))
        testScheduler.runCurrent()
        assertEquals("demo", chat.state.value.connectionRequest?.installs?.single()?.name)
        assertFalse(chat.answerConnection(request, "demo", true))
        assertEquals(1, gw.sent("connection.respond").size)
    }

    @Test
    fun missingLaunchUpdatesAndCredentialRequestsKeepValidNeighbours() = runTest(timeout = 5.seconds) {
        val remote = target.replace("demo", "remote").replace("stdio", "remote").replace("remote --serve", "https://example.org")
        val update = target.replace("demo", "existing").replaceFirst("{", """{"update":true,""")
        val secret = target.replace("demo", "auth").replaceFirst("{", """{"required_env":[{"name":"KEY"}],""")
        val missing = target.replace("demo", "unknown").replace("launch", "other")
        val (gw, chat) = open(snapshot(0, "$target,null,$update,42,$secret,$missing,$remote"))
        val request = requireNotNull(chat.state.value.connectionRequest)
        assertEquals(listOf("demo --serve", null, null, null, "https://example.org"), request.installs.map { it.launch })
        assertTrue(request.installs.last().remote)
        assertEquals("/tmp", request.installs.first().directory)
        assertEquals(listOf("LANG"), request.installs.first().environment)
        for (name in listOf("existing", "unknown", "auth", "absent")) assertFalse(chat.answerConnection(request, name, true))
        assertTrue(gw.sent("connection.respond").isEmpty())
    }

    @Test
    fun expiredRequestAndUnconfirmedDeliveryCannotBeApprovedAgain() = runTest(timeout = 5.seconds) {
        val (gw, chat) = open(snapshot(0).replace("4102444800.5", "1"), "error:-32000")
        assertEquals(null, chat.state.value.connectionRequest)
        gw.socket.push(event("connection.request", "rt1", snapshot(1)))
        testScheduler.runCurrent()
        val request = requireNotNull(chat.state.value.connectionRequest)
        assertFalse(chat.answerConnection(request, "demo", true))
        val failed = requireNotNull(chat.state.value.connectionRequest)
        assertTrue(failed.unconfirmed)
        assertFalse(chat.answerConnection(failed, "demo", true))
        assertEquals(1, gw.sent("connection.respond").size)
    }

    @Test
    fun reconnectReplacesTheOldCardWithoutRepeatingConsent() = runTest(timeout = 5.seconds) {
        val (gw, chat) = open(snapshot(0))
        val old = requireNotNull(chat.state.value.connectionRequest)
        assertTrue(chat.answerConnection(old, "demo", true))
        val first = gw.socket
        first.serverClose(1006)
        chat.state.first { it.runtimeSessionId == null }
        gw.answer = { call ->
            if (call.method == "session.resume") """{"session_id":"rt1","running":true,"pending_connection":null}""" else "{}"
        }
        chat.state.first { it.runtimeSessionId == "rt1" && gw.socket !== first }
        assertEquals(null, chat.state.value.connectionRequest)
        assertFalse(chat.answerConnection(old, "demo", true))
        assertEquals(1, gw.sent("connection.respond").size)
    }

    @Test
    fun failedInstallCanRetryButAmbiguousNamesCannotAuthorizeAnotherServer() = runTest(timeout = 5.seconds) {
        val failed = target.replace("demo", "failed-server").replace("pending", "failed")
        val alias = target.replace("demo", " DEMO ")
        val pending = target.replace("demo", "next")
        val (gw, chat) = open(snapshot(0, "$target,$alias,$failed,$pending"))
        val card = requireNotNull(chat.state.value.connectionRequest)
        assertEquals(listOf(null, null, "failed-server --serve", "next --serve"), card.installs.map { it.launch })
        assertFalse(chat.answerConnection(card, " DEMO ", true))
        assertFalse(chat.answerConnection(card, "demo", true))
        assertTrue(chat.answerConnection(card, "next", true))
        assertEquals(1, gw.sent("connection.respond").size)
    }

    @Test
    fun unsupportedMethodLeavesOnlyDesktopGuidance() = runTest(timeout = 5.seconds) {
        val (_, chat) = open(snapshot(1), "error:-32601")
        val request = requireNotNull(chat.state.value.connectionRequest)
        assertFalse(chat.answerConnection(request, "demo", true))
        val updated = requireNotNull(chat.state.value.connectionRequest)
        assertEquals(null, updated.installs.single().launch)
        assertFalse(chat.answerConnection(updated, "demo", false))
    }
}
