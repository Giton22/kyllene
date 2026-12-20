package dev.hermeskotlin.core.inbox

import dev.hermeskotlin.core.connection.ConnectionState
import dev.hermeskotlin.core.connection.GatewayConnection
import dev.hermeskotlin.core.rpc.JsonRpcClient
import dev.hermeskotlin.core.rpc.RpcException
import dev.hermeskotlin.core.transport.FakeTransport
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class NativeInboxApiTest {

    private fun apiWith(vararg replies: String): Pair<NativeInboxApi, FakeTransport> {
        val transport = FakeTransport(replies.toList())
        val connection = GatewayConnection(transport)
        connection.setForTest(ConnectionState.Connected(JsonRpcClient(transport)))
        return NativeInboxApi(connection) to transport
    }

    @Test
    fun listDecodesItemsNewestFirstWithUnreadCount() = runTest {
        val (api, transport) = apiWith(
            """{"jsonrpc":"2.0","id":1,"result":{"items":[{"session_id":"s2","job_id":"j2","job_name":"Morning","delivered_at":2000.5,"preview":"Second","unread":true,"running":false},{"session_id":"s1","job_id":"j1","job_name":"Nightly","delivered_at":1000.0,"preview":"First","unread":false,"running":true}],"unread_count":3}}""",
        )
        val inbox = api.list()
        assertEquals(3, inbox.unreadCount)
        assertEquals(listOf("s2", "s1"), inbox.items.map { it.sessionId })
        val first = inbox.items[0]
        assertEquals("j2", first.jobId)
        assertEquals("Morning", first.jobName)
        assertEquals(2000.5, first.deliveredAt)
        assertEquals("Second", first.preview)
        assertTrue(first.unread)
        assertFalse(first.running)
        val second = inbox.items[1]
        assertTrue(second.running)
        assertFalse(second.unread)
        val sent = Json.parseToJsonElement(transport.sent.single()) as JsonObject
        assertEquals("inbox.list", sent["method"]?.toString()?.trim('"'))
        val params = sent["params"] as JsonObject
        assertEquals("200", params["limit"].toString())
    }

    @Test
    fun listEmptyGateway() = runTest {
        val (api, _) = apiWith(
            """{"jsonrpc":"2.0","id":1,"result":{"items":[],"unread_count":0}}""",
        )
        val inbox = api.list()
        assertEquals(emptyList(), inbox.items)
        assertEquals(0, inbox.unreadCount)
    }

    @Test
    fun listCountsUnreadFromItemsWhenCountMissing() = runTest {
        val (api, _) = apiWith(
            """{"jsonrpc":"2.0","id":1,"result":{"items":[{"session_id":"s1","unread":true},{"session_id":"s2","unread":false}]}}""",
        )
        val inbox = api.list()
        assertEquals(1, inbox.unreadCount)
    }

    @Test
    fun listToleratesExtraAndMissingFields() = runTest {
        val (api, _) = apiWith(
            """{"jsonrpc":"2.0","id":1,"result":{"items":[{"session_id":"s1","job_id":"j1","extra":"x","unread":1}],"unread_count":1,"surprise":true}}""",
        )
        val inbox = api.list()
        assertEquals(1, inbox.items.size)
        assertTrue(inbox.items[0].unread)
        assertEquals(null, inbox.items[0].deliveredAt)
        assertEquals("", inbox.items[0].preview)
    }

    @Test
    fun listSkipsRowsWithoutSessionAndDuplicates() = runTest {
        val (api, _) = apiWith(
            """{"jsonrpc":"2.0","id":1,"result":{"items":[{"job_id":"j"},{"session_id":"s1"},{"session_id":"s1","job_name":"Again"}],"unread_count":0}}""",
        )
        val inbox = api.list()
        assertEquals(listOf("s1"), inbox.items.map { it.sessionId })
    }

    @Test
    fun listMethodNotFoundDegrades() = runTest {
        val (api, _) = apiWith(
            """{"jsonrpc":"2.0","id":1,"error":{"code":-32601,"message":"Method not found"}}""",
        )
        val error = assertFailsWith<RpcException> { api.list() }
        assertEquals(-32601, error.code)
        assertTrue(NativeInboxApi.unsupported(error))
    }

    @Test
    fun unsupportedOnlyForMethodNotFoundOrPermissionDenied() {
        assertTrue(NativeInboxApi.unsupported(RpcException(-32601, "Method not found")))
        assertTrue(NativeInboxApi.unsupported(buildJsonObject {
            put("code", -32000)
        }.let { RpcException(-32000, "permission_denied") }))
        assertFalse(NativeInboxApi.unsupported(RpcException(-32000, "boom")))
        assertFalse(NativeInboxApi.unsupported(IllegalStateException("boom")))
    }

    @Test
    fun setReadSendsPayloadAndReadsReply() = runTest {
        val (api, transport) = apiWith(
            """{"jsonrpc":"2.0","id":1,"result":{"session_id":"s1","unread":false}}""",
        )
        val unread = api.setRead("s1", read = true)
        assertFalse(unread)
        val sent = Json.parseToJsonElement(transport.sent.single()) as JsonObject
        assertEquals("inbox.read", sent["method"]?.toString()?.trim('"'))
        val params = sent["params"] as JsonObject
        assertEquals("\"s1\"", params["session_id"].toString())
        assertEquals("true", params["read"].toString())
    }

    @Test
    fun setReadUnreadReplyAndMissingReply() = runTest {
        val (api, _) = apiWith(
            """{"jsonrpc":"2.0","id":1,"result":{"session_id":"s1","unread":true}}""",
            """{"jsonrpc":"2.0","id":2,"result":{}}""",
        )
        assertTrue(api.setRead("s1", read = false))
        // No unread in the reply: the requested state is what the gateway now holds.
        assertFalse(api.setRead("s1", read = true))
    }
}
