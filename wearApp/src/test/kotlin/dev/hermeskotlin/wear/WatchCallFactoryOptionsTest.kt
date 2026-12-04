package dev.hermeskotlin.wear

import android.app.Application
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
import kotlin.test.assertTrue

/**
 * The options a watch call's WebRTC factory is made with, on the real [WatchCall.offer] path. libwebrtc's Android
 * NetworkMonitor is off for every watch call, whatever networks the watch reports, as on the phone (liveCallOptions):
 * started, it asks the system for a cellular network of its own (NetworkMonitorAutoDetect.requestMobileNetwork) and
 * follows network changes, apart from the one network the call binds. Loopback stays ignored as it is without options
 * (WebRTC's kDefaultNetworkIgnoreMask), and nothing else is. WebRTC's natives aren't loaded under Robolectric: its
 * initialize does nothing here, and creating the factory records the options and stops there.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, instrumentedPackages = ["org.webrtc"], shadows = [WatchCallFactoryOptionsTest.ShadowFactory::class, WatchCallFactoryOptionsTest.ShadowFactoryBuilder::class])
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

    /** The factory's options are WebRTC's monitor off and loopback alone ignored. */
    private fun assertMonitorOffLoopbackIgnored(options: PeerConnectionFactory.Options?, where: String) {
        assertTrue(options?.disableNetworkMonitor == true, "$where: the NetworkMonitor is on (options: $options)")
        assertEquals(PeerConnectionFactory.Options.ADAPTER_TYPE_LOOPBACK, options.networkIgnoreMask, "$where: the interfaces ignored changed")
    }

    @Test
    fun overTheBluetoothProxyAloneTheNetworkMonitorIsOffAndLoopbackStaysIgnored() = runTest {
        network(1, ConnectivityManager.TYPE_BLUETOOTH, NetworkCapabilities.TRANSPORT_BLUETOOTH)
        assertMonitorOffLoopbackIgnored(factoryOptions(), "Bluetooth proxy only")
    }

    @Test
    fun onWiFiOfItsOwnTheNetworkMonitorIsOffToo() = runTest {
        network(1, ConnectivityManager.TYPE_BLUETOOTH, NetworkCapabilities.TRANSPORT_BLUETOOTH)
        network(2, ConnectivityManager.TYPE_WIFI, NetworkCapabilities.TRANSPORT_WIFI)
        assertMonitorOffLoopbackIgnored(factoryOptions(), "Bluetooth proxy and Wi-Fi")
    }

    @Test
    fun onMobileDataAloneTheNetworkMonitorIsOff() = runTest {
        network(3, ConnectivityManager.TYPE_MOBILE, NetworkCapabilities.TRANSPORT_CELLULAR)
        assertMonitorOffLoopbackIgnored(factoryOptions(), "mobile data only")
    }

    @Test
    fun onEthernetTheNetworkMonitorIsOff() = runTest {
        network(4, ConnectivityManager.TYPE_ETHERNET, NetworkCapabilities.TRANSPORT_ETHERNET)
        assertMonitorOffLoopbackIgnored(factoryOptions(), "Ethernet")
    }

    @Test
    fun withNoNetworkReportedTheNetworkMonitorIsOff() = runTest {
        assertMonitorOffLoopbackIgnored(factoryOptions(), "no networks")
    }
}
