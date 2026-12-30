package dev.hermeskotlin.core.chat

import dev.hermeskotlin.core.profiles.ProfileStore
import dev.hermeskotlin.core.rpc.FakeGateway
import dev.hermeskotlin.core.rpc.FakeTransport
import dev.hermeskotlin.core.rpc.event
import dev.hermeskotlin.core.rpc.json
import dev.hermeskotlin.core.sessions.ActiveSessions
import dev.hermeskotlin.core.sessions.SessionsApi
import dev.hermeskotlin.core.storage.InMemoryKeyValueStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals

class AttentionTrackerTest {

    private val url = FakeGateway.URL

    /** The rows `session.active_list` answers with, as `stored id to status`. */
    private var live: Map<String, String> = emptyMap()
    private var holdResume = false

    /** Resumes `stored-N` as runtime `rtN` and lists [live]; everything else answers `{}`. */
    private suspend fun TestScope.setup(scope: CoroutineScope, reconnects: Boolean = false): Triple<ChatHost, AttentionTracker, FakeTransport> {
        val gateway = FakeGateway(scope, reconnects).apply {
            ready = { FakeGateway.QUIET_READY }
            http = { json("""{"messages":[]}""") }
            answer = { call ->
                when (call.method) {
                    "session.resume" -> if (holdResume) null else
                        """{"session_id":"rt${call.param("session_id").orEmpty().removePrefix("stored-")}","running":true}"""
                    "session.active_list" -> live.entries.joinToString(",", """{"sessions":[""", "]}") { (key, status) ->
                        """{"id":"live-$key","session_key":"$key","status":"$status"}"""
                    }
                    else -> "{}"
                }
            }
        }
        val connection = gateway.start()
        val host = ChatHost(connection, SessionsApi(gateway.client), scope)
        val clock = { testScheduler.currentTime + 1 }
        val active = ActiveSessions(connection, scope, clock = clock)
        return Triple(host, AttentionTracker(connection, host, active, scope, clock), gateway.socket)
    }

    private fun approval(id: String, runtimeId: String) =
        """{"jsonrpc":"2.0","id":"$id","method":"approval","params":{"session_id":"$runtimeId","command":"rm -rf build","choices":["once","deny"]}}"""

    @Test
    fun aChatLeftWaitingStaysMarkedAfterOpeningAnother() = runTest {
        val (host, tracker, transport) = setup(backgroundScope)
        host.open(url, "stored-1", null).state.first { it.runtimeSessionId == "rt1" }

        transport.push(approval("srq-1", "rt1"))
        assertEquals(mapOf("stored-1" to Waiting.Approval), tracker.waiting.first { it.isNotEmpty() })

        host.open(url, "stored-2", null).state.first { it.runtimeSessionId == "rt2" }
        assertEquals(mapOf("stored-1" to Waiting.Approval), tracker.waiting.first { "stored-1" in it })
    }

    @Test
    fun aWithdrawnRequestOrAFinishedTurnClearsIt() = runTest {
        val (host, tracker, transport) = setup(backgroundScope)
        host.open(url, "stored-1", null).state.first { it.runtimeSessionId == "rt1" }
        host.open(url, "stored-2", null).state.first { it.runtimeSessionId == "rt2" }

        transport.push(approval("srq-1", "rt1"))
        tracker.waiting.first { "stored-1" in it }
        transport.push(event("request.cancel", "rt1", """{"id":"srq-1"}"""))
        tracker.waiting.first { it.isEmpty() }

        transport.push(approval("srq-2", "rt1"))
        tracker.waiting.first { "stored-1" in it }
        transport.push(event("message.complete", "rt1", """{"text":"done","status":"complete"}"""))
        tracker.waiting.first { it.isEmpty() }
    }

    @Test
    fun aChatStopsRunningWhenItsTurnEndsEvenAfterLeavingIt() = runTest {
        val (host, tracker, transport) = setup(backgroundScope)
        // The resume says a turn is running (see serve).
        host.open(url, "stored-1", null).state.first { it.runtimeSessionId == "rt1" }
        tracker.running.first { it["stored-1"] == true }

        host.open(url, "stored-2", null).state.first { it.runtimeSessionId == "rt2" }
        assertEquals(true, tracker.running.value["stored-1"])

        transport.push(event("message.complete", "rt1", """{"text":"done","status":"complete"}"""))
        tracker.running.first { it["stored-1"] == false }

        transport.push(event("message.start", "rt1"))
        tracker.running.first { it["stored-1"] == true }
    }

    @Test
    fun aCopiedProfilesChatRunsAndWaitsInItsOwnProfileOnly() = runTest {
        val (_, tracker, _) = setup(backgroundScope)
        val asks = InputRequest.parse("srq-1", "approval", Json.parseToJsonElement("""{"command":"make","choices":["once","deny"]}""").jsonObject)!!
        tracker.watched("theirs", "same", running = true, openRequests = listOf(asks), profile = "research")
        tracker.watched("ours", "same", running = false, openRequests = emptyList(), profile = null)
        val launch = MutableStateFlow("default")

        assertEquals(ProfileAttention(mapOf("same" to true), mapOf("same" to Waiting.Approval)), tracker.of("research", launch).first())
        assertEquals(ProfileAttention(mapOf("same" to false)), tracker.of("default", launch).first())
        // The launch profile's sessions come with no name, whichever that is.
        launch.value = "lab"
        assertEquals(ProfileAttention(mapOf("same" to false)), tracker.of("lab", launch).first())
        assertEquals(ProfileAttention(), tracker.of("default", launch).first())
    }

    @Test
    fun aSessionNobodySaysTheProfileOfCountsForEach() = runTest {
        val (_, tracker, _) = setup(backgroundScope)
        tracker.watched("somebodys", "same", running = true, openRequests = emptyList(), profileKnown = false)
        val launch = MutableStateFlow("default")
        assertEquals(mapOf("same" to true), tracker.of("default", launch).first().running)
        assertEquals(mapOf("same" to true), tracker.of("research", launch).first().running)
    }

    @Test
    fun aTurnOnlyAnotherClientStartedShowsRunning() = runTest {
        live = mapOf("stored-9" to "working", "stored-8" to "idle")
        val (_, tracker, _) = setup(backgroundScope)
        assertEquals(mapOf("stored-9" to true, "stored-8" to false), tracker.running.first { it.isNotEmpty() })
    }

    @Test
    fun aChatWhoseAgentIsStillBuildingIsNotRunning() = runTest {
        // A cold `session.resume` (a chat opened on Desktop, a bot chat watched) builds the agent at once: no turn.
        live = mapOf("stored-9" to "starting", "stored-8" to "waiting")
        val (_, tracker, _) = setup(backgroundScope)
        assertEquals(mapOf("stored-9" to false, "stored-8" to true), tracker.running.first { it.isNotEmpty() })
    }

    @Test
    fun aWaitingChatWhoseRequestThisPhoneNeverSawIsUnknown() = runTest {
        live = mapOf("stored-9" to "waiting")
        val (_, tracker, _) = setup(backgroundScope)
        assertEquals(mapOf("stored-9" to Waiting.Unknown), tracker.waiting.first { it.isNotEmpty() })
    }

    @Test
    fun aNewEmptySnapshotClearsBothAttentionMapsInTheSameUpdate() = runTest {
        live = mapOf("stored-9" to "waiting")
        val (_, tracker, _) = setup(backgroundScope)
        backgroundScope.launch { tracker.liveAttention.collect {} }
        val waiting = tracker.liveAttention.first { it.sessions.rows.isNotEmpty() }
        assertEquals(mapOf("stored-9" to true), waiting.running)
        assertEquals(mapOf("stored-9" to Waiting.Unknown), waiting.waiting)

        live = emptyMap()
        val done = tracker.liveAttention.first { it.sessions.askedAtMillis > waiting.sessions.askedAtMillis }
        assertEquals(emptyMap<String, Boolean>(), done.running)
        assertEquals(emptyMap<String, Waiting>(), done.waiting)
    }

    @Test
    fun aDetachedChatCannotOverrideTheFirstAnswerOnTheNewSocket() = runTest {
        live = mapOf("stored-1" to "working")
        val (host, tracker, transport) = setup(backgroundScope, reconnects = true)
        val chat = host.open(url, "stored-1", null)
        chat.state.first { it.runtimeSessionId == "rt1" && it.running }
        backgroundScope.launch { tracker.liveAttention.collect {} }
        val old = tracker.liveAttention.first { it.sessions.rows.isNotEmpty() && it.running["stored-1"] == true }

        holdResume = true
        live = emptyMap()
        transport.serverClose(1006, "gone")
        val first = tracker.liveAttention.first { it.sessions.askedAtMillis > old.sessions.askedAtMillis }

        assertEquals(true, chat.state.value.running)
        assertEquals(false, first.running["stored-1"])
        assertEquals(emptyMap<String, Waiting>(), first.waiting)
    }

    @Test
    fun aRequestThisPhoneSawKeepsItsKind() = runTest {
        val (host, tracker, transport) = setup(backgroundScope)
        host.open(url, "stored-1", null).state.first { it.runtimeSessionId == "rt1" }
        host.open(url, "stored-2", null).state.first { it.runtimeSessionId == "rt2" }
        live = mapOf("stored-1" to "waiting")
        transport.push(approval("srq-1", "rt1"))
        val collector = backgroundScope.launch { tracker.waiting.collect {} }
        advanceTimeBy(10_001)
        runCurrent()
        assertEquals(Waiting.Approval, tracker.waiting.value["stored-1"])
        collector.cancel()
    }

    @Test
    fun theNewestRequestSaysWhatAChatWaitsFor() = runTest {
        val (host, tracker, transport) = setup(backgroundScope)
        host.open(url, "stored-1", null).state.first { it.runtimeSessionId == "rt1" }
        host.open(url, "stored-2", null).state.first { it.runtimeSessionId == "rt2" }
        live = mapOf("stored-1" to "waiting")
        val collector = backgroundScope.launch { tracker.waiting.collect {} }
        // Desktop answers the approval (no word of that reaches this phone); the agent then asks for a password.
        transport.push(approval("srq-1", "rt1"))
        runCurrent()
        transport.push("""{"jsonrpc":"2.0","id":"srq-2","method":"sudo","params":{"session_id":"rt1","command":"apt update"}}""")
        advanceTimeBy(10_001)
        runCurrent()
        assertEquals(Waiting.Input, tracker.waiting.value["stored-1"])
        collector.cancel()
    }

    @Test
    fun aNewerAnswerBeatsATurnEndThisPhoneMissed() = runTest {
        val (host, tracker, _) = setup(backgroundScope)
        // The resume says a turn is running (see serve); the phone then leaves the chat.
        host.open(url, "stored-1", null).state.first { it.runtimeSessionId == "rt1" }
        host.open(url, "stored-2", null).state.first { it.runtimeSessionId == "rt2" }
        val collector = backgroundScope.launch { tracker.running.collect {} }
        runCurrent()
        assertEquals(true, tracker.running.value["stored-1"])

        // Its `message.complete` never came (the socket was elsewhere); the gateway now lists it idle.
        live = mapOf("stored-1" to "idle")
        advanceTimeBy(10_001)
        runCurrent()
        assertEquals(false, tracker.running.value["stored-1"])
        collector.cancel()
    }

    @Test
    fun switchingBetweenRunningChatsInNamedProfileOnSessionAuthorityKeepsBothRunning() = runTest {
        val gateway = FakeGateway(backgroundScope, reconnects = false).apply {
            ready = { """{"jsonrpc":"2.0","method":"event","params":{"type":"gateway.ready","payload":{"session_authority":true}}}""" }
            http = { json("""{"messages":[]}""") }
            answer = { call ->
                when (call.method) {
                    "session.resume" -> {
                        val id = call.param("session_id").orEmpty()
                        """{"session_id":"$id","stored_session_id":"$id","running":true}"""
                    }
                    "session.active_list" -> when (call.param("profile")) {
                        "work" -> """{"sessions":[""" +
                            """{"id":"stored-1","session_key":"stored-1","status":"working"},""" +
                            """{"id":"stored-2","session_key":"stored-2","status":"working"}]}"""
                        else -> """{"sessions":[]}"""
                    }
                    else -> "{}"
                }
            }
        }
        val connection = gateway.start()
        val profiles = ProfileStore(InMemoryKeyValueStore()).apply { set(url, "work") }
        val clock = { testScheduler.currentTime + 1 }
        val active = ActiveSessions(connection, backgroundScope, clock = clock, profiles = profiles)
        val host = ChatHost(connection, SessionsApi(gateway.client), backgroundScope, active = active)
        val tracker = AttentionTracker(connection, host, active, backgroundScope, clock)
        val collector = backgroundScope.launch { tracker.running.collect {} }

        host.open(url, "stored-1", null, profile = "work").state.first { it.runtimeSessionId == "stored-1" }
        host.open(url, "stored-2", null, profile = "work").state.first { it.runtimeSessionId == "stored-2" }
        advanceTimeBy(10_001)
        runCurrent()

        assertEquals(true, tracker.running.value["stored-1"])
        assertEquals(true, tracker.running.value["stored-2"])
        collector.cancel()
    }

    @Test
    fun partialProfileFailureDoesNotResurrectCompletedTurnOrClearUnpolledRunningTurn() = runTest {
        var workFails = false
        val gateway = FakeGateway(backgroundScope, reconnects = false).apply {
            ready = { """{"jsonrpc":"2.0","method":"event","params":{"type":"gateway.ready","payload":{"session_authority":true}}}""" }
            http = { json("""{"messages":[]}""") }
            answer = { call ->
                when (call.method) {
                    "session.resume" -> {
                        val id = call.param("session_id").orEmpty()
                        """{"session_id":"$id","stored_session_id":"$id","running":true}"""
                    }
                    "session.active_list" -> when (call.param("profile")) {
                        "work" -> if (workFails) call.error(5000, "store unavailable") else {
                            """{"sessions":[{"id":"stored-1","session_key":"stored-1","status":"working"}]}"""
                        }
                        else -> """{"sessions":[]}"""
                    }
                    else -> "{}"
                }
            }
        }
        val connection = gateway.start()
        val profiles = ProfileStore(InMemoryKeyValueStore()).apply { set(url, "work") }
        val clock = { testScheduler.currentTime + 1 }
        val active = ActiveSessions(connection, backgroundScope, clock = clock, profiles = profiles)
        val host = ChatHost(connection, SessionsApi(gateway.client), backgroundScope, active = active)
        val tracker = AttentionTracker(connection, host, active, backgroundScope, clock)
        val collector = backgroundScope.launch { tracker.running.collect {} }

        host.open(url, "stored-1", null, profile = "work").state.first { it.runtimeSessionId == "stored-1" }
        active.live.first { "stored-1" in it.statuses }
        assertEquals(true, tracker.running.value["stored-1"])

        // Turn ends locally via WS event, then the next poll succeeds for launch (null) while "work" fails transiently.
        advanceTimeBy(1_000)
        gateway.socket.push(event("message.complete", "stored-1", """{"text":"done"}"""))
        runCurrent()
        assertEquals(false, tracker.running.value["stored-1"])

        workFails = true
        advanceTimeBy(10_001)
        runCurrent()
        // Stale cached "working" row from the earlier "work" poll must NOT resurrect Running.
        assertEquals(false, tracker.running.value["stored-1"])
        collector.cancel()
    }
}
