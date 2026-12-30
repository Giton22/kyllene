package dev.hermeskotlin.core.rpc

import dev.hermeskotlin.core.chat.InputRequest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class JsonRpcClientTest {

    private companion object {
        const val CONCURRENT_CALLS = 2_000
    }

    private fun JsonPrimitive.str() = content

    @Test
    fun readyAdvertisesServerRequestCapability() = runTest {
        val transport = FakeTransport()
        val client = JsonRpcClient(transport)
        val pump = launch { runCatching { client.run() } }

        transport.push(FakeTransport.READY)
        val ready = client.ready.await()
        assertEquals("e1", ready["replay_epoch"]!!.jsonPrimitive.str())

        val caps = transport.awaitSent { it["method"]?.jsonPrimitive?.str() == "client.capabilities" }
        assertEquals("true", caps["params"]!!.jsonObject["server_requests"]!!.jsonPrimitive.str())
        val label = caps["params"]!!.jsonObject["client"]!!.jsonObject
        assertEquals(ClientLabel.CLIENT_NAME, label["name"]!!.jsonPrimitive.str())
        assertEquals(platformClientKind, label["kind"]!!.jsonPrimitive.str())
        pump.cancel()
    }

    @Test
    fun anInvalidHostVersionDoesNotInvalidateServerRequestRegistration() = runTest {
        val transport = FakeTransport()
        val client = JsonRpcClient(transport, clientLabel = ClientLabel(version = "dev build"))
        val pump = launch { runCatching { client.run() } }
        transport.push(FakeTransport.READY)
        val caps = transport.awaitSent { it["method"]?.jsonPrimitive?.str() == "client.capabilities" }
        val params = caps["params"]!!.jsonObject
        assertEquals("true", params["server_requests"]!!.jsonPrimitive.str())
        assertEquals(ClientLabel().toJson(), params["client"])
        pump.cancel()
    }

    @Test
    fun olderGatewaysStillGetServerRequestsWhenTheyRejectTheClientField() = runTest {
        val transport = FakeTransport()
        val client = JsonRpcClient(transport)
        val pump = launch { runCatching { client.run() } }
        transport.push(FakeTransport.READY)
        val first = transport.awaitSent { it["method"]?.jsonPrimitive?.str() == "client.capabilities" }
        val id = first["id"]
        transport.push("""{"jsonrpc":"2.0","id":$id,"error":{"code":4000,"message":"invalid params for client.capabilities: client: Extra inputs are not permitted"}}""")
        val retry = withTimeout(5_000) { transport.awaitSent { it["method"] == first["method"] && it["id"] != id } }
        assertEquals(buildJsonObject { put("server_requests", true) }, retry["params"])
        pump.cancel()
    }

    @Test
    fun anOlderAuthorityRejectingClientKindKeepsTheSameCreationRequestId() = runTest {
        val transport = FakeTransport()
        val client = JsonRpcClient(transport)
        val pump = launch { runCatching { client.run() } }
        transport.push("""{"jsonrpc":"2.0","method":"event","params":{"type":"gateway.ready","payload":{"session_authority":true}}}""")
        client.ready.await()
        val params = buildJsonObject { put("client", ClientLabel().toJson()) }
        val call = async { client.request("session.create", params) }
        val first = transport.awaitSent { it["method"]?.jsonPrimitive?.str() == "session.create" }
        val id = first["id"]
        transport.push("""{"jsonrpc":"2.0","id":$id,"error":{"code":4001,"message":"invalid_params","data":{"reason":"invalid_params","fields":["client.kind"]}}}""")
        val retry = withTimeout(5_000) { transport.awaitSent { it["method"] == first["method"] && it["id"] != id } }
        assertTrue("request_id" in first["params"]!!.jsonObject)
        assertEquals(first["params"]!!.jsonObject - "client", retry["params"]!!.jsonObject)
        transport.push("""{"jsonrpc":"2.0","id":${retry["id"]},"result":{"session_id":"rt"}}""")
        call.await()
        pump.cancel()
    }

    @Test
    fun unrelatedCreateErrorsAreNotRetried() = runTest {
        val transport = FakeTransport()
        val client = JsonRpcClient(transport)
        val pump = launch { runCatching { client.run() } }
        val call = async {
            assertFailsWith<RpcException> { client.request("session.create", buildJsonObject { put("client", ClientLabel().toJson()) }) }
        }
        val sent = transport.awaitSent { true }
        transport.push("""{"jsonrpc":"2.0","id":${sent["id"]},"error":{"code":4000,"message":"invalid params for session.create: model: Extra inputs are not permitted"}}""")
        assertEquals(4000, call.await().code)
        assertEquals(1, transport.sent.value.size)
        pump.cancel()
    }

    @Test
    fun requestResolvesWithMatchingResult() = runTest {
        val transport = FakeTransport()
        val client = JsonRpcClient(transport)
        val pump = launch { runCatching { client.run() } }

        val call = async { client.request("session.list", buildJsonObject { put("limit", 5) }) }
        val sent = transport.awaitSent { it["method"]?.jsonPrimitive?.str() == "session.list" }
        val id = sent["id"]!!.jsonPrimitive.str()
        transport.push("""{"jsonrpc":"2.0","id":"$id","result":{"sessions":[]}}""")

        assertEquals("{\"sessions\":[]}", call.await().toString())
        pump.cancel()
    }

    @Test
    fun aRequestOverTheSocketsLimitIsRefusedBeforeItGoesOut() = runTest {
        val transport = FakeTransport()
        val client = JsonRpcClient(transport)
        val pump = launch { runCatching { client.run() } }

        // #340: OkHttp closes the whole socket (1001) on a message it won't queue, so this one must never reach it.
        val tooLarge = "A".repeat(JsonRpcClient.MAX_FRAME_BYTES)
        val refused = assertFailsWith<RpcException> {
            client.request("pdf.attach", buildJsonObject { put("content_base64", tooLarge) })
        }
        assertEquals(JsonRpcClient.MESSAGE_TOO_LARGE, refused.code)
        assertTrue(transport.sent.value.isEmpty())

        // The link is fine: the next request goes out and is answered.
        val call = async { client.request("session.list") }
        val sent = transport.awaitSent { it["method"]?.jsonPrimitive?.str() == "session.list" }
        transport.push("""{"jsonrpc":"2.0","id":"${sent["id"]!!.jsonPrimitive.str()}","result":{}}""")
        assertEquals("{}", call.await().toString())
        pump.cancel()
    }

    @Test
    fun aRequestOfExactlyTheLimitGoesOutAndOneByteMoreDoesNot() = runTest {
        val transport = FakeTransport()
        val client = JsonRpcClient(transport)
        val pump = launch { runCatching { client.run() } }

        // No READY was pushed, so these are c1 and c2: frames of the same length but for the padding.
        fun frame(id: String, pad: String) = dev.hermeskotlin.core.network.HermesJson.encodeToString(
            kotlinx.serialization.json.JsonObject.serializer(),
            buildJsonObject {
                put("jsonrpc", "2.0"); put("id", id); put("method", "m")
                put("params", buildJsonObject { put("d", pad) })
            },
        )
        val atLimit = "A".repeat(JsonRpcClient.MAX_FRAME_BYTES - frame("c1", "").length)
        assertEquals(JsonRpcClient.MAX_FRAME_BYTES, frame("c1", atLimit).length)

        val call = async { client.request("m", buildJsonObject { put("d", atLimit) }) }
        val sent = transport.awaitSent { it["id"]?.jsonPrimitive?.str() == "c1" }
        val over = assertFailsWith<RpcException> { client.request("m", buildJsonObject { put("d", atLimit + "A") }) }
        assertEquals(JsonRpcClient.MESSAGE_TOO_LARGE, over.code)
        transport.push("""{"jsonrpc":"2.0","id":"${sent["id"]!!.jsonPrimitive.str()}","result":{}}""")
        assertEquals("{}", call.await().toString())
        assertEquals(1, transport.sent.value.size)
        pump.cancel()
    }

    @Test
    fun aSecondLargeRequestWaitsForTheFirstOnesReply() = runTest {
        val transport = FakeTransport()
        val client = JsonRpcClient(transport)
        val pump = launch { runCatching { client.run() } }

        // OkHttp counts everything still queued: two 11 MB uploads draining together would close the socket.
        val upload = "A".repeat(JsonRpcClient.LARGE_FRAME_CHARS + 1)
        val first = async { client.request("pdf.attach", buildJsonObject { put("content_base64", upload) }) }
        val sentFirst = transport.awaitSent { it["method"]?.jsonPrimitive?.str() == "pdf.attach" }
        val second = async { client.request("file.attach", buildJsonObject { put("data_url", upload) }) }
        // A small request isn't held up by it.
        val small = async { client.request("session.list") }
        val sentSmall = transport.awaitSent { it["method"]?.jsonPrimitive?.str() == "session.list" }
        testScheduler.runCurrent()
        assertTrue(transport.sent.value.none { it["method"]?.jsonPrimitive?.str() == "file.attach" })

        transport.push("""{"jsonrpc":"2.0","id":"${sentSmall["id"]!!.jsonPrimitive.str()}","result":{}}""")
        small.await()
        transport.push("""{"jsonrpc":"2.0","id":"${sentFirst["id"]!!.jsonPrimitive.str()}","result":{}}""")
        first.await()
        val sentSecond = transport.awaitSent { it["method"]?.jsonPrimitive?.str() == "file.attach" }
        transport.push("""{"jsonrpc":"2.0","id":"${sentSecond["id"]!!.jsonPrimitive.str()}","result":{}}""")
        assertEquals("{}", second.await().toString())
        pump.cancel()
    }

    @Test
    fun aLargeRequestThatTimesOutLetsTheNextOneGo() = runTest {
        val transport = FakeTransport()
        val client = JsonRpcClient(transport)
        val pump = launch { runCatching { client.run() } }

        val upload = "A".repeat(JsonRpcClient.LARGE_FRAME_CHARS + 1)
        assertFailsWith<RpcTimeoutException> {
            client.request("pdf.attach", buildJsonObject { put("content_base64", upload) }, timeoutMs = 1_000)
        }
        val next = async { client.request("file.attach", buildJsonObject { put("data_url", upload) }) }
        val sent = transport.awaitSent { it["method"]?.jsonPrimitive?.str() == "file.attach" }
        transport.push("""{"jsonrpc":"2.0","id":"${sent["id"]!!.jsonPrimitive.str()}","result":{}}""")
        assertEquals("{}", next.await().toString())
        pump.cancel()
    }

    @Test
    fun utf8SizeCountsWhatGoesOnTheWire() {
        for (text in listOf("", "abc", "é", "€", "😀", "a😀é€")) {
            assertEquals(text.encodeToByteArray().size.toLong(), utf8Size(text), text)
        }
    }

    @Test
    fun requestsFromManyThreadsGetTheirOwnReplies() = runTest {
        val transport = FakeTransport()
        val client = JsonRpcClient(transport)
        val pump = launch { runCatching { client.run() } }

        // Callers run on Dispatchers.Default, as on the app's connection scope, so they really do race for the next id.
        val calls = (1..CONCURRENT_CALLS).map { n -> async(Dispatchers.Default) { client.request("call.$n") } }
        // Real time, not the test clock: a call that never reaches the wire fails here rather than hanging the run.
        // No READY was pushed, so these calls are the only frames sent.
        val sent = withContext(Dispatchers.Default) {
            withTimeout(10_000) { transport.sent.first { it.size >= CONCURRENT_CALLS } }
        }
        assertEquals(CONCURRENT_CALLS, sent.map { it["id"]!!.jsonPrimitive.str() }.toSet().size)

        // Each reply echoes its method, so a reply handed to the wrong caller shows up as a mismatch.
        sent.forEach {
            transport.push("""{"jsonrpc":"2.0","id":"${it["id"]!!.jsonPrimitive.str()}","result":"${it["method"]!!.jsonPrimitive.str()}"}""")
        }
        val results = withContext(Dispatchers.Default) { withTimeout(10_000) { calls.awaitAll() } }
        assertEquals((1..CONCURRENT_CALLS).map { "call.$it" }, results.map { it.jsonPrimitive.str() })
        pump.cancel()
    }

    @Test
    fun rpcErrorBecomesException() = runTest {
        val transport = FakeTransport()
        val client = JsonRpcClient(transport)
        val pump = launch { runCatching { client.run() } }

        val call = async { runCatching { client.request("nope") } }
        val id = transport.awaitSent { it["method"]?.jsonPrimitive?.str() == "nope" }["id"]!!.jsonPrimitive.str()
        transport.push("""{"jsonrpc":"2.0","id":"$id","error":{"code":-32601,"message":"unknown method"}}""")

        val error = call.await().exceptionOrNull() as RpcException
        assertEquals(-32601, error.code)
        pump.cancel()
    }

    @Test
    fun aCallNobodyAnswersFailsWithATimeoutNotACancellation() = runTest {
        val transport = FakeTransport()
        val client = JsonRpcClient(transport)
        val pump = launch { runCatching { client.run() } }

        val error = assertFailsWith<RpcTimeoutException> { client.request("prompt.submit", timeoutMs = 1_000) }

        assertEquals("prompt.submit", error.method)
        pump.cancel()
    }

    @Test
    fun aHeartbeatTimeoutFailsWaitingCallsAsALostLinkNotACancellation() = runTest {
        val transport = FakeTransport(dead = true)
        val client = JsonRpcClient(transport, clock = { testScheduler.currentTime })
        val pump = launch { runCatching { client.run() } }
        transport.push(FakeTransport.READY)
        client.ready.await()

        // Nothing comes in any more, so the heartbeat gives up long before this call would time out.
        val call = async { runCatching { client.request("slash.exec", timeoutMs = 600_000) }.exceptionOrNull() }
        transport.awaitSent { it["method"]?.jsonPrimitive?.str() == "slash.exec" }

        val error = call.await()
        assertTrue(error != null && error !is CancellationException, "failed with $error")
        // And the dead client turns new calls away at once, the same way.
        val next = runCatching { client.request("command.dispatch", timeoutMs = 600_000) }.exceptionOrNull()
        assertEquals(error, next)
        pump.cancel()
    }

    @Test
    fun anIdleHeartbeatPingsOncePerMinuteAndComingBackPingsAtOnce() = runTest {
        val transport = FakeTransport()
        val client = JsonRpcClient(transport, clock = { testScheduler.currentTime })
        val pump = launch { runCatching { client.run() } }
        fun pings() = transport.sent.value.count { it["method"]?.jsonPrimitive?.str() == "gateway.ping" }
        fun pong() = transport.push("""{"jsonrpc":"2.0","id":"ping${pings()}","result":{}}""")
        transport.push(FakeTransport.READY)
        client.ready.await()

        client.setIdle(true)
        // Ten minutes out of sight, the gateway answering every ping: ten pings, not forty, and the link holds.
        repeat(10) {
            testScheduler.advanceTimeBy(60_000)
            testScheduler.runCurrent()
            pong()
        }
        assertEquals(10, pings())

        // Back in sight: a ping goes out now, not up to a minute later, then every 15 s again.
        client.setIdle(false)
        testScheduler.runCurrent()
        assertEquals(11, pings())
        pong()
        testScheduler.advanceTimeBy(15_000)
        testScheduler.runCurrent()
        assertEquals(12, pings())
        pump.cancel()
    }

    @Test
    fun anIdleHeartbeatStillFindsADeadLink() = runTest {
        val transport = FakeTransport(dead = true)
        val client = JsonRpcClient(transport, clock = { testScheduler.currentTime })
        val pump = async { runCatching { client.run() }.exceptionOrNull() }
        transport.push(FakeTransport.READY)
        client.ready.await()
        client.setIdle(true)

        // Two silent minutes are inside the idle deadline (150 s): the link is kept, where awake it would be dropped.
        testScheduler.advanceTimeBy(120_001)
        testScheduler.runCurrent()
        assertFalse(pump.isCompleted, "the idle heartbeat gave up before its deadline")
        // Silent past it, checked on the next minute's ping.
        testScheduler.advanceTimeBy(60_000)
        testScheduler.runCurrent()
        assertTrue(pump.isCompleted, "the idle heartbeat never gave up")
        assertIs<HeartbeatTimeoutException>(pump.await())
    }

    @Test
    fun comingBackAfterAQuietIdleSpellIsNoTimeout() = runTest {
        val transport = FakeTransport()
        val client = JsonRpcClient(transport, clock = { testScheduler.currentTime })
        val pump = async { runCatching { client.run() }.exceptionOrNull() }
        fun pings() = transport.sent.value.count { it["method"]?.jsonPrimitive?.str() == "gateway.ping" }
        transport.push(FakeTransport.READY)
        client.ready.await()
        client.setIdle(true)

        // Two minutes out of sight with nothing coming in, then back: longer than the 45 s deadline, but idle silence.
        testScheduler.advanceTimeBy(120_001)
        testScheduler.runCurrent()
        client.setIdle(false)
        testScheduler.runCurrent()
        assertFalse(pump.isCompleted, "dropped for the silence while idle")
        // A ping goes out at once to test the link, and its pong keeps it.
        assertEquals(3, pings())
        testScheduler.advanceTimeBy(20_000)
        transport.push("""{"jsonrpc":"2.0","id":"ping3","result":{}}""")
        // 60 s after coming back but 40 s after the pong: only the pong keeps the link inside the 45 s deadline.
        testScheduler.advanceTimeBy(40_000)
        testScheduler.runCurrent()
        assertFalse(pump.isCompleted, "dropped after the pong")
        pump.cancel()
    }

    @Test
    fun serverRequestIsEmittedAndAnsweredById() = runTest {
        val transport = FakeTransport()
        val client = JsonRpcClient(transport)
        val pump = launch { runCatching { client.run() } }
        val incoming = async(start = CoroutineStart.UNDISPATCHED) { client.serverRequests.first() }

        transport.push("""{"jsonrpc":"2.0","id":"srq-1","method":"approval","params":{"session_id":"s1","command":"rm -rf /tmp/x"}}""")
        val request = incoming.await()
        assertEquals("approval", request.method)
        assertEquals("s1", request.sessionId)

        client.respond(request.id, buildJsonObject { put("choice", "once") })
        val reply = transport.awaitSent { it["id"]?.jsonPrimitive?.str() == "srq-1" }
        assertEquals("once", reply["result"]!!.jsonObject["choice"]!!.jsonPrimitive.str())
        pump.cancel()
    }

    @Test
    fun aServerRequestNothingHereCanShowIsLeftForDesktop() = runTest {
        val transport = FakeTransport()
        val client = JsonRpcClient(transport, answers = { it == "approval" })
        val pump = launch { runCatching { client.run() } }
        val incoming = async(start = CoroutineStart.UNDISPATCHED) { client.serverRequests.first() }

        transport.push("""{"jsonrpc":"2.0","id":"srq-3","method":"tour","params":{"session_id":"s1"}}""")
        transport.push("""{"jsonrpc":"2.0","id":"srq-4","method":"approval","params":{"session_id":"s1","command":"ls"}}""")

        // One it can show reaches the app, unanswered until a person decides.
        assertEquals("srq-4", incoming.await().id)
        // No reply to the tour: any error settles it for every client, and Desktop can show it.
        val call = async { client.request("gateway.ping") }
        val id = transport.awaitSent { it["method"]?.jsonPrimitive?.str() == "gateway.ping" }["id"]!!.jsonPrimitive.str()
        transport.push("""{"jsonrpc":"2.0","id":"$id","result":{}}""")
        call.await()
        assertTrue(transport.sent.value.none { it["id"]?.jsonPrimitive?.str() in setOf("srq-3", "srq-4") })
        pump.cancel()
    }

    @Test
    fun vaultPromptsReachTheApp() = runTest {
        val transport = FakeTransport()
        val client = JsonRpcClient(transport, answers = InputRequest.METHODS::contains)
        val pump = launch { runCatching { client.run() } }
        val incoming = async(start = CoroutineStart.UNDISPATCHED) { client.serverRequests.take(3).toList() }

        transport.push("""{"jsonrpc":"2.0","id":"srq-7","method":"vault.unlock_prompt","params":{"session_id":"s1","backend":"bitwarden"}}""")
        transport.push("""{"jsonrpc":"2.0","id":"srq-8","method":"vault.code","params":{"session_id":"s1","site":"github.com"}}""")
        transport.push("""{"jsonrpc":"2.0","id":"srq-9","method":"vault.save_login","params":{"session_id":"s1","origin":"https://github.com"}}""")

        assertEquals(listOf("vault.unlock_prompt", "vault.code", "vault.save_login"), incoming.await().map { it.method })
        pump.cancel()
    }

    @Test
    fun whatNothingHereCanShowIsDeclinedWhenTheGatewayCountsDeclines() = runTest {
        val transport = FakeTransport()
        val client = JsonRpcClient(transport, answers = { it == "approval" })
        val pump = launch { runCatching { client.run() } }
        transport.push(FakeTransport.READY)
        val caps = transport.awaitSent { it["method"]?.jsonPrimitive?.str() == "client.capabilities" }
        transport.push("""{"jsonrpc":"2.0","id":"${caps["id"]!!.jsonPrimitive.str()}","result":{"declines_not_shown":true}}""")
        // Settle the capabilities reply before the request lands.
        val ping = async { client.request("gateway.ping") }
        val pingId = transport.awaitSent { it["method"]?.jsonPrimitive?.str() == "gateway.ping" }["id"]!!.jsonPrimitive.str()
        transport.push("""{"jsonrpc":"2.0","id":"$pingId","result":{}}""")
        ping.await()

        transport.push("""{"jsonrpc":"2.0","id":"srq-5","method":"preview.read","params":{"session_id":"s1"}}""")
        transport.push("""{"jsonrpc":"2.0","id":"srq-6","method":"tour","params":{"session_id":"s1"}}""")

        // Declines, which leave them to Desktop (the window showing the chat, or its tour); -32601
        // would settle them for Desktop too.
        for (id in listOf("srq-5", "srq-6")) {
            val decline = transport.awaitSent { it["id"]?.jsonPrimitive?.str() == id }
            assertEquals("4404", decline["error"]!!.jsonObject["code"]!!.jsonPrimitive.str())
        }
        pump.cancel()
    }

    @Test
    fun aWindowOwnedRequestIsLeftAloneWhenTheGatewayDoesNotCountDeclines() = runTest {
        val transport = FakeTransport()
        val client = JsonRpcClient(transport, answers = { it == "approval" })
        val pump = launch { runCatching { client.run() } }

        transport.push("""{"jsonrpc":"2.0","id":"srq-2","method":"preview.read","params":{"session_id":"s1"}}""")
        // A ping round-trip proves the frame was processed without any reply to srq-2.
        val call = async { client.request("gateway.ping") }
        val id = transport.awaitSent { it["method"]?.jsonPrimitive?.str() == "gateway.ping" }["id"]!!.jsonPrimitive.str()
        transport.push("""{"jsonrpc":"2.0","id":"$id","result":{}}""")
        call.await()
        assertTrue(transport.sent.value.none { it["id"]?.jsonPrimitive?.str() == "srq-2" })
        pump.cancel()
    }

    @Test
    fun eventsAreParsed() = runTest {
        val transport = FakeTransport()
        val client = JsonRpcClient(transport)
        val pump = launch { runCatching { client.run() } }
        val event = async(start = CoroutineStart.UNDISPATCHED) { client.events.first { it.type == "message.delta" } }

        transport.push("""{"jsonrpc":"2.0","method":"event","params":{"type":"message.delta","session_id":"s1","seq":7,"payload":{"text":"hi"}}}""")

        val e = event.await()
        assertEquals("s1", e.sessionId)
        assertEquals(7L, e.seq)
        pump.cancel()
    }

    @Test
    fun closeCodeSurfacesAndFailsPendingCalls() = runTest {
        val transport = FakeTransport()
        val client = JsonRpcClient(transport)
        val run = async { runCatching { client.run() }.exceptionOrNull() }
        val call = async { runCatching { client.request("slow") }.exceptionOrNull() }
        transport.awaitSent { it["method"]?.jsonPrimitive?.str() == "slow" }

        transport.serverClose(4401, "ticket")

        val closed = run.await() as TransportClosedException
        assertEquals(GatewayCloseCodes.TICKET_REJECTED, closed.code)
        assertTrue(call.await() is TransportClosedException)
        assertFailsWith<TransportClosedException> { client.ready.await() }
    }
}
