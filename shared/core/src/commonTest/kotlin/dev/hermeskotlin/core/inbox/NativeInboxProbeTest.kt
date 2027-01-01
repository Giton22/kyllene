package dev.hermeskotlin.core.inbox

import dev.hermeskotlin.core.rpc.FakeGateway
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class NativeInboxProbeTest {
    private suspend fun TestScope.probe(answer: (FakeGateway.Call) -> String?): Pair<NativeInboxProbe, FakeGateway> {
        val fake = FakeGateway(backgroundScope)
        fake.ready = { FakeGateway.QUIET_READY }
        fake.answer = answer
        val connection = fake.start()
        return NativeInboxProbe(NativeInboxApi(connection), connection, backgroundScope) to fake
    }
    @Test fun supportedWhenGatewayAnswers() = runTest {
        val (p, _) = probe { call -> if (call.method == "inbox.list") """{"items":[],"unread_count":0}""" else null }
        testScheduler.runCurrent(); testScheduler.advanceTimeBy(5000); testScheduler.runCurrent()
        assertTrue(p.supported.value)
    }
    @Test fun unsupportedWhenMethodMissing() = runTest {
        val (p, _) = probe { call -> if (call.method == "inbox.list") call.error(-32601) else null }
        testScheduler.runCurrent(); testScheduler.advanceTimeBy(5000); testScheduler.runCurrent()
        assertFalse(p.supported.value)
    }
    @Test fun transientFailureRetriesThenStaysFalse() = runTest {
        var n = 0
        val (p, fake) = probe { call -> if (call.method == "inbox.list") { n++; call.error(-32000) } else null }
        testScheduler.runCurrent(); testScheduler.advanceTimeBy(5000); testScheduler.runCurrent()
        assertFalse(p.supported.value)
        assertEquals(3, n)
        assertEquals(3, fake.sent("inbox.list").size)
    }
    @Test fun gatewayChangeResetsPromptlyAndStaysFalseOnTransientFailure() = runTest {
        var fail = false
        val (p, fake) = probe { call -> if (call.method == "inbox.list") { if (fail) call.error(-32000) else """{"items":[],"unread_count":0}""" } else null }
        testScheduler.runCurrent(); testScheduler.advanceTimeBy(5000); testScheduler.runCurrent()
        assertTrue(p.supported.value)
        fail = true
        fake.connection.start(FakeGateway.URL2)
        testScheduler.runCurrent()
        assertFalse(p.supported.value)
        testScheduler.advanceTimeBy(5000); testScheduler.runCurrent()
        assertFalse(p.supported.value)
    }
    @Test fun reconnectToSameGatewayKeepsSupported() = runTest {
        val (p, fake) = probe { call -> if (call.method == "inbox.list") """{"items":[],"unread_count":0}""" else null }
        testScheduler.runCurrent(); testScheduler.advanceTimeBy(5000); testScheduler.runCurrent()
        assertTrue(p.supported.value)
        fake.connection.stop()
        testScheduler.runCurrent()
        assertTrue(p.supported.value)
        fake.connection.start(FakeGateway.URL)
        testScheduler.advanceTimeBy(5000); testScheduler.runCurrent()
        assertTrue(p.supported.value)
    }
    @Test fun transientThenSuccessBecomesSupported() = runTest {
        var n = 0
        val (p, _) = probe { call -> if (call.method == "inbox.list") { n++; if (n < 3) call.error(-32000) else """{"items":[],"unread_count":0}""" } else null }
        testScheduler.runCurrent(); testScheduler.advanceTimeBy(5000); testScheduler.runCurrent()
        assertTrue(p.supported.value)
    }
}
