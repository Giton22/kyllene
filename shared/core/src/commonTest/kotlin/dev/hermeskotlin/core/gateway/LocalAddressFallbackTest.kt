package dev.hermeskotlin.core.gateway

import dev.hermeskotlin.core.network.DeviceNetwork
import dev.hermeskotlin.core.network.GatewayFailure
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** When a gateway's own-network address stops answering and its public one takes over. */
class LocalAddressFallbackTest {

    private var now = 0L
    private fun fallback(online: Boolean = true) =
        LocalAddressFallback(DeviceNetwork { online }, clock = { now })

    private val unreachable = GatewayFailure.Unreachable(GatewayFailure.Unreachable.Kind.ConnectTimeout)

    @Test
    fun oneBlipDoesNotMoveIt() {
        val fallback = fallback()
        assertFalse(fallback.leave(unreachable), "the first miss")
        assertFalse(fallback.leave(unreachable), "the second, the moment after")
        now += GatewayFailover.WINDOW_MS - 1
        assertFalse(fallback.leave(unreachable), "still inside the window")
    }

    @Test
    fun nothingAnsweredForLongEnoughMovesItOnce() {
        val fallback = fallback()
        assertFalse(fallback.leave(unreachable))
        now += GatewayFailover.WINDOW_MS + 1
        assertTrue(fallback.leave(unreachable), "the window passed with two misses")
        now += GatewayFailover.WINDOW_MS * 10
        assertFalse(fallback.leave(unreachable), "already left the address in this outage")
    }

    @Test
    fun anAnswerStartsAFreshOutage() {
        val fallback = fallback()
        fallback.leave(unreachable)
        now += GatewayFailover.WINDOW_MS + 1
        assertTrue(fallback.leave(unreachable), "left the local address")
        fallback.reset()
        assertFalse(fallback.leave(unreachable), "a new outage needs its own attempts")
        now += GatewayFailover.WINDOW_MS * 2
        assertTrue(fallback.leave(unreachable), "and may leave it again")
    }

    @Test
    fun onlyNothingAnsweringCounts() {
        for (failure in listOf(
            GatewayFailure.ServerError(502),
            GatewayFailure.Forbidden,
            GatewayFailure.LoginRedirect,
            GatewayFailure.Tls(GatewayFailure.Tls.Kind.Untrusted),
            GatewayFailure.Other,
        )) {
            val fallback = fallback()
            fallback.leave(unreachable)
            now += GatewayFailover.WINDOW_MS + 1
            assertFalse(fallback.leave(failure), "$failure must not move it")
        }
    }

    @Test
    fun noNetworkAtAllDoesNotMoveIt() {
        val fallback = fallback(online = false)
        assertFalse(fallback.leave(unreachable))
        now += GatewayFailover.WINDOW_MS + 1
        assertFalse(fallback.leave(unreachable), "neither address would answer")
    }

    @Test
    fun aDeviceThatSaysItIsOfflineIsBelieved() {
        val fallback = fallback()
        val offline = GatewayFailure.Unreachable(GatewayFailure.Unreachable.Kind.Offline)
        assertFalse(fallback.leave(offline))
        now += GatewayFailover.WINDOW_MS + 1
        assertFalse(fallback.leave(offline))
    }
}
