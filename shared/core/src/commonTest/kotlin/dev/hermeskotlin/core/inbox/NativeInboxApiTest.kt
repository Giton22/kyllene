package dev.hermeskotlin.core.inbox

import dev.hermeskotlin.core.rpc.FakeGateway
import dev.hermeskotlin.core.rpc.RpcException
import dev.hermeskotlin.core.rpc.isCall
import dev.hermeskotlin.core.rpc.param
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class NativeInboxApiTest {

    /** A gateway that answers `inbox.list` and `inbox.read` with [answer]; every call is in `fake.sent`. */
    private suspend fun TestScope.api(answer: (FakeGateway.Call) -> String?): Pair<NativeInboxApi, FakeGateway> {
        val fake = FakeGateway(backgroundScope)
        fake.answer = answer
        return NativeInboxApi(fake.start()) to fake
    }

    private fun item(session: String, at: Double, unread: Boolean = false, running: Boolean = false, name: String = "Morning briefing") =
        """{"session_id":"$session","job_id":"job-$session","job_name":"$name","delivered_at":$at,"preview":"Rain later.","unread":$unread,"running":$running}"""

    @Test
    fun theListIsAskedForAndKeepsTheGatewaysOrderWithItsReadState() = runTest {
        val (api, fake) = api { call ->
            if (call.method == "inbox.list") {
                """{"items":[${item("new", 300.5, unread = true)},${item("live", 200.0, running = true)},${item("old", 100.0)}],"unread_count":4}"""
            } else null
        }
        val inbox = api.list(limit = 50)
        assertEquals("50", fake.sent("inbox.list").single().param("limit"))
        assertEquals(listOf("new", "live", "old"), inbox.items.map { it.sessionId })
        // The gateway counts every unread run, not just the ones listed.
        assertEquals(4, inbox.unreadCount)
        val newest = inbox.items.first()
        assertEquals("Morning briefing", newest.title)
        assertEquals("job-new", newest.jobId)
        assertEquals(300.5, newest.deliveredAt)
        assertEquals("Rain later.", newest.preview)
        assertTrue(newest.unread)
        assertFalse(newest.running)
        assertTrue(inbox.items[1].running)
        assertFalse(inbox.items[2].unread)
    }

    @Test
    fun anEmptyInboxIsEmptyNotAnError() = runTest {
        val (api, _) = api { """{"items":[],"unread_count":0}""" }
        assertEquals(NativeInbox(), api.list())
    }

    @Test
    fun missingAndNullFieldsAreReadAsEmptyAndRowsWithoutASessionAreLeftOut() = runTest {
        val (api, _) = api {
            """{"items":[
                {"session_id":"a","job_id":"j1","job_name":null,"delivered_at":null,"preview":null,"unread":null},
                {"session_id":"b"},
                {"job_id":"j2","job_name":"No session"},
                {"session_id":"","job_name":"Blank session"},
                {"session_id":"a","job_name":"Listed twice"},
                "junk",
                {"session_id":"c","job_name":"Counted","delivered_at":"soon","unread":1,"running":0}
            ]}"""
        }
        val inbox = api.list()
        assertEquals(listOf("a", "b", "c"), inbox.items.map { it.sessionId }.sorted())
        val a = inbox.items.first { it.sessionId == "a" }
        // With no name it is called by its job's id; with neither, by the start of its text.
        assertEquals("j1", a.title)
        assertNull(a.deliveredAt)
        assertEquals("", a.preview)
        assertFalse(a.unread)
        assertFalse(a.running)
        assertEquals("", inbox.items.first { it.sessionId == "b" }.title)
        // A flag a SQLite-backed gateway sends as 0 or 1 still reads; a time that isn't a number is no time.
        val c = inbox.items.first { it.sessionId == "c" }
        assertTrue(c.unread)
        assertFalse(c.running)
        assertNull(c.deliveredAt)
        // Without a count of its own, the unread rows listed are the count.
        assertEquals(1, inbox.unreadCount)
    }

    @Test
    fun aReplyThatIsNotAnObjectIsAnErrorNotAnEmptyInbox() = runTest {
        val (api, _) = api { "[]" }
        assertFailsWith<RpcException> { api.list() }
    }

    @Test
    fun markingReadSendsTheSessionAndTheStateAndGivesBackWhatTheGatewayHolds() = runTest {
        val (api, fake) = api { call ->
            if (call.method == "inbox.read") """{"session_id":"${call.param("session_id")}","unread":${call.param("read") != "true"}}""" else null
        }
        assertFalse(api.setRead("run-1", read = true))
        assertTrue(api.setRead("run-1", read = false))
        val calls = fake.sent("inbox.read").map { it["params"] as JsonObject }
        assertEquals(listOf("run-1", "run-1"), calls.map { (it["session_id"] as JsonPrimitive).content })
        assertEquals(listOf(true, false), calls.map { (it["read"] as JsonPrimitive).booleanOrNull })
    }

    @Test
    fun aReadWhoseReplyHasNoStateIsHeldAsAskedFor() = runTest {
        val (api, _) = api { "{}" }
        assertFalse(api.setRead("run-1", read = true))
        assertTrue(api.setRead("run-1", read = false))
    }

    @Test
    fun aGatewayWithoutTheCallIsUnsupportedAndOneThatFailedIsNot() = runTest {
        val (api, _) = api { call -> if (call.method == "inbox.list") "error:-32601" else "error:5000:boom" }
        val missing = assertFailsWith<RpcException> { api.list() }
        assertTrue(NativeInboxApi.unsupported(missing))
        val failed = assertFailsWith<RpcException> { api.setRead("run-1", read = true) }
        assertFalse(NativeInboxApi.unsupported(failed))
        assertFalse(NativeInboxApi.unsupported(IllegalStateException("closed")))
    }

    @Test
    fun aLoginThatMayNotReadSessionsIsUnsupportedToo() = runTest {
        val (api, _) = api { "error:4003:permission_denied" }
        assertTrue(NativeInboxApi.unsupported(assertFailsWith<RpcException> { api.list() }))
    }

    @Test
    fun withoutAConnectionNothingIsAsked() = runTest {
        val fake = FakeGateway(backgroundScope)
        val api = NativeInboxApi(fake.connection)
        assertFailsWith<RpcException> { api.list() }
        assertTrue(fake.sent.none { it.isCall("inbox.list") })
    }
}
