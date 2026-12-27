package dev.hermeskotlin.core.gateway

/**
 * A desktop is not put on a gateway's own network: a laptop that can reach the public address needs nothing else,
 * and one that can't hides its LAN behind the same Wi-Fi it already shares. Its own menu keeps the setting for the
 * app it shares its account with, without acting on it.
 */
class JvmLocalNetwork : LocalNetwork {
    override fun onLocalNetwork(): Boolean = false
}
