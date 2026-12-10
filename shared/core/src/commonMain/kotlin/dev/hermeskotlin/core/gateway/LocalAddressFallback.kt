package dev.hermeskotlin.core.gateway

import dev.hermeskotlin.core.network.DeviceNetwork
import dev.hermeskotlin.core.network.GatewayFailure
import io.ktor.util.date.getTimeMillis

/**
 * When to stop trying a gateway's own-network address and use its public one instead. Fed every failed attempt at
 * the local address, it says yes once nothing has answered there for [GatewayFailover.WINDOW_MS] over
 * [GatewayFailover.MIN_ATTEMPTS] attempts in a row — the same threshold [GatewayFailover] moves between addresses
 * of one machine at, so the two read the same way.
 *
 * Only [GatewayFailure.Unreachable] counts: a 5xx, a certificate problem or a login page would fail the same way at
 * the public address. With no network at all neither address answers, so it stays where it is. It leaves the local
 * address at most once per outage; any answer, or the user picking the gateway themselves, starts a fresh one.
 */
class LocalAddressFallback(
    private val network: DeviceNetwork = DeviceNetwork.Unknown,
    private val clock: () -> Long = { getTimeMillis() },
) {

    // When the run of misses began; null until the first one.
    private var since: Long? = null
    private var attempts = 0
    private var left = false

    /** Whether this failure should move the socket to the public address, now. */
    fun leave(failure: GatewayFailure): Boolean {
        if (failure !is GatewayFailure.Unreachable || failure.kind == GatewayFailure.Unreachable.Kind.Offline || !network.online()) {
            reset()
            return false
        }
        val now = clock()
        val start = since ?: now.also { since = it }
        attempts++
        if (left || now - start < GatewayFailover.WINDOW_MS || attempts < GatewayFailover.MIN_ATTEMPTS) return false
        left = true
        since = null
        attempts = 0
        return true
    }

    /** Something answered, or the user chose the gateway: the next outage may move away from the local address again. */
    fun reset() {
        since = null
        attempts = 0
        left = false
    }
}
