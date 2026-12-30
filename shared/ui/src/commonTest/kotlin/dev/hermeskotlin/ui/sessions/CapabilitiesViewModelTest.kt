package dev.hermeskotlin.ui.sessions

import dev.hermeskotlin.core.connection.ConnectionState
import dev.hermeskotlin.core.rpc.JsonRpcClient
import dev.hermeskotlin.core.rpc.RpcTransport
import dev.hermeskotlin.ui.resources.*
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.serialization.json.JsonObject
import dev.hermeskotlin.core.capabilities.CapabilitiesApi
import dev.hermeskotlin.core.gateway.SavedGateway
import dev.hermeskotlin.core.network.createHttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockEngineConfig
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalCoroutinesApi::class)
class CapabilitiesViewModelTest {
    @Test
    fun signInTracksTheActiveGatewayAndCancelsOnTapDisconnectOrProfileChange() = runTest(dispatcher) {
        val config = MockEngineConfig().apply {
            dispatcher = this@CapabilitiesViewModelTest.dispatcher
            addHandler {
                val body = if (it.url.encodedPath == "/api/mcp/servers") {
                    """{"servers":[{"name":"docs","transport":"http","auth":"oauth"}]}"""
                } else "[]"
                respond(body, HttpStatusCode.OK, json)
            }
        }
        val vm = CapabilitiesViewModel(CapabilitiesApi(createHttpClient(MockEngine(config))))
        vm.bind(gateway, "old")
        vm.selectTab(CapabilityTab.Mcp)
        val server = vm.state.first { it.servers.items != null }.servers.items!!.single()
        val client = JsonRpcClient(object : RpcTransport {
            override val incoming = emptyFlow<String>()
            override suspend fun send(text: String) = Unit
            override suspend fun close(code: Short, reason: String) = Unit
        })
        val socket = ConnectionState.Connected(client, JsonObject(emptyMap()), gateway.gatewayUrl)
        val connection = MutableStateFlow<ConnectionState>(ConnectionState.Idle)
        var cancelled = 0
        fun tap() = vm.signIn(server, connection) { _, profile ->
            assertEquals("old", profile)
            try { awaitCancellation() } finally { cancelled++ }
        }
        tap()
        assertEquals(said(Res.string.inbox_not_connected), vm.state.value.message)
        connection.value = socket.copy(gateway = SavedGateway("https://other.example.org").gatewayUrl)
        tap()
        assertEquals(null, vm.state.value.signingIn)
        connection.value = socket
        tap()
        assertEquals("docs", vm.state.value.signingIn)
        tap()
        assertEquals(null, vm.state.value.signingIn)
        tap()
        connection.value = ConnectionState.Idle
        assertEquals(null, vm.state.value.signingIn)
        connection.value = socket
        tap()
        vm.bind(gateway, "new")
        assertEquals(null, vm.state.value.signingIn)
        assertEquals(3, cancelled)
    }


    private val dispatcher = UnconfinedTestDispatcher()
    private val gateway = SavedGateway("https://hermes.example.ts.net")
    private val json = headersOf(HttpHeaders.ContentType, "application/json")

    @BeforeTest fun setUp() = Dispatchers.setMain(dispatcher)
    @AfterTest fun tearDown() = Dispatchers.resetMain()

    @Test
    fun aLateAnswerForThePreviousProfileIsDropped() = runTest(dispatcher) {
        val releaseOld = CompletableDeferred<Unit>()
        val oldAsked = CompletableDeferred<Unit>()
        val oldAnswered = CompletableDeferred<Unit>()
        // On the test dispatcher, so the late answer arrives in order and nothing is left on another thread.
        val config = MockEngineConfig()
        config.dispatcher = dispatcher
        config.addHandler { request ->
            val profile = request.url.parameters["profile"]
            if (profile == "old") {
                oldAsked.complete(Unit)
                // Finishes either way: released, or cancelled with the binding.
                try { releaseOld.await() } finally { oldAnswered.complete(Unit) }
            }
            respond("""[{"name":"$profile-skill"}]""", HttpStatusCode.OK, json)
        }
        val api = CapabilitiesApi(createHttpClient(MockEngine(config)))
        val vm = CapabilitiesViewModel(api)

        vm.bind(gateway, "old")
        oldAsked.await()
        vm.bind(gateway, "new")
        vm.state.first { it.skills.items != null }
        releaseOld.complete(Unit)
        oldAnswered.await()

        assertEquals(listOf("new-skill"), vm.state.value.skills.items?.map { it.name })
    }
}
