package dev.hermeskotlin.core.gateway

import dev.hermeskotlin.core.connection.ConnectionState
import dev.hermeskotlin.core.network.GatewayFailure
import dev.hermeskotlin.core.network.GatewayFailure.Unreachable
import dev.hermeskotlin.core.rpc.FakeTransport
import dev.hermeskotlin.core.rpc.JsonRpcClient
import kotlinx.serialization.json.JsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class GatewayFailoverTest {

    private val tailnet = SavedGateway("https://home.example.ts.net", group = "m1")
    private val lan = SavedGateway("http://192.168.1.20:9119", group = "m1")
    private val vpn = SavedGateway("http://10.0.0.20:9119", group = "m1")
    private val work = SavedGateway("https://hermes.work.example")

    private var now = 0L
    private val failover = GatewayFailover { now }

    private fun list(vararg gateways: SavedGateway) = GatewayList(gateways.toList(), currentUrl = gateways.first().url, primaryUrl = gateways.first().url)

    private val notFound = Unreachable(Unreachable.Kind.HostNotFound)

    private fun miss(failure: GatewayFailure = notFound) = ConnectionState.Reconnecting(1, 0, "Can't reach gateway", failure)

    /** [count] attempts [every] ms apart that found nothing at [current]; where the last one moves to. */
    private fun misses(
        current: SavedGateway,
        list: GatewayList,
        count: Int,
        every: Long = 5_000,
        signedIn: (SavedGateway) -> Boolean = { true },
    ): SavedGateway? {
        var moved: SavedGateway? = null
        repeat(count) { i ->
            if (i > 0) now += every
            failover.next(ConnectionState.Connecting(i + 1), current, list, signedIn)
            moved = failover.next(miss(), current, list, signedIn)
        }
        return moved
    }

    @Test
    fun aShortOutageDoesNotMove() {
        // Two misses, but within the window.
        assertNull(misses(tailnet, list(tailnet, lan), count = 2, every = 4_000))
        // A long wait on one attempt alone doesn't count as a sustained outage either.
        val single = GatewayFailover { now }
        now += 60_000
        assertNull(single.next(miss(), tailnet, list(tailnet, lan)) { true })
    }

    @Test
    fun aSustainedOutageMovesToTheOtherAddress() {
        assertEquals(lan, misses(tailnet, list(tailnet, lan), count = 3))
    }

    @Test
    fun aGatewayInNoGroupNeverMoves() {
        val alone = list(work, lan.copy(group = null))
        assertNull(misses(work, alone, count = 10))
    }

    @Test
    fun aPartnerWithoutASessionIsSkipped() {
        val three = list(tailnet, lan, vpn)
        assertEquals(vpn, misses(tailnet, three, count = 3) { it.url != lan.url })
        // None signed in: it stays and keeps retrying.
        assertNull(misses(tailnet, three, count = 3) { it.url == tailnet.url })
    }

    @Test
    fun withTwoAddressesNeitherAnsweringItMovesOnceThenStays() {
        val pair = list(tailnet, lan)
        assertEquals(lan, misses(tailnet, pair, count = 3))
        // Back to the address it just left would only bounce between them while neither answers.
        assertNull(misses(lan, pair, count = 10))
    }

    @Test
    fun itGoesOnceRoundTheGroupInListOrderThenStays() {
        val three = list(tailnet, lan, vpn)
        assertEquals(lan, misses(tailnet, three, count = 3))
        assertEquals(vpn, misses(lan, three, count = 3))
        assertNull(misses(vpn, three, count = 10))
    }

    @Test
    fun anAddressThatAnswersEndsTheOutage() {
        val pair = list(tailnet, lan)
        assertEquals(lan, misses(tailnet, pair, count = 3))
        failover.next(ConnectionState.Connecting(1), lan, pair) { true }
        // The address moved to came up; later, it goes down too.
        failover.next(ConnectionState.Connected(JsonRpcClient(FakeTransport()), JsonObject(emptyMap()), lan.gatewayUrl), lan, pair) { true }
        assertEquals(tailnet, misses(lan, pair, count = 3))
    }

    @Test
    fun aGatewayAnsweringWithAnErrorIsThereSoTheOutageIsOver() {
        val pair = list(tailnet, lan)
        assertEquals(lan, misses(tailnet, pair, count = 3))
        failover.next(miss(GatewayFailure.ServerError(502)), lan, pair) { true }
        assertEquals(tailnet, misses(lan, pair, count = 3))
    }

    @Test
    fun aStoppedAppOrTheSignInPageDoesNotEndTheOutage() {
        val pair = list(tailnet, lan)
        assertEquals(lan, misses(tailnet, pair, count = 3))
        failover.next(ConnectionState.Idle, lan, pair) { true }
        failover.next(miss(), null, pair) { true }
        failover.next(miss(Unreachable(Unreachable.Kind.Offline)), lan, pair) { true }
        assertNull(misses(lan, pair, count = 10))
    }

    @Test
    fun theUsersOwnPickStartsAFreshOutage() {
        val pair = list(tailnet, lan)
        assertEquals(lan, misses(tailnet, pair, count = 3))
        failover.reset()
        assertEquals(tailnet, misses(lan, pair, count = 3))
    }

    @Test
    fun anAnswerStartsTheWindowOver() {
        val pair = list(tailnet, lan)
        misses(tailnet, pair, count = 2)
        failover.next(ConnectionState.Reconnecting(3, 0, "Gateway stopped responding", GatewayFailure.NoResponse), tailnet, pair) { true }
        // Two more misses after the reset are a new, shorter outage.
        assertNull(misses(tailnet, pair, count = 2, every = 4_000))
    }

    @Test
    fun aStoppedAppStartsTheWindowOver() {
        val pair = list(tailnet, lan)
        misses(tailnet, pair, count = 2)
        failover.next(ConnectionState.Idle, tailnet, pair) { true }
        assertNull(misses(tailnet, pair, count = 2, every = 4_000))
    }

    @Test
    fun aServerErrorOrBadCertificateNeverMoves() {
        val pair = list(tailnet, lan)
        repeat(6) {
            now += 5_000
            assertNull(failover.next(miss(GatewayFailure.ServerError(502)), tailnet, pair) { true })
            assertNull(failover.next(miss(GatewayFailure.Tls(GatewayFailure.Tls.Kind.Untrusted)), tailnet, pair) { true })
        }
    }

    @Test
    fun failedOrExpiredNeverMoves() {
        val pair = list(tailnet, lan)
        repeat(6) {
            now += 5_000
            assertNull(failover.next(ConnectionState.Failed("4403", GatewayFailure.Forbidden), tailnet, pair) { true })
            assertNull(failover.next(ConnectionState.SessionExpired, tailnet, pair) { true })
        }
    }

    @Test
    fun noNetworkAtAllNeverMoves() {
        val pair = list(tailnet, lan)
        repeat(6) {
            now += 5_000
            assertNull(failover.next(miss(Unreachable(Unreachable.Kind.Offline)), tailnet, pair) { true })
        }
    }

    @Test
    fun nothingMovesWhileNoChatIsOpen() {
        val pair = list(tailnet, lan)
        repeat(6) {
            now += 5_000
            assertNull(failover.next(miss(), null, pair) { true })
        }
    }
}
