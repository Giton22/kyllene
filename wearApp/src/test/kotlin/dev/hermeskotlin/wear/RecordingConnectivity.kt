package dev.hermeskotlin.wear

import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkRequest
import android.os.Handler
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowConnectivityManager

/**
 * Robolectric's ConnectivityManager, which also keeps the request each callback was registered with and every callback
 * ever registered (so a test can call one back after it was let go), records each process binding, and lets a test
 * make binding to a given network fail, as `bindProcessToNetwork` may.
 */
@Implements(ConnectivityManager::class)
class RecordingConnectivity : ShadowConnectivityManager() {
    /** Each callback ever registered, in order, with its request. */
    val requests = LinkedHashMap<ConnectivityManager.NetworkCallback, NetworkRequest>()

    /** Networks the process was bound to, in order: successful bindings only, not clearing one. */
    val bound = mutableListOf<Network>()

    /** Binding to one of these fails. */
    val failBind = mutableSetOf<Network>()

    @Implementation
    override fun requestNetwork(request: NetworkRequest, networkCallback: ConnectivityManager.NetworkCallback) {
        requests[networkCallback] = request
        super.requestNetwork(request, networkCallback)
    }

    @Implementation
    override fun requestNetwork(request: NetworkRequest, networkCallback: ConnectivityManager.NetworkCallback, timeoutMs: Int) {
        requests[networkCallback] = request
        super.requestNetwork(request, networkCallback, timeoutMs)
    }

    @Implementation
    override fun requestNetwork(request: NetworkRequest, networkCallback: ConnectivityManager.NetworkCallback, handler: Handler) {
        requests[networkCallback] = request
        super.requestNetwork(request, networkCallback, handler)
    }

    @Implementation
    override fun requestNetwork(request: NetworkRequest, networkCallback: ConnectivityManager.NetworkCallback, handler: Handler, timeoutMs: Int) {
        requests[networkCallback] = request
        super.requestNetwork(request, networkCallback, handler, timeoutMs)
    }

    @Implementation
    override fun bindProcessToNetwork(network: Network?): Boolean {
        if (network != null && network in failBind) return false
        val ok = super.bindProcessToNetwork(network)
        if (ok && network != null) bound += network
        return ok
    }
}
