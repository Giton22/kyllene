package dev.hermeskotlin.core.inbox

import dev.hermeskotlin.core.gateway.GatewayRepository
import dev.hermeskotlin.core.gateway.GatewayUrl
import dev.hermeskotlin.core.gateway.SavedGateway
import dev.hermeskotlin.core.rpc.FakeGateway
import dev.hermeskotlin.core.settings.SettingsStore
import dev.hermeskotlin.core.storage.InMemoryKeyValueStore
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class NativeInboxWatcherTest {
    private val gateway = SavedGateway("https://hermes.example.ts.net")
    private val url = gateway.gatewayUrl
    private class FakeNotifier : NativeInboxNotifier {
        override val available = true
        val posted = mutableListOf<String>()
        val summaries = mutableListOf<Int>()
        val cancelled = mutableListOf<String>()
        override fun post(gateway: GatewayUrl, item: NativeInboxItem) { posted += item.sessionId }
        override fun postSummary(gateway: GatewayUrl, count: Int) { summaries += count }
        override fun cancel(gateway: GatewayUrl, sessionId: String) { cancelled += sessionId }
        var summaryCancelled = 0
        var cancelAllCalls = 0
        override fun cancelSummary(gateway: GatewayUrl) { summaryCancelled++ }
        override fun cancelAll() { cancelAllCalls++ }
    }
    private fun item(session: String, at: Double, unread: Boolean = true, running: Boolean = false) =
        """{"session_id":"$session","job_id":"job-$session","job_name":"Job $session","delivered_at":$at,"preview":"Preview $session","unread":$unread,"running":$running}"""
    private fun listJson(items: List<String>) = """{"items":[${items.joinToString(",")}],"unread_count":${items.size}}"""
    private suspend fun TestScope.setup(notify: Boolean = true, store: InMemoryKeyValueStore = InMemoryKeyValueStore(), answer: (FakeGateway.Call) -> String?): Triple<NativeInboxWatcher, FakeNotifier, FakeGateway> {
        val fake = FakeGateway(backgroundScope)
        fake.ready = { FakeGateway.QUIET_READY }
        fake.answer = answer
        val connection = fake.start()
        val settings = SettingsStore(InMemoryKeyValueStore(), backgroundScope)
        settings.update { it.copy(notifyGatewayInbox = notify) }
        val gateways = GatewayRepository(InMemoryKeyValueStore())
        gateways.save(gateway)
        val notifier = FakeNotifier()
        val watcher = NativeInboxWatcher(NativeInboxApi(connection), connection, settings, gateways, store, notifier, backgroundScope, pollMs = 60_000L)
        return Triple(watcher, notifier, fake)
    }
    @Test fun baselineIsSilentThenNewItemNotifies() = runTest {
        var items = listJson(listOf(item("a", 100.0)))
        val (watcher, notifier, _) = setup { call -> if (call.method == "inbox.list") items else null }
        watcher.runPass(url)
        assertEquals(emptyList(), notifier.posted)
        items = listJson(listOf(item("b", 200.0), item("a", 100.0)))
        watcher.runPass(url)
        assertEquals(listOf("b"), notifier.posted)
        watcher.runPass(url)
        assertEquals(listOf("b"), notifier.posted)
    }
    @Test fun emptyBaselineThenFirstItemNotifies() = runTest {
        var items = listJson(emptyList())
        val (watcher, notifier, _) = setup { call -> if (call.method == "inbox.list") items else null }
        watcher.runPass(url)
        items = listJson(listOf(item("first", 100.0)))
        watcher.runPass(url)
        assertEquals(listOf("first"), notifier.posted)
    }
    @Test fun runningItemNotifiesOnlyWhenFinished() = runTest {
        var items = listJson(emptyList())
        val (watcher, notifier, _) = setup { call -> if (call.method == "inbox.list") items else null }
        watcher.runPass(url)
        items = listJson(listOf(item("run", 100.0, unread = false, running = true)))
        watcher.runPass(url)
        assertEquals(emptyList(), notifier.posted)
        items = listJson(listOf(item("run", 200.0, unread = true, running = false)))
        watcher.runPass(url)
        assertEquals(listOf("run"), notifier.posted)
    }
    @Test fun readItemCancelsItsNotification() = runTest {
        var items = listJson(emptyList())
        val (watcher, notifier, _) = setup { call -> if (call.method == "inbox.list") items else null }
        watcher.runPass(url)
        items = listJson(listOf(item("x", 100.0)))
        watcher.runPass(url)
        assertEquals(listOf("x"), notifier.posted)
        items = listJson(listOf(item("x", 100.0, unread = false)))
        watcher.runPass(url)
        assertTrue("x" in notifier.cancelled)
        assertEquals(listOf("x"), notifier.posted)
    }
    @Test fun dedupSurvivesRestartWithSameStore() = runTest {
        val store = InMemoryKeyValueStore()
        var items = listJson(emptyList())
        val (w1, n1, _) = setup(store = store) { call -> if (call.method == "inbox.list") items else null }
        w1.runPass(url)
        items = listJson(listOf(item("y", 100.0)))
        w1.runPass(url)
        assertEquals(listOf("y"), n1.posted)
        val (w2, n2, _) = setup(store = store) { call -> if (call.method == "inbox.list") items else null }
        w2.runPass(url)
        assertEquals(emptyList(), n2.posted)
    }
    @Test fun stormCapsAtFivePlusSummary() = runTest {
        var items = listJson(emptyList())
        val (watcher, notifier, _) = setup { call -> if (call.method == "inbox.list") items else null }
        watcher.runPass(url)
        items = listJson((1..7).map { item("s$it", 100.0 + it) })
        watcher.runPass(url)
        assertEquals(5, notifier.posted.size)
        assertEquals(listOf(2), notifier.summaries)
    }
    @Test fun transientFailureDoesNotBaseline() = runTest {
        var fail = true
        var items = listJson(listOf(item("z", 100.0)))
        val (watcher, notifier, _) = setup { call -> if (call.method == "inbox.list") { if (fail) call.error(-32000) else items } else null }
        watcher.runPass(url)
        fail = false
        watcher.runPass(url)
        assertEquals(emptyList(), notifier.posted)
        items = listJson(listOf(item("z2", 200.0), item("z", 100.0)))
        watcher.runPass(url)
        assertEquals(listOf("z2"), notifier.posted)
    }
    @Test fun unsupportedStopsPolling() = runTest {
        val (watcher, notifier, _) = setup { call -> if (call.method == "inbox.list") call.error(-32601) else null }
        watcher.runPass(url)
        watcher.runPass(url)
        assertEquals(emptyList(), notifier.posted)
    }
    @Test fun summaryCancelledWhenAllReadNotWhileUnreadRemains() = runTest {
        var items = listJson(emptyList())
        val (watcher, notifier, _) = setup { call -> if (call.method == "inbox.list") items else null }
        watcher.runPass(url)
        items = listJson((1..7).map { item("s$it", 100.0 + it) })
        watcher.runPass(url)
        assertEquals(listOf(2), notifier.summaries)
        val before = notifier.summaryCancelled
        items = listJson(listOf(item("s7", 107.0)))
        watcher.runPass(url)
        assertEquals(before, notifier.summaryCancelled)
        items = listJson(listOf(item("s7", 107.0, unread = false)))
        watcher.runPass(url)
        assertEquals(before + 1, notifier.summaryCancelled)
    }
    @Test fun turningOffCancelsAllAndStopsPolling() = runTest {
        var items = listJson(emptyList())
        val fake = FakeGateway(backgroundScope)
        fake.ready = { FakeGateway.QUIET_READY }
        fake.answer = { call -> if (call.method == "inbox.list") items else null }
        val connection = fake.start()
        val settings = SettingsStore(InMemoryKeyValueStore(), backgroundScope)
        settings.update { it.copy(notifyGatewayInbox = true) }
        val gateways = GatewayRepository(InMemoryKeyValueStore())
        gateways.save(gateway)
        val notifier = FakeNotifier()
        val watcher = NativeInboxWatcher(NativeInboxApi(connection), connection, settings, gateways, InMemoryKeyValueStore(), notifier, backgroundScope, pollMs = 60_000L)
        watcher.start()
        testScheduler.runCurrent(); testScheduler.advanceTimeBy(5000); testScheduler.runCurrent()
        val callsWhenOn = fake.sent("inbox.list").size
        assertTrue(callsWhenOn > 0)
        settings.update { it.copy(notifyGatewayInbox = false) }
        testScheduler.runCurrent(); testScheduler.advanceTimeBy(5000); testScheduler.runCurrent()
        assertTrue(notifier.cancelAllCalls >= 1, "cancelAllCalls=${notifier.cancelAllCalls}")
        val callsWhenOff = fake.sent("inbox.list").size
        testScheduler.advanceTimeBy(180_000); testScheduler.runCurrent()
        assertEquals(callsWhenOff, fake.sent("inbox.list").size)
    }
    @Test fun disabledStartMakesNoListCalls() = runTest {
        val (watcher, _, fake) = setup(notify = false) { call -> if (call.method == "inbox.list") listJson(emptyList()) else null }
        watcher.start()
        testScheduler.advanceTimeBy(10_000)
        assertEquals(0, fake.sent("inbox.list").size)
    }
}
