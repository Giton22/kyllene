package dev.hermeskotlin.core.rpc

import dev.hermeskotlin.core.network.HermesJson
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * [JsonRpcClient.requestIfAllowed]: its leave is asked as its frame is about to be written, with the send lock held,
 * not when it is called. Behind another request's frame it waits unasked, so a leave withdrawn meanwhile still stops
 * it; and it has gone only once the socket has taken its frame.
 */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class RequestIfAllowedTest {

    /** A socket whose writes can be held up, as a slow link holds them. */
    private class SlowTransport : RpcTransport {
        private val inbound = Channel<String>(Channel.UNLIMITED)
        val written = MutableStateFlow<List<JsonObject>>(emptyList())
        /** Writes begun, whether or not they have gone. */
        val writing = MutableStateFlow(0)
        var hold: CompletableDeferred<Unit>? = null
        /** Takes the frame, then holds the write up: the socket has it, the sender hasn't heard so yet. */
        var holdAfterTaking: CompletableDeferred<Unit>? = null

        override val incoming: Flow<String> = flow {
            for (text in inbound) emit(text)
            throw TransportClosedException(null, "closed")
        }

        override suspend fun send(text: String) {
            writing.update { it + 1 }
            hold?.await()
            written.update { it + HermesJson.parseToJsonElement(text).jsonObject }
            holdAfterTaking?.await()
        }

        override suspend fun close(code: Short, reason: String) {
            inbound.close()
        }

        fun methods() = written.value.mapNotNull { it["method"]?.jsonPrimitive?.contentOrNull }
    }

    private val prompt = buildJsonObject { put("session_id", "rt1") }

    @Test
    fun itsLeaveIsAskedAsItsFrameIsWrittenAndAWithdrawalWhileItWaitedStopsIt() = runTest(timeout = 10.seconds) {
        val transport = SlowTransport()
        val client = JsonRpcClient(transport)
        val pump = launch { runCatching { client.run() } }
        val noted = mutableListOf<String>()
        backgroundScope.launch { client.sent.collect { noted += it.method } }

        // Another request's frame is still being written.
        val slow = CompletableDeferred<Unit>()
        transport.hold = slow
        val other = async { runCatching { client.request("session.list") } }
        transport.writing.first { it == 1 }

        var asked = 0
        var may = true
        var gone = 0
        val guarded = async { runCatching { client.requestIfAllowed("prompt.submit", prompt, allowed = { asked++; may }) { gone++ } } }
        runCurrent()
        assertEquals(0, asked, "not asked while another frame has the socket")

        // Withdrawn meanwhile: asked only as it would be written, it never goes.
        may = false
        transport.hold = null
        slow.complete(Unit)
        assertIs<CancellationException>(guarded.await().exceptionOrNull())
        assertEquals(1, asked)
        assertEquals(0, gone)
        runCurrent()
        assertEquals(listOf("session.list"), transport.methods())
        assertEquals(listOf("session.list"), noted)

        other.cancelAndJoin()
        pump.cancelAndJoin()
    }

    @Test
    fun allowedItIsWrittenAndNotedAsSentOnce() = runTest(timeout = 10.seconds) {
        val transport = SlowTransport()
        val client = JsonRpcClient(transport)
        val pump = launch { runCatching { client.run() } }
        val noted = mutableListOf<String>()
        backgroundScope.launch { client.sent.collect { noted += it.method } }

        var asked = 0
        var gone = 0
        var unsure = 0
        val guarded = async { runCatching { client.requestIfAllowed("prompt.submit", prompt, allowed = { asked++; true }, unsure = { unsure++ }) { gone++ } } }
        transport.written.first { it.isNotEmpty() }
        runCurrent()
        assertEquals(1, asked)
        assertEquals(1, gone)
        assertEquals(0, unsure)
        assertEquals(listOf("prompt.submit"), transport.methods())
        assertEquals(listOf("prompt.submit"), noted)

        guarded.cancelAndJoin()
        pump.cancelAndJoin()
    }

    @Test
    fun cancelledWhileTheSocketHoldsItsOwnFrameUpItHasNotGone() = runTest(timeout = 10.seconds) {
        val transport = SlowTransport()
        val client = JsonRpcClient(transport)
        val pump = launch { runCatching { client.run() } }
        val noted = mutableListOf<String>()
        backgroundScope.launch { client.sent.collect { noted += it.method } }

        // Allowed, but the socket is full and holds this very frame up.
        val slow = CompletableDeferred<Unit>()
        transport.hold = slow
        var asked = 0
        var gone = 0
        var unsure = 0
        val guarded = async { client.requestIfAllowed("prompt.submit", prompt, allowed = { asked++; true }, unsure = { unsure++ }) { gone++ } }
        transport.writing.first { it == 1 }
        runCurrent()
        assertEquals(1, asked)
        assertEquals(0, gone, "not gone while the socket hasn't taken it")
        assertTrue(noted.isEmpty())

        // Withdrawn now, it is cancelled out of the write: never taken, never noted as sent. A real socket can't say
        // which side of the hand-over that was, so the caller is told it may have gone.
        guarded.cancelAndJoin()
        runCurrent()
        assertEquals(0, gone)
        assertEquals(1, unsure)
        assertTrue(transport.methods().isEmpty())
        assertTrue(noted.isEmpty())

        pump.cancelAndJoin()
    }

    @Test
    fun cutOffAsTheSocketTakesItsFrameItIsToldItMayHaveGone() = runTest(timeout = 10.seconds) {
        val transport = SlowTransport()
        val client = JsonRpcClient(transport)
        val pump = launch { runCatching { client.run() } }
        val noted = mutableListOf<String>()
        backgroundScope.launch { client.sent.collect { noted += it.method } }

        // The socket takes the frame, and the sender is cut off before it hears so: the frame has gone all the same.
        transport.holdAfterTaking = CompletableDeferred()
        var gone = 0
        var unsure = 0
        val guarded = async { client.requestIfAllowed("prompt.submit", prompt, allowed = { true }, unsure = { unsure++ }) { gone++ } }
        transport.written.first { it.isNotEmpty() }
        guarded.cancelAndJoin()
        runCurrent()
        assertEquals(listOf("prompt.submit"), transport.methods())
        assertEquals(0, gone, "not known to have gone")
        assertEquals(1, unsure, "and so told it may have")
        assertTrue(noted.isEmpty())

        pump.cancelAndJoin()
    }

    @Test
    fun cancelledWhileItWaitsForTheSocketItIsNeverAskedOrWritten() = runTest(timeout = 10.seconds) {
        val transport = SlowTransport()
        val client = JsonRpcClient(transport)
        val pump = launch { runCatching { client.run() } }

        val slow = CompletableDeferred<Unit>()
        transport.hold = slow
        val other = async { runCatching { client.request("session.list") } }
        transport.writing.first { it == 1 }

        var asked = 0
        val guarded = async { client.requestIfAllowed("prompt.submit", prompt, allowed = { asked++; true }) }
        runCurrent()
        guarded.cancelAndJoin()
        transport.hold = null
        slow.complete(Unit)
        runCurrent()
        assertEquals(0, asked)
        assertTrue("prompt.submit" !in transport.methods())

        other.cancelAndJoin()
        pump.cancelAndJoin()
    }
}
