package dev.hermeskotlin.core.sessions

import dev.hermeskotlin.core.connection.ConnectionState
import dev.hermeskotlin.core.profiles.ProfilesApi
import dev.hermeskotlin.core.rpc.FakeGateway
import dev.hermeskotlin.core.rpc.GatewayEvent
import dev.hermeskotlin.core.rpc.json
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class ChatsChangeTest {

    private fun change(payload: String) =
        ChatsChange.of(GatewayEvent("sessions.changed", Json.parseToJsonElement(payload), sessionId = null, seq = null))

    @Test
    fun anEventThatNamesNoProfileMayBeAboutAny() {
        // `{}` is what v0.22.0 to v0.23.4 send.
        listOf("{}", """{"profiles":null}""", """{"profiles":[]}""", """{"profiles":"work"}""", "null").forEach { payload ->
            assertTrue(change(payload).mayBeOf("work", launch = "default"), payload)
            assertTrue(change(payload).mayBeOf(null, launch = "default"), payload)
        }
    }

    @Test
    fun aNamedChangeIsOnlyAboutTheProfilesItNames() {
        val change = change("""{"profiles":["work"],"changes":[{"profile":"work","seq":4,"session_ids":["a"]}],"broadcast_id":"e:1"}""")
        assertTrue(change.mayBeOf("work", launch = "default"))
        assertFalse(change.mayBeOf("home", launch = "default"))
        // The launch profile goes by its own name.
        assertFalse(change.mayBeOf(null, launch = "default"))
        assertTrue(change.mayBeOf(null, launch = "work"))
        // Not known, or a home that the event calls something else.
        assertTrue(change.mayBeOf(null, launch = null))
        assertTrue(change.mayBeOf(null, launch = "custom"))
    }

    @Test
    fun changesTogetherAreAboutAllTheirProfiles() {
        val both = change("""{"profiles":["work"]}""") + change("""{"profiles":["home"]}""")
        assertEquals(setOf("work", "home"), both.names)
        assertEquals(ChatsChange.Unnamed, both + ChatsChange.Unnamed)
        assertEquals(both, both + null)
    }

    @Test
    fun aRunOfChangesIsPacedAndItsLastOneIsPassedOn() = runTest {
        val changes = MutableSharedFlow<Int>()
        val passed = mutableListOf<Pair<Long, Int>>()
        backgroundScope.launch {
            changes.paced(400) { delay(5_000) }.collect { passed += testScheduler.currentTime to it }
        }
        runCurrent()
        // One every 2 s, as from a working agent: 0 s to 12 s.
        repeat(7) {
            changes.emit(it)
            advanceTimeBy(2_000)
        }
        advanceTimeBy(60_000)
        assertEquals(listOf(400L to 0, 5_800L to 2, 11_200L to 5, 16_600L to 6), passed)
    }

    @Test
    fun theLaunchProfileIsAskedForOncePerSocket() = runTest {
        var asked = 0
        var name = ""
        val gateway = FakeGateway(backgroundScope).apply {
            ready = { FakeGateway.QUIET_READY }
            http = { asked++; json("""{"active":"default","current":"$name"}""") }
        }
        val launch = LaunchProfile(ProfilesApi(gateway.client))
        val connection = gateway.start()
        val first = assertIs<ConnectionState.Connected>(connection.state.value)
        assertEquals(null, launch.on(first))
        name = "work"
        assertEquals("work", launch.on(first))
        assertEquals("work", launch.on(first))
        assertEquals(2, asked)

        // Started again, the gateway runs as another profile.
        name = "home"
        gateway.socket.serverClose(1006, "gone")
        val second = assertIs<ConnectionState.Connected>(connection.state.first { it is ConnectionState.Connected && it.client !== first.client })
        assertEquals("home", launch.on(second))
        assertEquals(3, asked)
    }
}
