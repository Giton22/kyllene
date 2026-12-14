package dev.hermeskotlin.core.chat

import dev.hermeskotlin.core.rpc.FakeGateway
import dev.hermeskotlin.core.rpc.event
import dev.hermeskotlin.core.rpc.isCall
import dev.hermeskotlin.core.rpc.json
import dev.hermeskotlin.core.sessions.SessionsApi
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
    private val target = """{"kind":"mcp","action":"install","name":"demo","state":"pending",""" +
        """"launch":{"kind":"stdio","target":"demo --serve","env":["LANG"],"cwd":"/tmp"}}"""
    private fun snapshot(seq: Int, rows: String = target, settled: Boolean = false) =
        """{"op_id":"abc","seq":$seq,"deadline_at":4102444800.5,"settled":$settled,"targets":[$rows]}"""

    private suspend fun TestScope.open(
        pending: String = "null",
        response: String = """{"status":"ok","settled":false}""",
    ): Pair<FakeGateway, ChatSession> {
        val gw = FakeGateway(backgroundScope).apply {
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
    fun failedInstallAndAmbiguousNamesCannotAuthorizeAnotherServer() = runTest(timeout = 5.seconds) {
        val failed = target.replace("demo", "failed-server").replace("pending", "failed")
        val alias = target.replace("demo", " DEMO ")
        val pending = target.replace("demo", "next")
        val (gw, chat) = open(snapshot(0, "$target,$alias,$failed,$pending"))
        val card = requireNotNull(chat.state.value.connectionRequest)
        assertEquals(listOf(null, null, null, "next --serve"), card.installs.map { it.launch })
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
