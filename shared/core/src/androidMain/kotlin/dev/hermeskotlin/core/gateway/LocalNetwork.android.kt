package dev.hermeskotlin.core.gateway

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities

/** A phone is on the gateway's own network when its default network is Wi-Fi or Ethernet. */
class AndroidLocalNetwork(private val context: Context) : LocalNetwork {

    override fun onLocalNetwork(): Boolean {
        val manager = context.getSystemService(ConnectivityManager::class.java) ?: return false
        val capabilities = manager.getNetworkCapabilities(manager.activeNetwork) ?: return false
        return capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
    }
}
