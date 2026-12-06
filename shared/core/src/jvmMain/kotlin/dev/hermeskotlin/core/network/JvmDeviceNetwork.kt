package dev.hermeskotlin.core.network

import java.net.NetworkInterface

/** Online while any network interface besides loopback is up. */
object JvmDeviceNetwork : DeviceNetwork {
    override fun online(): Boolean = runCatching {
        NetworkInterface.getNetworkInterfaces()?.asSequence()?.any { it.isUp && !it.isLoopback }
    }.getOrNull() ?: true
}
