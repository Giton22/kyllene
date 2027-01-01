package dev.hermeskotlin.core.models

import dev.hermeskotlin.core.connection.ConnectionState
import dev.hermeskotlin.core.gateway.GatewayUrl
import dev.hermeskotlin.core.rpc.FakeGateway
import dev.hermeskotlin.core.rpc.RpcException
import dev.hermeskotlin.core.rpc.param
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ModelsApiTest {

    /** OpenRouter without prices, as a normal `model.options` answers from a cold gateway cache. */
    private val bare = """{"providers":[{"slug":"openrouter","name":"OpenRouter","models":["a/m1","a/m2"]}]}"""

    /** The same with prices, as `refresh: true` answers. */
    private val priced = """{"providers":[{"slug":"openrouter","name":"OpenRouter","models":["a/m1","a/m2"],
        "pricing":{"a/m1":{"input":"${'$'}1","output":"${'$'}2","free":false}}}]}"""

    private fun FakeGateway.refreshes() = sent("model.options").count { it.param("refresh") == "true" }

    @Test
    fun malformedCatalogShellFailsButValidCatalogWithoutQuotaSucceeds() = runTest {
        val gateway = FakeGateway(backgroundScope)
        val connection = gateway.start()
        val api = ModelsApi(connection)
        val connected = connection.state.value as ConnectionState.Connected
        for (wire in listOf("null", "[]", "42", "{}", "{\"providers\":null}", "{\"providers\":{}}")) {
            gateway.answer = { wire }
            assertFailsWith<RpcException>(wire) { api.subscriptions(connected, null) }
            assertTrue(api.options(FakeGateway.URL).providers.isEmpty())
        }
        for (wire in listOf("""{"providers":[]}""", """{"providers":[null,42,{"slug":"no-quota","models":[]}]}""")) {
            gateway.answer = { wire }
            assertTrue(api.subscriptions(connected, null).isEmpty())
        }
    }

    @Test
    fun aRefreshBringsThePricesOncePerConnection() = runTest {
        val gateway = FakeGateway(backgroundScope)
        gateway.answer = { call -> if (call.param("refresh") == "true") priced else bare }
        val api = ModelsApi(gateway.start())

        val catalog = api.options(FakeGateway.URL)
        assertNull(catalog.find("openrouter", "a/m1")!!.price)
        assertEquals(mapOf("openrouter/a/m1" to "$1 / $2"), api.missingPrices(FakeGateway.URL, catalog))
        assertEquals(1, gateway.refreshes())

        // Later loads get the prices without asking again.
        val again = api.options(FakeGateway.URL)
        assertEquals("$1 / $2", again.find("openrouter", "a/m1")!!.price)
        assertNull(api.missingPrices(FakeGateway.URL, api.options(FakeGateway.URL).copy(providers = catalog.providers)))
        assertEquals(1, gateway.refreshes())
    }

    @Test
    fun aCatalogWithPricesAsksNothing() = runTest {
        val gateway = FakeGateway(backgroundScope)
        gateway.answer = { priced }
        val api = ModelsApi(gateway.start())
        assertNull(api.missingPrices(FakeGateway.URL, api.options(FakeGateway.URL)))
        assertEquals(0, gateway.refreshes())
    }

    @Test
    fun aFailedRefreshIsntRepeatedOnTheSameConnection() = runTest {
        val gateway = FakeGateway(backgroundScope)
        gateway.answer = { call -> if (call.param("refresh") == "true") "error:5033" else bare }
        val api = ModelsApi(gateway.start())
        val catalog = api.options(FakeGateway.URL)
        assertFailsWith<RpcException> { api.missingPrices(FakeGateway.URL, catalog) }
        assertNull(api.missingPrices(FakeGateway.URL, catalog))
        assertEquals(1, gateway.refreshes())
    }

    @Test
    fun eachProfileIsAskedOnItsOwn() = runTest {
        val gateway = FakeGateway(backgroundScope)
        gateway.answer = { call -> if (call.param("refresh") == "true") priced else bare }
        val api = ModelsApi(gateway.start())
        api.missingPrices(FakeGateway.URL, api.options(FakeGateway.URL))
        api.missingPrices(FakeGateway.URL, api.options(FakeGateway.URL, profile = "work"), profile = "work")
        assertEquals(2, gateway.refreshes())
        assertEquals("work", gateway.sent("model.options").last().param("profile"))
    }

    @Test
    fun cachedQuotaUsesStockOptionsAndDoesNotRetainMissingWindows() = runTest {
        val gateway = FakeGateway(backgroundScope)
        var wire = """{"providers":[{"slug":"openai-codex","usage":{"windows":[{"label":"Session","used_percent":25}]}}]}"""
        gateway.answer = { call -> if (call.method == "model.options") wire else "{}" }
        val connection = gateway.start()
        val api = ModelsApi(connection)
        val connected = connection.state.value as ConnectionState.Connected
        assertEquals(25.0, api.subscriptions(connected, "work").single().windows.single().usedPercent)
        val request = gateway.sent("model.options").single()
        assertEquals("work", request.param("profile"))
        assertNull(request.param("refresh"))
        assertEquals(setOf("profile"), (request["params"] as kotlinx.serialization.json.JsonObject).keys)
        assertEquals(0, gateway.sent("session.account_usage").size)
        wire = """{"providers":[{"slug":"openai-codex"}]}"""
        assertTrue(api.subscriptions(connected, "work").isEmpty())
        assertEquals(0, gateway.refreshes())
    }

    @Test
    fun quotaReadCannotUseAReplacementSocket() = runTest {
        val gateway = FakeGateway(backgroundScope)
        val connection = gateway.start()
        val connected = connection.state.value as ConnectionState.Connected
        gateway.socket.serverClose(1006)
        connection.state.first { it is ConnectionState.Connected && it !== connected }
        assertFailsWith<RpcException> { ModelsApi(connection).subscriptions(connected, "work") }
        assertTrue(gateway.sent("model.options").isEmpty())
    }

    @Test
    fun aGatewayIsOnlyAskedForItsOwnModels() = runTest {
        val gateway = FakeGateway(backgroundScope)
        gateway.answer = { bare }
        val connection = gateway.start()
        val api = ModelsApi(connection)
        val catalog = api.options(FakeGateway.URL, profile = "work")

        // The user goes to another gateway before the prices are asked for.
        val other = GatewayUrl.parse("https://other.example")
        connection.start(other)
        connection.state.first { it is ConnectionState.Connected && it.gateway == other }
        assertFailsWith<RpcException> { api.missingPrices(FakeGateway.URL, catalog, profile = "work") }
        assertFailsWith<RpcException> { api.options(FakeGateway.URL, profile = "work") }
        assertEquals(1, gateway.sent("model.options").size)
        api.options(other)
        assertEquals(2, gateway.sent("model.options").size)
    }

    @Test
    fun aNewConnectionAsksAgain() = runTest {
        val gateway = FakeGateway(backgroundScope)
        gateway.answer = { call -> if (call.param("refresh") == "true") priced else bare }
        val connection = gateway.start()
        val api = ModelsApi(connection)
        api.missingPrices(FakeGateway.URL, api.options(FakeGateway.URL))

        val before = (connection.state.value as ConnectionState.Connected).client
        gateway.socket.serverClose(1006)
        connection.state.first { it is ConnectionState.Connected && it.client !== before }

        // The old connection's prices are gone with it: the new one is asked afresh.
        assertNull(api.options(FakeGateway.URL).find("openrouter", "a/m1")!!.price)
        assertEquals(mapOf("openrouter/a/m1" to "$1 / $2"), api.missingPrices(FakeGateway.URL, api.options(FakeGateway.URL)))
        assertEquals(2, gateway.refreshes())
    }
}
