package dev.hermeskotlin.ui.chat

import dev.hermeskotlin.core.gateway.CheckNote
import dev.hermeskotlin.core.gateway.GatewayUrl
import dev.hermeskotlin.core.network.GatewayFailure
import dev.hermeskotlin.core.network.GatewayFailure.Tls
import dev.hermeskotlin.core.network.GatewayFailure.Unreachable
import dev.hermeskotlin.ui.components.failureWords
import dev.hermeskotlin.ui.components.fixHint
import dev.hermeskotlin.ui.inbox.Words
import dev.hermeskotlin.ui.inbox.words
import dev.hermeskotlin.ui.resources.*
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull

/** Who the offline banner says it can't reach, and why; its sentences are the catalogue's. */
class OfflineBannerTest {

    private val host = "home.example.ts.net"

    @Test
    fun itNamesTheGatewayItCantReach() {
        assertEquals("homelab", offlineTitle("homelab"))
        assertEquals("Hermes", offlineTitle(null))
        assertEquals("Hermes", offlineTitle(" "))
    }

    @Test
    fun itSaysWhyInTheUsersTerms() {
        assertEquals(words(Res.string.app_failure_host_not_found, host), failureWords(Unreachable(Unreachable.Kind.HostNotFound), host))
        assertEquals(words(Res.string.app_failure_refused, host), failureWords(Unreachable(Unreachable.Kind.Refused), host))
        assertEquals(words(Res.string.app_failure_no_route, host), failureWords(Unreachable(Unreachable.Kind.NoRoute), host))
        assertEquals(words(Res.string.app_failure_connect_timeout, host), failureWords(Unreachable(Unreachable.Kind.ConnectTimeout), host))
        assertEquals(words(Res.string.app_failure_offline), failureWords(Unreachable(Unreachable.Kind.Offline), host))
        assertEquals(words(Res.string.app_failure_tls_untrusted, host), failureWords(Tls(Tls.Kind.Untrusted), host))
        assertEquals(words(Res.string.app_failure_tls_hostname, host), failureWords(Tls(Tls.Kind.HostnameMismatch), host))
        assertEquals(words(Res.string.app_failure_tls_expired, host), failureWords(Tls(Tls.Kind.Expired), host))
        assertEquals(words(Res.string.app_failure_tls_client_cert, host), failureWords(Tls(Tls.Kind.ClientCertRequired), host))
        assertEquals(words(Res.string.app_failure_tls_handshake, host), failureWords(Tls(Tls.Kind.Handshake), host))
        // A proxy answering for a gateway that isn't there, and the gateway's own error.
        assertEquals(words(Res.string.app_failure_gateway_down, host, 502), failureWords(GatewayFailure.ServerError(502), host))
        assertEquals(words(Res.string.app_failure_server_error, host, 500), failureWords(GatewayFailure.ServerError(500), host))
        assertEquals(words(Res.string.app_failure_login_redirect, host), failureWords(GatewayFailure.LoginRedirect, host))
        assertEquals(words(Res.string.app_failure_no_chat_route, host), failureWords(GatewayFailure.NoWebSocketRoute, host))
        assertEquals(words(Res.string.app_failure_forbidden, host), failureWords(GatewayFailure.Forbidden, host))
        assertEquals(words(Res.string.check_access_blocked, "403"), failureWords(GatewayFailure.AccessBlocked(403, tokenSent = false), host))
        assertEquals(words(Res.string.check_pangolin_token_refused, "302"), failureWords(GatewayFailure.PangolinAccessBlocked(302), host))
        assertEquals(words(Res.string.app_failure_ticket_rejected, host), failureWords(GatewayFailure.TicketRejected, host))
        assertEquals(words(Res.string.app_failure_session_expired, host), failureWords(GatewayFailure.SessionExpired, host))
        assertEquals(words(Res.string.app_failure_no_response, host), failureWords(GatewayFailure.NoResponse, host))
        assertEquals(words(Res.string.app_failure_unexpected_reply, host), failureWords(GatewayFailure.UnexpectedReply, host))
        assertEquals(words(Res.string.app_failure_closed, host, 1011), failureWords(GatewayFailure.Closed(1011), host))
        assertEquals(words(Res.string.app_failure_dropped, host), failureWords(GatewayFailure.Closed(null), host))
        assertNull(failureWords(GatewayFailure.Other, host))
    }

    @Test
    fun aDroppedSocketSaysDroppedRatherThanItsCode() {
        assertEquals(words(Res.string.app_failure_dropped, host), failureWords(GatewayFailure.Closed(1006), host))
    }

    @Test
    fun eachFailureGetsTheChecksAdviceForIt() {
        val tailnet = GatewayUrl.parse("https://home.example.ts.net")
        fun hint(failure: GatewayFailure, url: GatewayUrl = tailnet) = fixHint(failure, url)?.kind
        assertEquals(CheckNote.Kind.FixTailscale, hint(Unreachable(Unreachable.Kind.HostNotFound)))
        assertEquals(CheckNote.Kind.FixLocalNetwork, hint(Unreachable(Unreachable.Kind.Refused), GatewayUrl.parse("http://192.168.1.20:9119")))
        assertEquals(CheckNote.Kind.FixClientCert, hint(Tls(Tls.Kind.ClientCertRequired)))
        assertEquals(CheckNote.Kind.FixAgentRunning, hint(GatewayFailure.ServerError(502)))
        assertEquals(CheckNote.Kind.FixAgentRunning, hint(GatewayFailure.NoResponse))
        assertEquals(CheckNote.Kind.FixProxyForwardsWs, hint(GatewayFailure.NoWebSocketRoute))
        assertEquals(CheckNote.Kind.FixExactAddress, hint(GatewayFailure.Forbidden))
        assertEquals(CheckNote.Kind.FixAddAccessToken, hint(GatewayFailure.AccessBlocked(403, tokenSent = false)))
        assertEquals(CheckNote.Kind.FixCheckAccessToken, hint(GatewayFailure.AccessBlocked(403, tokenSent = true)))
        assertEquals(CheckNote.Kind.FixCheckPangolinToken, hint(GatewayFailure.PangolinAccessBlocked(302)))
        assertEquals(CheckNote.Kind.FixAccessTokenOrProxy, hint(GatewayFailure.LoginRedirect))
        assertEquals(CheckNote.Kind.FixSignInAgain, hint(GatewayFailure.TicketRejected))
        // No network at all, the gateway's own error, or nothing more known: nothing to try but waiting.
        assertNull(hint(Unreachable(Unreachable.Kind.Offline)))
        assertNull(hint(GatewayFailure.ServerError(500)))
        assertNull(hint(GatewayFailure.Other))
    }

    @Test
    fun theWordsForAFailureAreBuiltFromTheHostAlone() {
        val failures = listOf(Unreachable(Unreachable.Kind.Refused), Tls(Tls.Kind.Untrusted), GatewayFailure.ServerError(503), GatewayFailure.Closed(4000))
        for (failure in failures) {
            val said = assertIs<Words.Of>(failureWords(failure, host))
            assertEquals(host, said.args.first())
        }
    }
}
