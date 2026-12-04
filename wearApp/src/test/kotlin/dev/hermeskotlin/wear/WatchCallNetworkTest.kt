package dev.hermeskotlin.wear

import android.app.Application
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkInfo
import kotlinx.coroutines.Job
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
import org.robolectric.shadow.api.Shadow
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
 * them. At call start the call asks for the watch's own Wi-Fi or mobile data, whatever networks it sees then (on a
 * paired watch often only the phone's Bluetooth proxy, the others switched off until an app asks). The first network
 * the process is bound to carries the whole call: no later network rebinds it, whichever callback reports one, and
 * after that bind only a request for that network's own transport stays held, so the platform can't move a request
 * that also allowed the other transport onto a newer network and let the first one go. A bind that fails doesn't
 * count. Nothing in time, a closed call or a late callback binds nothing. (`fastNetwork` is private: called here
 * through reflection, WebRTC's natives aren't loaded under Robolectric. The platform's side, which request hears of
 * which network, is played by the test from each request's transports.)
 */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, shadows = [RecordingConnectivity::class])
class WatchCallNetworkTest {
    private val context: Context = RuntimeEnvironment.getApplication()
    private val connectivity = context.getSystemService(ConnectivityManager::class.java)
    private val shadow get() = shadowOf(connectivity)
    private val recording get() = Shadow.extract<RecordingConnectivity>(connectivity)

    private val wifi = NetworkCapabilities.TRANSPORT_WIFI
    private val cellular = NetworkCapabilities.TRANSPORT_CELLULAR
    private val transports = listOf(wifi, cellular, NetworkCapabilities.TRANSPORT_ETHERNET, NetworkCapabilities.TRANSPORT_BLUETOOTH)

    @Before
    fun noNetworks() {
        shadow.clearAllNetworks()
    }

    /** A network the watch reports, connected and with Internet. */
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

    private fun bluetoothProxy() = network(1, ConnectivityManager.TYPE_BLUETOOTH, NetworkCapabilities.TRANSPORT_BLUETOOTH)
    private fun ownWifi() = network(2, ConnectivityManager.TYPE_WIFI, wifi)
    private fun ownCellular() = network(3, ConnectivityManager.TYPE_MOBILE, cellular)
    private fun ethernet() = network(4, ConnectivityManager.TYPE_ETHERNET, NetworkCapabilities.TRANSPORT_ETHERNET)

    private fun transportsOf(network: Network): Set<Int> {
        val caps = checkNotNull(connectivity.getNetworkCapabilities(network)) { "setup: $network has no capabilities" }
        return transports.filter(caps::hasTransport).toSet()
    }

    /** The transports each request the call still holds allows, one set per request. */
    private fun held(): List<Set<Int>> = shadow.networkCallbacks.map { callback ->
        val request = checkNotNull(recording.requests[callback]) { "a callback registered without requestNetwork" }
        assertTrue(request.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET), "a request without Internet")
        transports.filter(request::hasTransport).toSet()
    }

    /** The system brings [network] up: each request still held that it satisfies hears of it, as the platform tells them. */
    private fun TestScope.comesUp(network: Network) {
        val its = transportsOf(network)
        shadow.networkCallbacks.toList()
            .filter { callback -> recording.requests[callback]?.let { request -> its.any(request::hasTransport) } == true }
            .forEach { it.onAvailable(network) }
        runCurrent()
    }

    /** Every callback the call ever registered hears of [network], let go or not: a late or stray callback. */
    private fun TestScope.everyCallbackHears(network: Network) {
        recording.requests.keys.toList().forEach { it.onAvailable(network) }
        runCurrent()
    }

    /** WatchCall's own wait for a network (FAST_NETWORK_MS). */
    private val FAST_NETWORK_MS = 4_000L

    private val fastNetwork = WatchCall::class.java.getDeclaredMethod("fastNetwork", Continuation::class.java).apply { isAccessible = true }

    /** Starts the call's network step and lets it run up to its first wait. */
    private fun TestScope.start(call: WatchCall): Job =
        backgroundScope.launch { suspendCoroutineUninterceptedOrReturn<Any?> { fastNetwork.invoke(call, it) } }
            .also { runCurrent() }

    private fun TestScope.pastTheWait() {
        advanceTimeBy(FAST_NETWORK_MS + 1_000)
        runCurrent()
    }

    /** Between them, the requests held allow both the watch's own Wi-Fi and its mobile data. */
    private fun assertAsksForWifiAndMobileData(where: String) {
        val held = held()
        assertTrue(held.isNotEmpty(), "$where: asked for no network of the watch's own")
        assertTrue(held.any { wifi in it } && held.any { cellular in it }, "$where: not both Wi-Fi and mobile data asked for (held: $held)")
        assertNull(connectivity.boundNetworkForProcess, "$where: bound before any network came up")
    }

    @Test
    fun overTheBluetoothProxyAloneTheCallStillAsksForWiFiAndMobileData() = runTest {
        bluetoothProxy()
        start(WatchCall(context))
        assertAsksForWifiAndMobileData("Bluetooth proxy only")
    }

    @Test
    fun theActiveNetworkReportedOtherwiseTheCallStillAsks() = runTest {
        // The active network is a mobile one, not connected and without Internet (set first: the shadow keeps it as a
        // network of its own), and the phone's Bluetooth proxy is there beside it.
        shadow.setActiveNetworkInfo(ShadowNetworkInfo.newInstance(NetworkInfo.DetailedState.DISCONNECTED, ConnectivityManager.TYPE_MOBILE, 0, false, NetworkInfo.State.DISCONNECTED))
        bluetoothProxy()
        start(WatchCall(context))
        assertAsksForWifiAndMobileData("active network reported otherwise")
    }

    @Test
    fun onMobileDataAloneTheCallAsks() = runTest {
        ownCellular()
        start(WatchCall(context))
        assertAsksForWifiAndMobileData("mobile data only")
    }

    @Test
    fun onEthernetTheCallAsks() = runTest {
        ethernet()
        start(WatchCall(context))
        assertAsksForWifiAndMobileData("Ethernet")
    }

    @Test
    fun withNoNetworkReportedTheCallAsks() = runTest {
        start(WatchCall(context))
        assertAsksForWifiAndMobileData("no networks")
    }

    @Test
    fun onWiFiOfItsOwnTheCallAsksAndLetsGoAtTheTimeout() = runTest {
        bluetoothProxy()
        ownWifi()
        start(WatchCall(context))
        assertAsksForWifiAndMobileData("Bluetooth proxy and Wi-Fi")
        // None in time: every request goes, as before.
        pastTheWait()
        assertEquals(emptyList<Set<Int>>(), held())
        assertNull(connectivity.boundNetworkForProcess)
    }

    /** A call starts, then [first] and [second] come up in turn; returns the call. */
    private fun TestScope.firstThenSecond(first: Network, second: Network): WatchCall {
        val call = WatchCall(context)
        start(call)
        comesUp(first)
        assertEquals(first, connectivity.boundNetworkForProcess, "the first network up wasn't bound")
        comesUp(second)
        everyCallbackHears(second)
        return call
    }

    private fun assertOnlyFirst(first: Network, why: String) {
        assertEquals(first, connectivity.boundNetworkForProcess, why)
        assertEquals(listOf(first), recording.bound, "the process was bound again ($why)")
    }

    /** After the first bind, a request is still held for its network, and none that another transport satisfies. */
    private fun assertOnlyItsTransportHeld(first: Network) {
        val its = transportsOf(first)
        val held = held()
        assertTrue(held.isNotEmpty(), "the first network's request was let go: the system may tear it down under the call")
        assertTrue(held.all { it == its }, "a request another transport satisfies is still held, which the platform may move off the first network (held: $held)")
    }

    @Test
    fun mobileDataFirstCarriesTheCallWhenWiFiComesUpLater() = runTest {
        bluetoothProxy()
        val cell = ownCellular()
        firstThenSecond(cell, ownWifi())
        assertOnlyFirst(cell, "Wi-Fi coming up later rebound the call")
        assertOnlyItsTransportHeld(cell)
        // Past the wait, still the call's.
        pastTheWait()
        assertOnlyFirst(cell, "the bound network was let go at the timeout")
        assertOnlyItsTransportHeld(cell)
    }

    @Test
    fun wiFiFirstCarriesTheCallWhenMobileDataComesUpLater() = runTest {
        bluetoothProxy()
        val wlan = ownWifi()
        firstThenSecond(wlan, ownCellular())
        assertOnlyFirst(wlan, "mobile data coming up later rebound the call")
        assertOnlyItsTransportHeld(wlan)
        pastTheWait()
        assertOnlyFirst(wlan, "the bound network was let go at the timeout")
        assertOnlyItsTransportHeld(wlan)
    }

    @Test
    fun onMobileDataOfItsOwnWiFiComingUpLaterDoesNotRebind() = runTest {
        // Without the Bluetooth proxy: the watch's own mobile data is all it reports.
        val cell = ownCellular()
        firstThenSecond(cell, ownWifi())
        assertOnlyFirst(cell, "Wi-Fi coming up later rebound the call")
        assertOnlyItsTransportHeld(cell)
    }

    @Test
    fun aBindThatFailsDoesNotCountAndTheNextNetworkIsTheCalls() = runTest {
        bluetoothProxy()
        val cell = ownCellular()
        val wlan = ownWifi()
        recording.failBind.add(cell)
        start(WatchCall(context))
        comesUp(cell)
        assertNull(connectivity.boundNetworkForProcess)
        assertAsksForWifiAndMobileData("after a failed bind")
        comesUp(wlan)
        assertEquals(wlan, connectivity.boundNetworkForProcess, "the network after a failed bind wasn't bound")
        // The failed one, now bindable, comes back: no rebind.
        recording.failBind.clear()
        everyCallbackHears(cell)
        assertOnlyFirst(wlan, "a network after the first bind rebound the call")
        assertOnlyItsTransportHeld(wlan)
    }

    @Test
    fun aBindThatFailsWithNothingElseInTimeLetsEverythingGo() = runTest {
        bluetoothProxy()
        val cell = ownCellular()
        recording.failBind.add(cell)
        start(WatchCall(context))
        assertAsksForWifiAndMobileData("Bluetooth proxy only")
        comesUp(cell)
        pastTheWait()
        assertEquals(emptyList<Set<Int>>(), held())
        recording.failBind.clear()
        everyCallbackHears(cell)
        everyCallbackHears(ownWifi())
        assertNull(connectivity.boundNetworkForProcess, "a callback after the timeout bound the process")
        assertEquals(emptyList<Network>(), recording.bound)
    }

    @Test
    fun nothingInTimeLetsEveryRequestGoAndALateCallbackBindsNothing() = runTest {
        bluetoothProxy()
        start(WatchCall(context))
        assertAsksForWifiAndMobileData("Bluetooth proxy only")
        pastTheWait()
        assertEquals(emptyList<Set<Int>>(), held())
        everyCallbackHears(ownWifi())
        everyCallbackHears(ownCellular())
        assertNull(connectivity.boundNetworkForProcess, "a callback after the timeout bound the process")
        assertEquals(emptyList<Set<Int>>(), held())
    }

    @Test
    fun closingTheCallUnbindsLetsGoAndALateCallbackBindsNothing() = runTest {
        bluetoothProxy()
        val cell = ownCellular()
        val call = WatchCall(context)
        start(call)
        comesUp(cell)
        assertEquals(cell, connectivity.boundNetworkForProcess)
        call.close()
        assertNull(connectivity.boundNetworkForProcess, "the process stayed bound after the call")
        assertEquals(emptyList<Set<Int>>(), held())
        everyCallbackHears(ownWifi())
        everyCallbackHears(cell)
        pastTheWait()
        assertNull(connectivity.boundNetworkForProcess, "a callback after the call bound the process")
        assertEquals(listOf(cell), recording.bound)
    }

    @Test
    fun closingWhileWaitingLetsGoAndALateCallbackBindsNothing() = runTest {
        bluetoothProxy()
        val call = WatchCall(context)
        start(call)
        assertAsksForWifiAndMobileData("Bluetooth proxy only")
        call.close()
        assertEquals(emptyList<Set<Int>>(), held())
        everyCallbackHears(ownCellular())
        pastTheWait()
        assertNull(connectivity.boundNetworkForProcess, "a callback after the call bound the process")
        assertEquals(emptyList<Network>(), recording.bound)
    }

    @Test
    fun theFirstNetworkLostIsNotReplacedMidCall() = runTest {
        bluetoothProxy()
        val cell = ownCellular()
        start(WatchCall(context))
        comesUp(cell)
        recording.requests.keys.toList().forEach { it.onLost(cell) }
        runCurrent()
        assertNull(connectivity.boundNetworkForProcess, "still bound to a lost network")
        assertEquals(emptyList<Set<Int>>(), held(), "the lost network's request stayed held")
        everyCallbackHears(ownWifi())
        assertNull(connectivity.boundNetworkForProcess, "another network rebound the call after the first was lost")
        assertEquals(listOf(cell), recording.bound)
    }

    @Test
    fun cancellingWhileWaitingLetsGoAndALateCallbackBindsNothing() = runTest {
        bluetoothProxy()
        val job = start(WatchCall(context))
        assertAsksForWifiAndMobileData("Bluetooth proxy only")
        job.cancel()
        runCurrent()
        assertEquals(emptyList<Set<Int>>(), held(), "requests stayed held after cancellation")
        everyCallbackHears(ownWifi())
        everyCallbackHears(ownCellular())
        assertNull(connectivity.boundNetworkForProcess, "a callback after cancellation bound the process")
        assertEquals(emptyList<Network>(), recording.bound)
    }

    @Test
    fun aNetworkAvailableDuringRegistrationBindsAndSkipsTheOtherTransport() = runTest {
        val wlan = ownWifi()
        recording.onRequest = { request, callback ->
            if (request.hasTransport(wifi)) callback.onAvailable(wlan)
        }
        start(WatchCall(context))
        assertOnlyFirst(wlan, "a network reported during requestNetwork wasn't bound")
        assertOnlyItsTransportHeld(wlan)
        assertEquals(1, recording.requests.size, "the other transport was still requested after binding")
    }

    @Test
    fun aFailedSecondRequestReleasesTheFirstAndBindsNothing() = runTest {
        bluetoothProxy()
        val wlan = ownWifi()
        recording.failRequest = { request ->
            if (request.hasTransport(cellular)) SecurityException("simulated limit") else null
        }
        start(WatchCall(context))
        assertEquals(emptyList<Set<Int>>(), held(), "the first request stayed held after the second threw")
        everyCallbackHears(wlan)
        assertNull(connectivity.boundNetworkForProcess, "a callback after rollback bound the process")
        assertEquals(emptyList<Network>(), recording.bound)
    }

    @Test
    fun aCallClosedFirstAsksForNothing() = runTest {
        ownWifi()
        val call = WatchCall(context)
        call.close()
        start(call)
        assertTrue(shadow.networkCallbacks.isEmpty())
        assertTrue(recording.requests.isEmpty())
    }
}
