package dev.hermeskotlin.core.gateway

/**
 * Whether this device is on the gateway's own network right now — a phone on the home Wi-Fi, say.
 *
 * The SSID is deliberately not consulted: reading it needs location services on, and a renamed or MAC-randomised
 * network would then look like somewhere else while the phone is in fact at home.
 */
fun interface LocalNetwork {

    fun onLocalNetwork(): Boolean

    companion object {
        /** For a platform that can't tell: never at home, so a gateway is always reached at its public address. */
        val Never = LocalNetwork { false }
    }
}

/**
 * Which of a gateway's addresses to open the socket at: its [SavedGateway.localUrl] while this device is on the
 * gateway's own network, its public [SavedGateway.url] everywhere else.
 *
 * The public address stays the gateway's identity — its session, its chats, its profiles — so the local address is
 * a transport choice rather than a second gateway. When it stops answering, [LocalAddressFallback] says when to go
 * back to the public one.
 */
class GatewayEndpoints(private val network: LocalNetwork) {

    fun resolve(gateway: SavedGateway): GatewayUrl {
        if (!network.onLocalNetwork()) return gateway.gatewayUrl
        return gateway.localGatewayUrl ?: gateway.gatewayUrl
    }
}
