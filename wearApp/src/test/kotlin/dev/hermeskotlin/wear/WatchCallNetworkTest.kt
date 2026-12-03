package dev.hermeskotlin.wear

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkInfo
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNetwork
import org.robolectric.shadows.ShadowNetworkCapabilities
import org.robolectric.shadows.ShadowNetworkInfo
import kotlin.coroutines.Continuation
import kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A watch call's network ([WatchCall] `fastNetwork`), against the watch's networks as ConnectivityManager reports
 * them. Where the watch's only Internet network is Bluetooth through the phone (Wear OS's default), the call leaves
 * that path alone: it asks for no Wi-Fi or mobile network and binds the process to none, so nothing moves the call
 * onto another network. Where the watch is on Wi-Fi of its own, it still asks for it as before; a call closed first
 * asks for nothing. The networks are read from all of them, not only the active one, which Wear may report as
 * something else or nothing. (`fastNetwork` is private: called here through reflection, WebRTC's natives aren't
 * loaded under Robolectric.)
 */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class WatchCallNetworkTest {
    private val context: Context = RuntimeEnvironment.getApplication()
    private val connectivity = context.getSystemService(ConnectivityManager::class.java)
    private val shadow get() = shadowOf(connectivity)

    @Before
    fun noNetworks() {
        shadow.clearAllNetworks()
    }

    private fun network(id: Int, type: Int, vararg transports: Int): Network {
        val network = ShadowNetwork.newInstance(id)
        shadow.addNetwork(network, ShadowNetworkInfo.newInstance(NetworkInfo.DetailedState.CONNECTED, type, 0, true, NetworkInfo.State.CONNECTED))
        val caps = ShadowNetworkCapabilities.newInstance()
        transports.forEach { shadowOf(caps).addTransportType(it) }
        shadowOf(caps).addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        shadowOf(caps).addCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        shadow.setNetworkCapabilities(network, caps)
        return network
    }

    /** WatchCall's own wait for a network (FAST_NETWORK_MS). */
    private val FAST_NETWORK_MS = 4_000L

    private val fastNetwork = WatchCall::class.java.getDeclaredMethod("fastNetwork", Continuation::class.java).apply { isAccessible = true }

    /** Starts the call's network step and lets it run up to its first wait. */
    private fun TestScope.start(call: WatchCall) {
        backgroundScope.launch { suspendCoroutineUninterceptedOrReturn<Any?> { fastNetwork.invoke(call, it) } }
        runCurrent()
    }

    @Test
    fun onlyBluetoothThroughThePhoneTheCallAsksForNoOtherNetworkAndBindsNone() = runTest {
        network(1, ConnectivityManager.TYPE_BLUETOOTH, NetworkCapabilities.TRANSPORT_BLUETOOTH)
        start(WatchCall(context))
        assertEquals(0, shadow.networkCallbacks.size, "asked for Wi-Fi or mobile data over the phone-proxied path")
        advanceTimeBy(FAST_NETWORK_MS + 1_000)
        runCurrent()
        assertNull(connectivity.boundNetworkForProcess)
        assertEquals(0, shadow.networkCallbacks.size)
    }

    @Test
    fun theActiveNetworkReportedOtherwiseTheBluetoothPathStillDecides() = runTest {
        // The active network is a mobile one, not connected and without Internet (set first: the shadow keeps it as a
        // network of its own), and the phone's Bluetooth proxy is there beside it.
        shadow.setActiveNetworkInfo(ShadowNetworkInfo.newInstance(NetworkInfo.DetailedState.DISCONNECTED, ConnectivityManager.TYPE_MOBILE, 0, false, NetworkInfo.State.DISCONNECTED))
        val proxy = network(1, ConnectivityManager.TYPE_BLUETOOTH, NetworkCapabilities.TRANSPORT_BLUETOOTH)
        @Suppress("DEPRECATION")
        check(connectivity.activeNetworkInfo?.type == ConnectivityManager.TYPE_MOBILE && proxy in connectivity.allNetworks) {
            "setup: the active network must be the mobile one, with the Bluetooth proxy among the networks"
        }
        start(WatchCall(context))
        assertEquals(0, shadow.networkCallbacks.size, "asked for Wi-Fi or mobile data over the phone-proxied path")
    }

    @Test
    fun onWiFiOfItsOwnTheCallStillAsksForItAsBefore() = runTest {
        network(1, ConnectivityManager.TYPE_BLUETOOTH, NetworkCapabilities.TRANSPORT_BLUETOOTH)
        network(2, ConnectivityManager.TYPE_WIFI, NetworkCapabilities.TRANSPORT_WIFI)
        start(WatchCall(context))
        assertEquals(1, shadow.networkCallbacks.size, "the watch's own Wi-Fi wasn't asked for")
        // None in time: the request goes, as before.
        advanceTimeBy(FAST_NETWORK_MS + 1_000)
        runCurrent()
        assertEquals(0, shadow.networkCallbacks.size)
    }

    @Test
    fun aCallClosedFirstAsksForNothing() = runTest {
        network(2, ConnectivityManager.TYPE_WIFI, NetworkCapabilities.TRANSPORT_WIFI)
        val call = WatchCall(context)
        call.close()
        start(call)
        assertTrue(shadow.networkCallbacks.isEmpty())
    }
}
