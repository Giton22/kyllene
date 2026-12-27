package dev.hermeskotlin.ui.components

import dev.hermeskotlin.core.gateway.CheckNote
import dev.hermeskotlin.core.gateway.GatewayUrl
import dev.hermeskotlin.core.gateway.reachFix
import dev.hermeskotlin.core.network.GatewayFailure
import dev.hermeskotlin.core.network.GatewayFailure.Tls
import dev.hermeskotlin.core.network.GatewayFailure.Unreachable
import dev.hermeskotlin.ui.inbox.Words
import dev.hermeskotlin.ui.inbox.words
import dev.hermeskotlin.ui.resources.*

/**
 * Why the link to the gateway at [host] failed, in the user's terms: one short sentence naming only the host, never
 * the error's own text, which can carry an address with a ticket in it. Null when [failure] says no more than that
 * it failed.
 */
internal fun failureWords(failure: GatewayFailure, host: String): Words? = when (failure) {
    is Unreachable -> when (failure.kind) {
        Unreachable.Kind.HostNotFound -> words(Res.string.app_failure_host_not_found, host)
        Unreachable.Kind.Refused -> words(Res.string.app_failure_refused, host)
        Unreachable.Kind.NoRoute -> words(Res.string.app_failure_no_route, host)
        Unreachable.Kind.ConnectTimeout -> words(Res.string.app_failure_connect_timeout, host)
        Unreachable.Kind.Offline -> words(Res.string.app_failure_offline)
    }
    is Tls -> when (failure.kind) {
        Tls.Kind.Untrusted -> words(Res.string.app_failure_tls_untrusted, host)
        Tls.Kind.HostnameMismatch -> words(Res.string.app_failure_tls_hostname, host)
        Tls.Kind.Expired -> words(Res.string.app_failure_tls_expired, host)
        Tls.Kind.ClientCertRequired -> words(Res.string.app_failure_tls_client_cert, host)
        Tls.Kind.Handshake -> words(Res.string.app_failure_tls_handshake, host)
    }
    is GatewayFailure.ServerError ->
        words(if (failure.gatewayDown) Res.string.app_failure_gateway_down else Res.string.app_failure_server_error, host, failure.status)
    GatewayFailure.LoginRedirect -> words(Res.string.app_failure_login_redirect, host)
    GatewayFailure.NoWebSocketRoute -> words(Res.string.app_failure_no_chat_route, host)
    is GatewayFailure.AccessBlocked -> words(Res.string.check_access_blocked, failure.status.toString())
    is GatewayFailure.PangolinAccessBlocked -> words(Res.string.check_pangolin_token_refused, failure.status.toString())
    GatewayFailure.Forbidden -> words(Res.string.app_failure_forbidden, host)
    GatewayFailure.TicketRejected -> words(Res.string.app_failure_ticket_rejected, host)
    GatewayFailure.SessionExpired -> words(Res.string.app_failure_session_expired, host)
    GatewayFailure.NoResponse -> words(Res.string.app_failure_no_response, host)
    GatewayFailure.UnexpectedReply -> words(Res.string.app_failure_unexpected_reply, host)
    // 1006 is what a socket that just dropped reports: no close frame came.
    is GatewayFailure.Closed -> failure.code?.takeIf { it != ABNORMAL_CLOSURE }?.let { words(Res.string.app_failure_closed, host, it.toInt()) }
        ?: words(Res.string.app_failure_dropped, host)
    GatewayFailure.Other -> null
}

/**
 * What to try about [failure] at [gateway], as the connection check advises it: for an address where nothing answered,
 * by the kind of address it is (this device, Tailscale, the local network). Null when there's nothing to try but
 * waiting: no network at all, or a failure with no advice of its own.
 */
internal fun fixHint(failure: GatewayFailure, gateway: GatewayUrl): CheckNote? = when (failure) {
    is Unreachable -> reachFix(gateway).takeIf { failure.kind != Unreachable.Kind.Offline }
    Tls(Tls.Kind.ClientCertRequired) -> CheckNote(CheckNote.Kind.FixClientCert)
    is GatewayFailure.ServerError -> CheckNote(CheckNote.Kind.FixAgentRunning).takeIf { failure.gatewayDown }
    GatewayFailure.NoResponse -> CheckNote(CheckNote.Kind.FixAgentRunning)
    GatewayFailure.NoWebSocketRoute -> CheckNote(CheckNote.Kind.FixProxyForwardsWs)
    is GatewayFailure.AccessBlocked -> CheckNote(if (failure.tokenSent) CheckNote.Kind.FixCheckAccessToken else CheckNote.Kind.FixAddAccessToken)
    is GatewayFailure.PangolinAccessBlocked -> CheckNote(CheckNote.Kind.FixCheckPangolinToken)
    GatewayFailure.Forbidden -> CheckNote(CheckNote.Kind.FixExactAddress)
    GatewayFailure.LoginRedirect -> CheckNote(CheckNote.Kind.FixAccessTokenOrProxy)
    GatewayFailure.TicketRejected -> CheckNote(CheckNote.Kind.FixSignInAgain)
    else -> null
}

private const val ABNORMAL_CLOSURE: Short = 1006
