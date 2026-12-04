package dev.hermeskotlin.core.auth

import dev.hermeskotlin.core.network.ApiResult
import dev.hermeskotlin.core.rpc.FakeGateway
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.time.Duration.Companion.seconds

/**
 * The account a gateway's session is, as `GET /api/auth/me` says, for the socket it was asked on: both provider and
 * user id or nothing; asked once per socket; asked again after a reconnect (a sign-out or another account's sign-in),
 * so the last account's answer never stands for the next one's.
 */
class VerifiedAccountsTest {

    @Test
    fun anAccountIsTheGatewaysProviderAndUserIdForTheSocketItWasAskedOn() = runTest(timeout = 10.seconds) {
        val gw = FakeGateway(backgroundScope, reconnects = true).apply {
            ready = { FakeGateway.QUIET_READY }
            start(awaitConnected = true)
        }
        var user = AuthUser(userId = "u-a", provider = "github")
        var asked = 0
        val accounts = VerifiedAccounts(gw.connection) { asked++; ApiResult.Success(user) }

        val a = accounts.owner(FakeGateway.URL)
        assertEquals("github\u0000u-a", a)
        assertEquals(a, accounts.owner(FakeGateway.URL))
        assertEquals(1, asked, "asked once for the socket")

        // Another account signs in: the link comes back on a new socket, and the gateway is asked again.
        user = AuthUser(userId = "u-b", provider = "github")
        gw.socket.serverClose(1006)
        gw.connection.state.first { it is dev.hermeskotlin.core.connection.ConnectionState.Connected && gw.sockets.size == 2 }
        assertEquals("github\u0000u-b", accounts.owner(FakeGateway.URL))
        assertEquals(2, asked)
    }

    @Test
    fun withoutBothProviderAndUserIdOrAnAnswerItsUnknown() = runTest(timeout = 10.seconds) {
        val gw = FakeGateway(backgroundScope).apply {
            ready = { FakeGateway.QUIET_READY }
            start(awaitConnected = true)
        }
        assertNull(VerifiedAccounts(gw.connection) { ApiResult.Success(AuthUser(userId = "u-a")) }.owner(FakeGateway.URL))
        assertNull(VerifiedAccounts(gw.connection) { ApiResult.Success(AuthUser(provider = "github")) }.owner(FakeGateway.URL))
        assertNull(VerifiedAccounts(gw.connection) { ApiResult.Failed(401, "nope") }.owner(FakeGateway.URL))
        assertNull(VerifiedAccounts(gw.connection) { error("offline") }.owner(FakeGateway.URL))
    }
}
