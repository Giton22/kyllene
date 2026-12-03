package dev.hermeskotlin.wear

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkInfo
import kotlinx.coroutines.test.runTest
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.RealObject
import org.robolectric.shadows.ShadowNetwork
import org.robolectric.shadows.ShadowNetworkCapabilities
import org.robolectric.shadows.ShadowNetworkInfo
import org.robolectric.util.ReflectionHelpers
import org.webrtc.PeerConnectionFactory
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The options a watch call's WebRTC factory is made with, on the real [WatchCall.offer] path. Where the watch's
 * only Internet network is Bluetooth through the phone, libwebrtc's Android NetworkMonitor is off: started, it asks
 * the system for a cellular network (NetworkMonitorAutoDetect.requestMobileNetwork), which brought the watch's own
 * mobile data up under the call. Loopback stays ignored as it is without options (WebRTC's kDefaultNetworkIgnoreMask).
 * On a watch with Wi-Fi of its own, the factory is made as before, without options. WebRTC's natives aren't loaded
 * under Robolectric: its initialize does nothing here, and creating the factory records the options and stops there.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], instrumentedPackages = ["org.webrtc"], shadows = [WatchCallFactoryOptionsTest.ShadowFactory::class, WatchCallFactoryOptionsTest.ShadowFactoryBuilder::class])
class WatchCallFactoryOptionsTest {
    private val context: Context = RuntimeEnvironment.getApplication()
    private val connectivity = context.getSystemService(ConnectivityManager::class.java)
    private val shadow get() = shadowOf(connectivity)

    /** Where creating the factory stopped the call, with the options it had (none: null). */
    class Made(val options: PeerConnectionFactory.Options?) : RuntimeException("factory reached")

    @Implements(value = PeerConnectionFactory::class, isInAndroidSdk = false)
    class ShadowFactory {
        companion object {
            @JvmStatic
            @Implementation
            fun initialize(@Suppress("UNUSED_PARAMETER") options: PeerConnectionFactory.InitializationOptions) = Unit
        }
    }

    @Implements(value = PeerConnectionFactory.Builder::class, isInAndroidSdk = false)
    class ShadowFactoryBuilder {
        @RealObject
        lateinit var real: PeerConnectionFactory.Builder

        @Implementation
        fun createPeerConnectionFactory(): PeerConnectionFactory =
            throw Made(ReflectionHelpers.getField<PeerConnectionFactory.Options?>(real, "options"))
    }

    @Before
    fun noNetworks() {
        shadow.clearAllNetworks()
    }

    private fun network(id: Int, type: Int, transport: Int): Network {
        val network = ShadowNetwork.newInstance(id)
        shadow.addNetwork(network, ShadowNetworkInfo.newInstance(NetworkInfo.DetailedState.CONNECTED, type, 0, true, NetworkInfo.State.CONNECTED))
        val caps = ShadowNetworkCapabilities.newInstance()
        shadowOf(caps).addTransportType(transport)
        shadowOf(caps).addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        shadowOf(caps).addCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        shadow.setNetworkCapabilities(network, caps)
        return network
    }

    /** The options the call's factory was made with; a setup failure if the call never got that far. */
    private suspend fun factoryOptions(): PeerConnectionFactory.Options? {
        val call = WatchCall(context)
        try {
            call.offer()
        } catch (made: Made) {
            return made.options
        } finally {
            call.close()
        }
        error("setup: the call didn't reach its WebRTC factory")
    }

    @Test
    fun overTheBluetoothProxyAloneTheNetworkMonitorIsOffAndLoopbackStaysIgnored() = runTest {
        network(1, ConnectivityManager.TYPE_BLUETOOTH, NetworkCapabilities.TRANSPORT_BLUETOOTH)
        val options = factoryOptions()
        assertTrue(options?.disableNetworkMonitor == true, "the NetworkMonitor is on over the phone-proxied path (options: $options)")
        assertEquals(PeerConnectionFactory.Options.ADAPTER_TYPE_LOOPBACK, options.networkIgnoreMask)
    }

    @Test
    fun onWiFiOfItsOwnTheFactoryIsMadeAsBefore() = runTest {
        network(1, ConnectivityManager.TYPE_BLUETOOTH, NetworkCapabilities.TRANSPORT_BLUETOOTH)
        network(2, ConnectivityManager.TYPE_WIFI, NetworkCapabilities.TRANSPORT_WIFI)
        assertNull(factoryOptions(), "options changed for a watch on its own Wi-Fi")
    }
}
