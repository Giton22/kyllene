package dev.hermeskotlin.core.network

import dev.hermeskotlin.core.gateway.isClientCertDemand
import dev.hermeskotlin.core.rpc.GatewayCloseCodes
import dev.hermeskotlin.core.rpc.HandshakeRejectedException
import dev.hermeskotlin.core.rpc.HeartbeatTimeoutException
import dev.hermeskotlin.core.rpc.TransportClosedException
import io.ktor.client.plugins.HttpRequestTimeoutException
import io.ktor.serialization.ContentConvertException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.serialization.SerializationException

/**
 * Why a call or the live connection to a gateway failed, so the app can say it in the user's terms rather than
 * passing on an error's own text (which may name a URL with a ticket in it). [gatewayFailure] tells them apart.
 */
sealed interface GatewayFailure {

    /** Nothing answered at the address: no connection was ever made. */
    data class Unreachable(val kind: Kind) : GatewayFailure {
        enum class Kind {
            /** The name didn't resolve (DNS, or a Tailscale name with Tailscale off). */
            HostNotFound,

            /** Something is at the address, but nothing listens on the port. */
            Refused,

            /** No route to the address: another network, or the machine is off. */
            NoRoute,

            /** Connecting took too long: nothing answered at all. */
            ConnectTimeout,

            /** This device has no network at all ([DeviceNetwork]), whatever the address's own error said. */
            Offline,
        }
    }

    /** A secure connection couldn't be made. */
    data class Tls(val kind: Kind) : GatewayFailure {
        enum class Kind {
            /** The certificate isn't one this device trusts: self-signed, or an unknown authority. */
            Untrusted,

            /** The certificate is for another name. */
            HostnameMismatch,

            /** The certificate has expired, or isn't valid yet. */
            Expired,

            /** The server wants a client certificate ([isClientCertDemand]). */
            ClientCertRequired,

            /** Any other failed handshake. */
            Handshake,
        }
    }

    /** A 5xx. 502, 503 and 504 come from a proxy in front of the gateway when the gateway itself didn't answer. */
    data class ServerError(val status: Int) : GatewayFailure {
        val gatewayDown: Boolean get() = status in 502..504
    }

    /** Sent to a login page (a 3xx), as a proxy such as Cloudflare Access does. */
    data object LoginRedirect : GatewayFailure

    /** The dashboard has no chat endpoint: a 404 on `/api/ws`. */
    data object NoWebSocketRoute : GatewayFailure

    /**
     * Cloudflare Access stopped the request (answering [status]) before it reached Hermes; [tokenSent] when it carried
     * a service token, which Access then didn't take.
     */
    data class AccessBlocked(val status: Int, val tokenSent: Boolean) : GatewayFailure

    /** Pangolin stopped a request carrying a resource access token (answering [status]) before it reached Hermes. */
    data class PangolinAccessBlocked(val status: Int) : GatewayFailure

    /** Turned away: a 403, or the dashboard's Host/Origin guard (4403). */
    data object Forbidden : GatewayFailure

    /** The single-use ticket wasn't taken (4401). */
    data object TicketRejected : GatewayFailure

    /** A 401: the sign-in is gone. */
    data object SessionExpired : GatewayFailure

    /** Connected, but no reply came in time. */
    data object NoResponse : GatewayFailure

    /** A reply that isn't what a Hermes dashboard sends: not JSON, or not its protocol. */
    data object UnexpectedReply : GatewayFailure

    /** The socket closed with [code] (null: dropped without a close frame), for a reason none of the above covers. */
    data class Closed(val code: Short?) : GatewayFailure

    /** None of these: the error's own message is all there is. */
    data object Other : GatewayFailure
}

/** Why [error], thrown by a call or the socket, failed. */
fun gatewayFailure(error: Throwable): GatewayFailure = when (error) {
    // The upgrade's own 404 is a missing chat route.
    is HandshakeRejectedException -> if (error.status == 404) GatewayFailure.NoWebSocketRoute else httpFailure(error.status)
    is TransportClosedException -> when (error.code) {
        GatewayCloseCodes.TICKET_REJECTED -> GatewayFailure.TicketRejected
        GatewayCloseCodes.REQUEST_GUARD -> GatewayFailure.Forbidden
        else -> GatewayFailure.Closed(error.code)
    }
    is HeartbeatTimeoutException, is TimeoutCancellationException, is HttpRequestTimeoutException -> GatewayFailure.NoResponse
    is SerializationException, is ContentConvertException -> GatewayFailure.UnexpectedReply
    else -> if (isClientCertDemand(error)) GatewayFailure.Tls(GatewayFailure.Tls.Kind.ClientCertRequired) else platformFailure(error) ?: GatewayFailure.Other
}

/** Why an HTTP answer with [status] failed; [GatewayFailure.Other] for one that says nothing more. */
fun httpFailure(status: Int): GatewayFailure = when {
    status >= 500 -> GatewayFailure.ServerError(status)
    status == 401 -> GatewayFailure.SessionExpired
    status == 403 -> GatewayFailure.Forbidden
    status in 300..399 -> GatewayFailure.LoginRedirect
    else -> GatewayFailure.Other
}

/**
 * An error's own [text] as it may be shown, with every address in it cut down to its host and any ticket or token
 * taken out: they ride in URLs and queries, and a shown line can be copied.
 */
fun redactedError(text: String): String =
    text.replace(URL) { it.groups[1]?.value.orEmpty() }
        .replace(SECRET) { "${it.groups[1]?.value}=…" }
        .replace(HEADER_VALUE_QUOTED, "Header value '…'")
        .replace(HEADER_VALUE_COLON) { "${it.groups[1]?.value}: …" }

/** A URL; group 1 is its host. */
private val URL = Regex("""\b[a-zA-Z][a-zA-Z0-9+.-]*://(?:[^/@\s]*@)?([^/:?#\s]+)\S*""")

/** A ticket, token or key handed over in a query or form; group 1 is its name. */
private val SECRET = Regex("""\b(ticket|token|access_token|refresh_token|key|code)=[^&\s]+""", RegexOption.IGNORE_CASE)

/** Ktor's IllegalHeaderValueException message, which quotes the offending header value. */
private val HEADER_VALUE_QUOTED = Regex("""Header value '[^']*'""", RegexOption.DOT_MATCHES_ALL)

/** OkHttp's Headers.checkValue message, which echoes the offending header value after "in <name> value:". */
private val HEADER_VALUE_COLON = Regex("""(\bin [^\s]+ value):\s*.*""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))

/** What the platform's own network and TLS errors in [error]'s cause chain say; null when none of them is there. */
internal expect fun platformFailure(error: Throwable): GatewayFailure?
