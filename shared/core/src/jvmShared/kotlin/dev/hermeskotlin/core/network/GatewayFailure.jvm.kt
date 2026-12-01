package dev.hermeskotlin.core.network

import dev.hermeskotlin.core.network.GatewayFailure.Tls
import dev.hermeskotlin.core.network.GatewayFailure.Unreachable
import io.ktor.client.network.sockets.ConnectTimeoutException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.PortUnreachableException
import java.net.ProtocolException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.security.cert.CertPathValidatorException
import java.security.cert.CertificateExpiredException
import java.security.cert.CertificateNotYetValidException
import javax.net.ssl.SSLException
import javax.net.ssl.SSLPeerUnverifiedException

// OkHttp and Ktor wrap what the socket threw, so the whole cause chain is read. Android and the desktop both use
// OkHttp, so the same types come up on both.
internal actual fun platformFailure(error: Throwable): GatewayFailure? {
    val chain = generateSequence(error) { it.cause?.takeIf { cause -> cause !== it } }.take(MAX_CAUSES).toList()
    // Any TLS failure means something answered, whatever else the chain holds.
    if (chain.any { it is SSLException }) return Tls(tlsKind(chain))
    return when {
        chain.any { it is UnknownHostException } -> Unreachable(Unreachable.Kind.HostNotFound)
        // "Network is unreachable" (ENETUNREACH, as Android and the JDK both word it) is about this address's route
        // only: a VPN's addresses can have none while the local network works. No network at all is the device's
        // to say (DeviceNetwork).
        chain.any { it is NoRouteToHostException || it is PortUnreachableException } ||
            chain.any { it.message?.contains(NO_NETWORK, ignoreCase = true) == true || it.message?.contains("ENETUNREACH") == true } ->
            Unreachable(Unreachable.Kind.NoRoute)
        // Ktor's connect timeout is a ConnectException of its own; a bare one is a refusal. A bare SocketTimeoutException
        // is a connect timeout when it says so, as Ktor tells them apart; one waiting for a reply means something is there.
        chain.any { it is ConnectTimeoutException || it is SocketTimeoutException && it.message?.contains("connect", ignoreCase = true) == true } ->
            Unreachable(Unreachable.Kind.ConnectTimeout)
        chain.any { it is ConnectException } -> Unreachable(Unreachable.Kind.Refused)
        chain.any { it is SocketTimeoutException } -> GatewayFailure.NoResponse
        chain.any { it is ProtocolException } -> GatewayFailure.UnexpectedReply
        else -> null
    }
}

private fun tlsKind(chain: List<Throwable>): Tls.Kind = when {
    chain.any { it is CertificateExpiredException || it is CertificateNotYetValidException } ||
        chain.any { it is CertPathValidatorException && it.reason == CertPathValidatorException.BasicReason.EXPIRED } -> Tls.Kind.Expired
    // OkHttp's "Hostname … not verified", and the JDK's own check.
    chain.any { it is SSLPeerUnverifiedException } || chain.any { it.message?.contains("No subject alternative") == true } -> Tls.Kind.HostnameMismatch
    // "PKIX path building failed" on the desktop, "Trust anchor for certification path not found" on Android.
    chain.any { it is CertPathValidatorException } || chain.any { it.message?.let { m -> "PKIX" in m || "Trust anchor" in m } == true } -> Tls.Kind.Untrusted
    else -> Tls.Kind.Handshake
}

private const val NO_NETWORK = "Network is unreachable"

private const val MAX_CAUSES = 8
