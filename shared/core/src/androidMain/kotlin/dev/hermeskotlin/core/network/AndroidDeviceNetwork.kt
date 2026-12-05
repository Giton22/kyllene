package dev.hermeskotlin.core.network

import android.content.Context
import android.net.ConnectivityManager

/**
 * Online while Android has a default network. Whether it reaches the internet doesn't matter: a local network
 * without it is just where a gateway on the same Wi-Fi answers.
 */
class AndroidDeviceNetwork(context: Context) : DeviceNetwork {
    private val connectivity = context.getSystemService(ConnectivityManager::class.java)

    override fun online(): Boolean = runCatching { connectivity?.activeNetwork != null }.getOrNull() ?: true
}
