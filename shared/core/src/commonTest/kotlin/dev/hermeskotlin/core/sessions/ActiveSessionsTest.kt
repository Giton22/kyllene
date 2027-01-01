package dev.hermeskotlin.core.sessions

import dev.hermeskotlin.core.connection.ConnectionState
import dev.hermeskotlin.core.profiles.ProfileStore
import dev.hermeskotlin.core.profiles.ProfilesApi
import dev.hermeskotlin.core.rpc.FakeGateway
import dev.hermeskotlin.core.rpc.event
import dev.hermeskotlin.core.rpc.json
import dev.hermeskotlin.core.storage.InMemoryKeyValueStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class ActiveSessionsTest {

    private class Gateway(private val fake: FakeGateway) {
        /** What `session.active_list` answers next: a result object, or an `"error":{…}` member. */
        var answer: String = """{"sessions":[]}"""
        var asked = 0
        val transport get() = fake.socket
        val connection get() = fake.connection
    }

    private fun row(key: String, status: String) =
        """{"id":"rt-$key","session_key":"$key","status":"$status","title":"","preview":"","current":false}"""

    private suspend fun connect(scope: CoroutineScope, reconnects: Boolean = false): Gateway {
        val fake = FakeGateway(scope, reconnects).apply { ready = { FakeGateway.QUIET_READY } }
        val gateway = Gateway(fake)
        fake.answer = { call ->
            if (call.method != "session.active_list") {
                "{}"
            } else {
                gateway.asked++
                gateway.answer.takeIf { it.startsWith(""""error"""") }?.let { """{"jsonrpc":"2.0","id":${call.id},$it}""" } ?: gateway.answer
            }
        }
        fake.start()
        return gateway
    }

    private fun TestScope.active(gateway: Gateway) =
        ActiveSessions(gateway.connection, backgroundScope, pollMs = 10_000, settleMs = 500, clock = { testScheduler.currentTime + 1 })


    @Test
    fun eachStatusMapsByStoredId() = runTest {
        val gateway = connect(backgroundScope)
        gateway.answer = """{"sessions":[${row("a", "working")},${row("b", "waiting")},${row("c", "starting")},${row("d", "idle")},${row("e", "streaming")},${row("f", "resuming")},${row("g", "sleeping")}]}"""
        val live = active(gateway).live.first { it.statuses.isNotEmpty() }
        assertEquals(
            mapOf(
                "a" to LiveStatus.Working, "b" to LiveStatus.Waiting, "c" to LiveStatus.Starting, "d" to LiveStatus.Idle,
                "e" to LiveStatus.Working, "f" to LiveStatus.Working, "g" to LiveStatus.Idle,
            ),
            live.statuses,
        )
    }

    @Test
    fun itAsksAgainOnEachIntervalAndStopsWhenNothingCollects() = runTest {
        val gateway = connect(backgroundScope)
        gateway.answer = """{"sessions":[${row("a", "working")}]}"""
        val active = active(gateway)
        val collector = backgroundScope.launch { active.live.collect {} }
        active.live.first { it.statuses.isNotEmpty() }
        val first = gateway.asked

        gateway.answer = """{"sessions":[${row("a", "idle")}]}"""
        advanceTimeBy(10_001)
        active.live.first { it.statuses["a"] == LiveStatus.Idle }
        assertTrue(gateway.asked > first)

        collector.cancel()
        advanceTimeBy(6_000)
        val stopped = gateway.asked
        advanceTimeBy(60_000)
        runCurrent()
        assertEquals(stopped, gateway.asked)
    }

    @Test
    fun aTurnEventAsksAgainOnceEventsSettle() = runTest {
        val gateway = connect(backgroundScope)
        val active = active(gateway)
        backgroundScope.launch { active.live.collect {} }
        active.live.first { it.askedAtMillis > 0 }
        runCurrent()
        val before = gateway.asked

        gateway.answer = """{"sessions":[${row("a", "working")}]}"""
        gateway.transport.push(event("message.start"))
        gateway.transport.push(event("message.complete"))
        advanceTimeBy(600)
        active.live.first { it.statuses["a"] == LiveStatus.Working }
        assertEquals(before + 1, gateway.asked)
    }

    @Test
    fun comingBackInSightAsksAtOnceInsteadOfAtTheEndOfTheSlowWait() = runTest {
        val gateway = connect(backgroundScope)
        val active = active(gateway)
        active.inBackground = true
        backgroundScope.launch { active.live.collect {} }
        active.live.first { it.askedAtMillis > 0 }
        runCurrent()
        val before = gateway.asked

        advanceTimeBy(1_000)
        runCurrent()
        assertEquals(before, gateway.asked)
        // Something always collects now (the watcher), so nothing restarts the poll on its own.
        active.inBackground = false
        advanceTimeBy(1_000)
        runCurrent()
        assertEquals(before + 1, gateway.asked)
    }

    @Test
    fun aFailedAnswerKeepsTheLastOneAndIsAskedAgain() = runTest {
        val gateway = connect(backgroundScope)
        gateway.answer = """{"sessions":[${row("a", "working")}]}"""
        val active = active(gateway)
        backgroundScope.launch { active.live.collect {} }
        active.live.first { it.statuses.isNotEmpty() }

        gateway.answer = """"error":{"code":5000,"message":"store unavailable"}"""
        advanceTimeBy(10_001)
        runCurrent()
        val asked = gateway.asked
        advanceTimeBy(10_000)
        runCurrent()
        assertEquals(asked + 1, gateway.asked)
        assertEquals(mapOf("a" to LiveStatus.Working), active.live.value.statuses)
    }

    @Test
    fun aDroppedConnectionShowsNothingAsLive() = runTest {
        val gateway = connect(backgroundScope)
        gateway.answer = """{"sessions":[${row("a", "working")}]}"""
        val active = active(gateway)
        backgroundScope.launch { active.live.collect {} }
        active.live.first { it.statuses.isNotEmpty() }

        gateway.transport.serverClose(1006, "gone")
        assertEquals(LiveSessions(), active.live.first { it.statuses.isEmpty() })
    }

    @Test
    fun theFirstAnswerAfterReconnectBelongsToTheNewSocketEvenIfObservedLater() = runTest {
        val gateway = connect(backgroundScope, reconnects = true)
        gateway.answer = """{"sessions":[${row("old", "working")}]}"""
        val active = active(gateway)
        backgroundScope.launch { active.live.collect {} }
        val old = active.live.first { "old" in it.rows }
        val oldClient = assertIs<ConnectionState.Connected>(gateway.connection.state.value).client
        assertTrue(old.belongsTo(oldClient))

        gateway.answer = """{"sessions":[${row("new", "working")}]}"""
        gateway.transport.serverClose(1006, "gone")
        val first = active.live.first { "new" in it.rows }
        advanceTimeBy(2)
        val newClient = assertIs<ConnectionState.Connected>(gateway.connection.state.value).client

        assertEquals(2, gateway.asked)
        assertTrue(first.askedAtMillis < testScheduler.currentTime)
        assertTrue(first.belongsTo(newClient))
        assertFalse(old.belongsTo(newClient))
        assertFalse(first.belongsTo(oldClient))
    }

    @Test
    fun sessionAuthorityPollsSelectedAndWatchedProfilesAndReactsToProfileSwitch() = runTest {
        val byProfile = mutableMapOf<String?, String>(
            null to """{"sessions":[${row("launch-1", "working")}]}""",
            "work" to """{"sessions":[${row("work-1", "working")},${row("work-2", "waiting")}]}""",
            "bot-a" to """{"sessions":[${row("bot-1", "working")}]}""",
            "unserved" to "error:4001:profile_mismatch",
        )
        val fake = FakeGateway(backgroundScope, reconnects = false).apply {
            ready = { """{"jsonrpc":"2.0","method":"event","params":{"type":"gateway.ready","payload":{"session_authority":true}}}""" }
            answer = { call ->
                if (call.method == "session.active_list") byProfile[call.param("profile")] ?: """{"sessions":[]}""" else "{}"
            }
        }
        val connection = fake.start()
        val profiles = ProfileStore(InMemoryKeyValueStore())
        val active = ActiveSessions(
            connection,
            backgroundScope,
            pollMs = 10_000,
            settleMs = 500,
            clock = { testScheduler.currentTime + 1 },
            profiles = profiles,
        )
        backgroundScope.launch { active.live.collect {} }

        // Starts on the launch profile.
        val initial = active.live.first { "launch-1" in it.statuses }
        assertEquals(mapOf("launch-1" to LiveStatus.Working), initial.statuses)
        assertEquals(null, initial.rows["launch-1"]?.profile)

        // Switching to a named profile wakes the poll immediately and tags rows with that profile.
        profiles.set(FakeGateway.URL, "work")
        val withWork = active.live.first { "work-1" in it.statuses }
        assertEquals(LiveStatus.Working, withWork.statuses["work-1"])
        assertEquals(LiveStatus.Waiting, withWork.statuses["work-2"])
        assertEquals("work", withWork.rows["work-1"]?.profile)
        assertEquals(null, withWork.rows["launch-1"]?.profile)

        // Watching bot profiles adds their live sessions even if one watched profile is unserved.
        val owner = Any()
        active.watchProfiles(owner, setOf("bot-a", "unserved"))
        val withBots = active.live.first { "bot-1" in it.statuses }
        assertEquals(LiveStatus.Working, withBots.statuses["bot-1"])
        assertEquals("bot-a", withBots.rows["bot-1"]?.profile)
        assertEquals(LiveStatus.Working, withBots.statuses["work-1"])

        // Unwatching removes the profile on the next poll.
        active.unwatchProfiles(owner)
        val withoutBots = active.live.first { "bot-1" !in it.statuses }
        assertEquals(LiveStatus.Working, withoutBots.statuses["work-1"])
    }

    @Test
    fun partialTransientFailureKeepsStaleProfileAskedAtWithoutAdvancingFreshness() = runTest {
        var workFails = false
        val fake = FakeGateway(backgroundScope, reconnects = false).apply {
            ready = { """{"jsonrpc":"2.0","method":"event","params":{"type":"gateway.ready","payload":{"session_authority":true}}}""" }
            answer = { call ->
                if (call.method != "session.active_list") {
                    "{}"
                } else when (call.param("profile")) {
                    null -> """{"sessions":[${row("launch-1", "working")}]}"""
                    "work" -> if (workFails) call.error(5000, "store unavailable") else """{"sessions":[${row("work-1", "working")}]}"""
                    else -> """{"sessions":[]}"""
                }
            }
        }
        val connection = fake.start()
        val profiles = ProfileStore(InMemoryKeyValueStore()).apply { set(FakeGateway.URL, "work") }
        val active = ActiveSessions(
            connection,
            backgroundScope,
            pollMs = 10_000,
            settleMs = 500,
            clock = { testScheduler.currentTime + 1 },
            profiles = profiles,
        )
        backgroundScope.launch { active.live.collect {} }

        val first = active.live.first { "work-1" in it.statuses && "launch-1" in it.statuses }
        val workFirstAsked = first.askedAtForSession("work-1", "work")
        val launchFirstAsked = first.askedAtForSession("launch-1", null)
        assertTrue(workFirstAsked > 0)

        // Next poll: launch succeeds, work transiently fails. Work's cached row keeps its old askedAtMillis.
        workFails = true
        advanceTimeBy(10_001)
        val second = active.live.first { it.askedAtForSession("launch-1", null) > launchFirstAsked }
        assertEquals(LiveStatus.Working, second.statuses["work-1"])
        assertEquals(workFirstAsked, second.askedAtForSession("work-1", "work"))
        assertEquals(workFirstAsked, second.rows["work-1"]?.askedAtMillis)
        assertTrue(second.askedAtForSession("launch-1", null) > workFirstAsked)
    }

    @Test
    fun profileNoLongerServedDropsItsCachedRowsButBusyRefusalKeepsThem() = runTest {
        var botReply = """{"sessions":[${row("bot-1", "working")}]}"""
        val fake = FakeGateway(backgroundScope, reconnects = false).apply {
            ready = { """{"jsonrpc":"2.0","method":"event","params":{"type":"gateway.ready","payload":{"session_authority":true}}}""" }
            answer = { call ->
                if (call.method != "session.active_list") "{}"
                else if (call.param("profile") == "bot-a") botReply
                else """{"sessions":[]}"""
            }
        }
        val connection = fake.start()
        val active = ActiveSessions(connection, backgroundScope, pollMs = 10_000, settleMs = 500, clock = { testScheduler.currentTime + 1 })
        active.watchProfiles(Any(), setOf("bot-a"))
        backgroundScope.launch { active.live.collect {} }
        val first = active.live.first { "bot-1" in it.statuses }
        val firstAsked = first.askedAtForSession("bot-1", "bot-a")

        // Still starting (hot-serve): retryable, so the last answer stands with its old time.
        botReply = "error:4001:runtime_draining"
        advanceTimeBy(10_001)
        runCurrent()
        assertEquals(LiveStatus.Working, active.live.value.statuses["bot-1"])
        assertEquals(firstAsked, active.live.value.askedAtForSession("bot-1", "bot-a"))

        // No longer served (the bot was deleted): its rows go, and the profile counts as asked just now.
        botReply = "error:4001:profile_mismatch"
        advanceTimeBy(10_001)
        val gone = active.live.first { "bot-1" !in it.statuses }
        assertTrue(gone.askedAtForSession("bot-1", "bot-a") > firstAsked)
    }

    @Test
    fun legacyGatewayIgnoresProfileStoreAndWatchedProfiles() = runTest {
        val requestedProfiles = mutableListOf<String?>()
        val fake = FakeGateway(backgroundScope, reconnects = false).apply {
            ready = { FakeGateway.QUIET_READY }
            answer = { call ->
                if (call.method == "session.active_list") {
                    requestedProfiles += call.param("profile")
                    """{"sessions":[${row("a", "working")}]}"""
                } else "{}"
            }
        }
        val connection = fake.start()
        val profiles = ProfileStore(InMemoryKeyValueStore()).apply { set(FakeGateway.URL, "work") }
        val active = ActiveSessions(connection, backgroundScope, pollMs = 10_000, settleMs = 500, clock = { testScheduler.currentTime + 1 }, profiles = profiles)
        active.watchProfiles(Any(), setOf("bot-a"))
        backgroundScope.launch { active.live.collect {} }
        active.live.first { "a" in it.statuses }
        advanceTimeBy(10_001)
        runCurrent()
        assertTrue(requestedProfiles.isNotEmpty())
        assertTrue(requestedProfiles.all { it == null }, "legacy gateway must not receive profile params: $requestedProfiles")
    }

    @Test
    fun idleBacksOffActiveListPollingAndWakesImmediatelyOnReturn() = runTest {
        val gateway = connect(backgroundScope)
        val active = active(gateway)
        backgroundScope.launch { active.live.collect {} }
        active.live.first { it.askedAtMillis > 0 }
        runCurrent()
        val beforeIdle = gateway.asked

        gateway.connection.setIdle(true)
        runCurrent()
        // Going idle extends the wait without firing an extra poll; stays quiet for 115 s (vs 10 s / 30 s).
        advanceTimeBy(115_000)
        runCurrent()
        assertEquals(beforeIdle, gateway.asked)

        // Fires once after the 120 s idle interval.
        advanceTimeBy(6_000)
        runCurrent()
        assertEquals(beforeIdle + 1, gateway.asked)

        // Returning from idle asks immediately and restores the 10 s cadence.
        val beforeWake = gateway.asked
        gateway.connection.setIdle(false)
        runCurrent()
        assertEquals(beforeWake + 1, gateway.asked)
        advanceTimeBy(10_001)
        runCurrent()
        assertEquals(beforeWake + 2, gateway.asked)
    }

    /** A session-authority gateway that notes when each profile was asked for ([asks], by profile). */
    private class Authority(scope: CoroutineScope, private val now: () -> Long) {
        val asks = mutableListOf<Pair<String?, Long>>()
        val answers = mutableMapOf<String?, String>()
        val fake = FakeGateway(scope).apply {
            ready = { """{"jsonrpc":"2.0","method":"event","params":{"type":"gateway.ready","payload":{"session_authority":true}}}""" }
            answer = { call ->
                if (call.method == "session.active_list") {
                    asks += call.param("profile") to now()
                    answers[call.param("profile")] ?: """{"sessions":[]}"""
                } else "{}"
            }
            http = { json("""{"active":"default","current":"home"}""") }
        }

        fun count(profile: String?) = asks.count { it.first == profile }
        fun changed(vararg profiles: String) = fake.socket.push(
            event("sessions.changed", payload = if (profiles.isEmpty()) "{}" else """{"profiles":[${profiles.joinToString(",") { "\"$it\"" }}]}"""),
        )
    }

    private suspend fun TestScope.authority() = Authority(backgroundScope) { testScheduler.currentTime }.also { it.fake.start() }

    private fun TestScope.follow(gateway: Authority): ActiveSessions {
        val active = ActiveSessions(
            gateway.fake.connection, backgroundScope, clock = { testScheduler.currentTime + 1 },
            launchProfile = LaunchProfile(ProfilesApi(gateway.fake.client)),
        )
        backgroundScope.launch { active.live.collect {} }
        return active
    }

    @Test
    fun aRefusedProfileIsNotAskedForAgainWithEveryPoll() = runTest {
        val gateway = authority()
        gateway.answers["gone"] = "error:4001:profile_mismatch"
        val active = follow(gateway)
        active.watchProfiles(this, setOf("work", "gone"))
        advanceTimeBy(100_000)
        assertEquals(1, gateway.count("gone"))
        assertTrue(gateway.count("work") >= 9, "work asked ${gateway.count("work")} times")

        // It can be served later, so it isn't given up on.
        gateway.answers["gone"] = """{"sessions":[${row("back", "working")}]}"""
        advanceTimeBy(30_000)
        assertEquals(LiveStatus.Working, active.live.value.statuses["back"])

        // A new socket may be another gateway process: asked at once.
        gateway.answers["gone"] = "error:4001:profile_mismatch"
        advanceTimeBy(20_000)
        val before = gateway.count("gone")
        gateway.fake.socket.serverClose(1006, "gone")
        advanceTimeBy(5_000)
        assertEquals(before + 1, gateway.count("gone"))
    }

    @Test
    fun theLaunchProfileIsNotAskedForByItsNameToo() = runTest {
        val gateway = authority()
        val home = """{"sessions":[${row("home-1", "working")}]}"""
        gateway.answers[null] = home
        gateway.answers["home"] = home
        val active = follow(gateway)
        active.watchProfiles(this, setOf("home", "work"))
        advanceTimeBy(60_500)
        // Once, before its name was known.
        assertTrue(gateway.count("home") <= 1, "asked ${gateway.count("home")} times by name")
        assertTrue(gateway.count(null) >= 6)
        val live = active.live.value
        assertEquals(null, live.rows["home-1"]?.profile)
        // A chat known to be in it by name is as fresh as the unnamed answer.
        assertEquals(live.askedAtForSession("other", null), live.askedAtForSession("other", "home"))
        assertTrue(live.askedAtForSession("other", "home") > 50_000)
    }

    @Test
    fun aShortTurnDuringARunOfChangesIsListedWhileItRuns() = runTest {
        val gateway = authority()
        val active = follow(gateway)
        active.watchProfiles(this, setOf("work"))
        advanceTimeBy(1_000)
        // Another chat works all along and changes every 2 s; this one starts and ends between two polls.
        repeat(2) {
            gateway.changed()
            advanceTimeBy(2_000)
        }
        gateway.answers["work"] = """{"sessions":[${row("short", "working")}]}"""
        gateway.changed()
        advanceTimeBy(600)
        assertEquals(LiveStatus.Working, active.live.value.statuses["short"])
        gateway.answers["work"] = """{"sessions":[]}"""
        advanceTimeBy(1_400)
        gateway.changed()
        advanceTimeBy(600)
        assertEquals(null, active.live.value.statuses["short"])
    }

    @Test
    fun aChangeInAProfileOffScreenWaitsUnlessItsTurnsAreCaught() = runTest {
        val gateway = authority()
        val active = follow(gateway)
        active.watchProfiles(this, setOf("bot"), onScreen = false)
        suspend fun asksInAMinuteOfChanges(): Int {
            // Not a whole number of polls, or one more falls together with the first change.
            advanceTimeBy(25_000)
            val before = gateway.count("bot")
            repeat(30) {
                gateway.changed()
                advanceTimeBy(2_000)
            }
            return gateway.count("bot") - before
        }
        assertTrue(asksInAMinuteOfChanges() in 5..7)

        active.catchTurns(this, true)
        assertEquals(30, asksInAMinuteOfChanges())
        active.catchTurns(this, false)
        assertTrue(asksInAMinuteOfChanges() in 5..7)

        // Out of sight the answers are for notifications.
        active.inBackground = true
        assertEquals(30, asksInAMinuteOfChanges())
    }

    @Test
    fun aTurnNoEventToldOfIsCaughtAtTheNextPollInAProfileOffScreenToo() = runTest {
        val gateway = authority()
        val active = follow(gateway)
        active.watchProfiles(this, setOf("bot"), onScreen = false)
        active.catchTurns(this, true)
        advanceTimeBy(1_000)
        // The gateway reports changes only for the profiles it was asked to watch, and that asking can fail.
        gateway.answers["bot"] = """{"sessions":[${row("bot-1", "working")}]}"""
        advanceTimeBy(10_500)
        assertEquals(LiveStatus.Working, active.live.value.statuses["bot-1"])
    }

    @Test
    fun catchingTurnsAsksAboutAChangeThatStillWaits() = runTest {
        val gateway = authority()
        val active = follow(gateway)
        active.watchProfiles(this, setOf("bot"), onScreen = false)
        advanceTimeBy(20_000)
        gateway.changed("bot")
        advanceTimeBy(2_000)
        gateway.answers["bot"] = """{"sessions":[${row("bot-1", "working")}]}"""
        gateway.changed("bot")
        advanceTimeBy(1_000)
        assertEquals(null, active.live.value.statuses["bot-1"])
        active.catchTurns(this, true)
        advanceTimeBy(100)
        assertEquals(LiveStatus.Working, active.live.value.statuses["bot-1"])
    }

    @Test
    fun aChangeWhoseAskingGotNoAnswerIsAskedAboutAgain() = runTest {
        val gateway = authority()
        val active = follow(gateway)
        active.watchProfiles(this, setOf("bot"), onScreen = false)
        // Out of sight, where a change is asked about at once.
        active.inBackground = true
        advanceTimeBy(20_000)
        gateway.answers["bot"] = "error:5000:busy"
        gateway.changed("bot")
        advanceTimeBy(1_000)
        val before = gateway.count("bot")
        gateway.answers["bot"] = """{"sessions":[${row("bot-1", "waiting")}]}"""
        // Not at once, over and over, and well before the 30 s poll.
        advanceTimeBy(5_000)
        assertEquals(before, gateway.count("bot"))
        advanceTimeBy(5_000)
        assertEquals(LiveStatus.Waiting, active.live.value.statuses["bot-1"])

        // A profile that keeps failing is back to its slow poll after that one more time.
        gateway.answers["bot"] = """{"sessions":[]}"""
        gateway.changed("bot")
        advanceTimeBy(20_000)
        gateway.answers["bot"] = "error:5000:busy"
        gateway.changed("bot")
        advanceTimeBy(15_000)
        val failed = gateway.count("bot")
        advanceTimeBy(14_000)
        assertEquals(failed, gateway.count("bot"))
    }

    @Test
    fun aProfileNoLongerAskedForTakesItsRowsAlongAtOnce() = runTest {
        val gateway = authority()
        gateway.answers["work"] = """{"sessions":[${row("a", "waiting")}]}"""
        val active = follow(gateway)
        active.watchProfiles(this, setOf("work"))
        advanceTimeBy(1_000)
        assertEquals(LiveStatus.Waiting, active.live.value.statuses["a"])
        active.unwatchProfiles(this)
        runCurrent()
        assertTrue(active.live.value.rows.isEmpty())
    }

    @Test
    fun aChangeThatNamesItsProfileAsksOnlyForThatOne() = runTest {
        val gateway = authority()
        val active = follow(gateway)
        active.watchProfiles(this, setOf("work", "play"))
        advanceTimeBy(1_000)
        gateway.asks.clear()
        gateway.answers["work"] = """{"sessions":[${row("work-1", "working")}]}"""
        gateway.changed("work")
        advanceTimeBy(600)
        assertEquals(listOf<String?>("work"), gateway.asks.map { it.first })
        assertEquals(LiveStatus.Working, active.live.value.statuses["work-1"])

        // The launch profile is named by its own name.
        gateway.asks.clear()
        gateway.changed("home")
        advanceTimeBy(600)
        assertEquals(listOf<String?>(null), gateway.asks.map { it.first })
    }

    @Test
    fun aProfileOffScreenIsAskedForLessOftenUntilATurnRunsThere() = runTest {
        val gateway = authority()
        val active = follow(gateway)
        active.watchProfiles(this, setOf("work", "bot"), onScreen = false)
        advanceTimeBy(1_000)
        gateway.asks.clear()
        advanceTimeBy(60_000)
        assertEquals(6, gateway.count(null))
        assertEquals(2, gateway.count("bot"))

        // A change that names nobody may be the start of a turn there.
        gateway.answers["bot"] = """{"sessions":[${row("bot-1", "working")}]}"""
        gateway.changed()
        advanceTimeBy(600)
        assertEquals(LiveStatus.Working, active.live.value.statuses["bot-1"])

        // Its question or its end shows as soon as one in sight would.
        gateway.asks.clear()
        advanceTimeBy(60_000)
        assertEquals(6, gateway.count("bot"))
        assertEquals(2, gateway.count("work"))

        // On screen again, an answer this old is not good enough.
        advanceTimeBy(15_000)
        gateway.asks.clear()
        active.watchProfiles(this, setOf("work", "bot"), onScreen = true)
        advanceTimeBy(100)
        assertEquals(1, gateway.count("work"))
    }
}
