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

    /** Optional failure thrown before a matching request is registered. */
    var failRequest: ((NetworkRequest) -> RuntimeException?)? = null

    /** Optional hook run right after a request is registered (can fire callbacks synchronously). */
    var onRequest: ((NetworkRequest, ConnectivityManager.NetworkCallback) -> Unit)? = null

    @Implementation
    override fun requestNetwork(request: NetworkRequest, networkCallback: ConnectivityManager.NetworkCallback) {
        failRequest?.invoke(request)?.let { throw it }
        requests[networkCallback] = request
        super.requestNetwork(request, networkCallback)
        onRequest?.invoke(request, networkCallback)
    }

    @Implementation
    override fun requestNetwork(request: NetworkRequest, networkCallback: ConnectivityManager.NetworkCallback, timeoutMs: Int) {
        failRequest?.invoke(request)?.let { throw it }
        requests[networkCallback] = request
        super.requestNetwork(request, networkCallback, timeoutMs)
        onRequest?.invoke(request, networkCallback)
    }

    @Implementation
    override fun requestNetwork(request: NetworkRequest, networkCallback: ConnectivityManager.NetworkCallback, handler: Handler) {
        failRequest?.invoke(request)?.let { throw it }
        requests[networkCallback] = request
        super.requestNetwork(request, networkCallback, handler)
        onRequest?.invoke(request, networkCallback)
    }

    @Implementation
    override fun requestNetwork(request: NetworkRequest, networkCallback: ConnectivityManager.NetworkCallback, handler: Handler, timeoutMs: Int) {
        failRequest?.invoke(request)?.let { throw it }
        requests[networkCallback] = request
        super.requestNetwork(request, networkCallback, handler, timeoutMs)
        onRequest?.invoke(request, networkCallback)
    }

    @Implementation
    override fun bindProcessToNetwork(network: Network?): Boolean {
        if (network != null && network in failBind) return false
        val ok = super.bindProcessToNetwork(network)
        if (ok && network != null) bound += network
        return ok
    }
}
