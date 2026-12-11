package dev.hermeskotlin.core.gateway

import kotlin.test.Test
import kotlin.test.assertEquals

/** Which of a gateway's two addresses the socket is opened at. */
class GatewayEndpointsTest {

    private val public = "https://fields.siren-smelt.ts.net"
    private val local = "http://hermes.lan"

    private fun endpoints(home: Boolean) = GatewayEndpoints(LocalNetwork { home })

    @Test
    fun awayFromHomeThePublicAddressIsUsed() {
        val gateway = SavedGateway(url = public, localUrl = local)
        assertEquals(public, endpoints(false).resolve(gateway).value)
    }

    @Test
    fun atHomeTheLocalOneIs() {
        val gateway = SavedGateway(url = public, localUrl = local)
        assertEquals(local, endpoints(true).resolve(gateway).value)
    }

    @Test
    fun noLocalAddressMeansThePublicOneEverywhere() {
        val gateway = SavedGateway(url = public)
        assertEquals(public, endpoints(true).resolve(gateway).value)
    }

    @Test
    fun aTypoInTheSettingReachesThePublicAddressRatherThanFailing() {
        val gateway = SavedGateway(url = public, localUrl = "not an address")
        assertEquals(public, endpoints(true).resolve(gateway).value)
    }
}
