package dev.hermeskotlin.ui.settings

import dev.hermeskotlin.core.auth.AuthApi
import dev.hermeskotlin.core.auth.PersistentCookiesStorage
import dev.hermeskotlin.core.connection.ConnectionState
import dev.hermeskotlin.core.connection.GatewayConnection
import dev.hermeskotlin.core.gateway.SavedGateway
import dev.hermeskotlin.core.network.createHttpClient
import dev.hermeskotlin.core.rpc.RpcTransport
import dev.hermeskotlin.core.storage.InMemoryKeyValueStore
import dev.hermeskotlin.core.vault.VaultApi
import dev.hermeskotlin.core.vault.VaultLogin
import dev.hermeskotlin.ui.resources.*
import dev.hermeskotlin.ui.sessions.said
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockEngineConfig
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class VaultViewModelTest {

    private val dispatcher = UnconfinedTestDispatcher()
    private val gateway = SavedGateway("https://hermes.example.ts.net")

    @BeforeTest fun setUp() = Dispatchers.setMain(dispatcher)
    @AfterTest fun tearDown() = Dispatchers.resetMain()

    /** A call the page sent. */
    private class Call(val method: String, val params: JsonObject) {
        fun param(name: String) = (params[name] as? JsonPrimitive)?.contentOrNull
        val secret: JsonObject? get() = params["secret"]?.jsonObject
    }

    /**
     * A gateway socket answering each `vault.*` call with what [answer] says: a JSON result, or `error:<code>:<message>`.
     * Each answer comes on its own, so one held back doesn't hold the rest.
     */
    private class VaultSocket(private val scope: CoroutineScope, private val calls: MutableList<Call>, private val answer: suspend (Call) -> String) : RpcTransport {
        private val inbound = Channel<String>(Channel.UNLIMITED).apply {
            trySend("""{"jsonrpc":"2.0","method":"event","params":{"type":"gateway.ready","payload":{}}}""")
        }

        override val incoming: Flow<String> = inbound.receiveAsFlow()

        override suspend fun send(text: String) {
            val message = Json.parseToJsonElement(text).jsonObject
            val id = message["id"] ?: return
            val call = Call(message["method"]!!.jsonPrimitive.content, message["params"]?.jsonObject ?: JsonObject(emptyMap()))
            calls += call
            scope.launch {
                val reply = answer(call)
                inbound.send(
                    if (reply.startsWith("error:")) {
                        val (code, words) = reply.removePrefix("error:").split(':', limit = 2)
                        """{"jsonrpc":"2.0","id":$id,"error":{"code":$code,"message":"$words"}}"""
                    } else {
                        """{"jsonrpc":"2.0","id":$id,"result":$reply}"""
                    },
                )
            }
        }

        override suspend fun close(code: Short, reason: String) {
            inbound.close()
        }

        /** The gateway goes away, as a dropped link does. */
        fun drop() {
            inbound.close()
        }
    }

    private val calls = mutableListOf<Call>()
    private val sockets = mutableListOf<VaultSocket>()

    private fun calls(method: String) = calls.filter { it.method == method }

    private fun list(vararg logins: String) = """{"items":[${logins.joinToString(",")}]}"""

    private fun login(id: String, label: String, backend: String = "local") =
        """{"id":"$id","kind":"login","label":"$label","origin":"https://$id.example.com","created_at":"","identifier":"sam","identifier_type":"username","backend":"$backend"}"""

    private suspend fun TestScope.viewModel(
        ticketStatus: () -> HttpStatusCode = { HttpStatusCode.OK },
        answer: suspend (Call) -> String,
    ): Pair<VaultViewModel, GatewayConnection> {
        val config = MockEngineConfig()
        config.dispatcher = dispatcher
        config.addHandler {
            val status = ticketStatus()
            if (status == HttpStatusCode.OK) {
                respond("""{"ticket":"T","ttl_seconds":30}""", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
            } else {
                respond("""{"error":"unauthorized"}""", status, headersOf(HttpHeaders.ContentType, "application/json"))
            }
        }
        val cookies = PersistentCookiesStorage(InMemoryKeyValueStore())
        val client = createHttpClient(MockEngine(config), cookies)
        val connection = GatewayConnection(AuthApi(client, cookies), { _, _ -> VaultSocket(backgroundScope, calls, answer).also { sockets += it } }, backgroundScope)
        connection.start(gateway.gatewayUrl)
        connection.state.first { it is ConnectionState.Connected }
        return VaultViewModel(VaultApi(connection), connection) to connection
    }

    private fun VaultViewModel.fill(site: String = "example.com", label: String = "", identifier: String = "sam", password: String = "hunter2") {
        form.site.setTextAndPlaceCursorAtEnd(site)
        form.label.setTextAndPlaceCursorAtEnd(label)
        form.identifier.setTextAndPlaceCursorAtEnd(identifier)
        form.password.setTextAndPlaceCursorAtEnd(password)
    }

    private fun VaultViewModel.formIsEmpty() =
        listOf(form.site, form.label, form.identifier, form.password, form.otp).all { it.text.isEmpty() }

    @Test
    fun theListIsTheBoundProfilesByName() = runTest(dispatcher) {
        val (vm) = viewModel { list(login("b", "beta"), login("a", "Alpha"), """{"id":"c","kind":"payment","label":"Card","origin":null,"created_at":""}""") }

        vm.bind(gateway, "work")

        assertEquals(listOf("Alpha", "beta"), vm.state.value.logins?.map { it.label })
        assertEquals("work", calls("vault.list").single().param("profile"))
        assertFalse(vm.state.value.loading)
    }

    @Test
    fun aLateListFromTheProfileBeforeIsDropped() = runTest(dispatcher) {
        val first = CompletableDeferred<Unit>()
        val (vm) = viewModel { call ->
            if (call.param("profile") == "work") {
                first.await()
                list(login("w", "Work login"))
            } else {
                list(login("h", "Home login"))
            }
        }

        vm.bind(gateway, "work")
        vm.bind(gateway, "home")
        first.complete(Unit)

        assertEquals(listOf("Home login"), vm.state.value.logins?.map { it.label })
        assertFalse(vm.state.value.loading)
    }

    @Test
    fun aLoginIsSavedOnceAndTheFormForgetsIt() = runTest(dispatcher) {
        val added = CompletableDeferred<Unit>()
        var saved = false
        val (vm) = viewModel { call ->
            when (call.method) {
                "vault.add" -> {
                    added.await()
                    saved = true
                    """{"id":"n1"}"""
                }
                else -> if (saved) list(login("n1", "example.com")) else list()
            }
        }
        vm.bind(gateway, "work")
        vm.openForm()
        vm.fill(site = "  https://Example.com/login?next=/ ", password = "pa ss")
        vm.form.otp.setTextAndPlaceCursorAtEnd(" JBSWY3DPEHPK3PXP ")

        vm.save()
        vm.save()
        assertTrue(vm.state.value.saving)
        added.complete(Unit)

        val add = calls("vault.add").single()
        assertEquals("work", add.param("profile"))
        assertEquals("https://example.com", add.param("origin"))
        // Left empty, the name is the site's.
        assertEquals("example.com", add.param("label"))
        assertEquals("pa ss", add.secret?.get("password")?.jsonPrimitive?.content)
        assertEquals("JBSWY3DPEHPK3PXP", add.secret?.get("otp_secret")?.jsonPrimitive?.content)
        assertEquals("email", add.secret?.get("identifier_type")?.jsonPrimitive?.content)
        assertEquals("sam", add.secret?.get("identifier")?.jsonPrimitive?.content)
        val state = vm.state.value
        assertFalse(state.saving)
        assertFalse(state.adding)
        assertTrue(vm.formIsEmpty())
        assertEquals(listOf("n1"), state.logins?.map { it.id })
    }

    @Test
    fun aRefusedLoginKeepsTheFormAndSaysWhy() = runTest(dispatcher) {
        val (vm) = viewModel { call ->
            if (call.method == "vault.add") "error:5095:authenticator key must be a base32 secret" else list()
        }
        vm.bind(gateway, null)
        vm.openForm()
        vm.fill()
        vm.form.otp.setTextAndPlaceCursorAtEnd("123")

        vm.save()

        val state = vm.state.value
        assertEquals(said(Res.string.vault_add_failed, detail = "authenticator key must be a base32 secret"), state.formError)
        assertFalse(state.saving)
        assertTrue(state.adding)
        // Still there, to fix and send again.
        assertEquals("hunter2", vm.form.password.text.toString())
        assertNull(calls("vault.add").single().param("profile"))
    }

    @Test
    fun aSiteThatIsntAnAddressIsntSent() = runTest(dispatcher) {
        val (vm) = viewModel { list() }
        vm.bind(gateway, null)
        vm.openForm()
        vm.fill(site = "my bank")

        vm.save()

        assertEquals(said(Res.string.vault_site_invalid), vm.state.value.formError)
        assertTrue(calls("vault.add").isEmpty())
    }

    @Test
    fun anIncompleteFormIsntSent() = runTest(dispatcher) {
        val (vm) = viewModel { list() }
        vm.bind(gateway, null)
        vm.openForm()
        vm.fill(password = "")

        assertFalse(vm.form.complete)
        vm.save()

        assertTrue(calls("vault.add").isEmpty())
    }

    @Test
    fun closingTheFormOrMovingToAnotherProfileForgetsWhatWasTyped() = runTest(dispatcher) {
        val (vm) = viewModel { list() }
        vm.bind(gateway, "work")
        vm.openForm()
        vm.fill()

        vm.closeForm()
        assertTrue(vm.formIsEmpty())
        assertFalse(vm.state.value.adding)

        vm.openForm()
        vm.fill()
        vm.bind(gateway, "home")
        assertTrue(vm.formIsEmpty())
        assertFalse(vm.state.value.adding)
    }

    @Test
    fun aLoginIsRemovedOnceAndLeavesTheList() = runTest(dispatcher) {
        val removed = CompletableDeferred<Unit>()
        val (vm) = viewModel { call ->
            when (call.method) {
                "vault.remove" -> {
                    removed.await()
                    """{"removed":true}"""
                }
                else -> list(login("a", "Alpha"), login("op", "Bank", backend = "onepassword"))
            }
        }
        vm.bind(gateway, "work")
        val (alpha, bank) = vm.state.value.logins!!

        vm.remove(alpha)
        vm.remove(alpha)
        // A password manager's login is changed there, never from here.
        vm.remove(bank)
        assertEquals(setOf("a"), vm.state.value.removing)
        removed.complete(Unit)

        val remove = calls("vault.remove").single()
        assertEquals("a", remove.param("id"))
        assertEquals("work", remove.param("profile"))
        assertEquals(listOf("op"), vm.state.value.logins?.map(VaultLogin::id))
        assertTrue(vm.state.value.removing.isEmpty())
    }

    @Test
    fun aRefusedRemoveKeepsTheRowAndSaysWhy() = runTest(dispatcher) {
        val (vm) = viewModel { call -> if (call.method == "vault.remove") "error:5095:vault is locked" else list(login("a", "Alpha")) }
        vm.bind(gateway, null)
        val alpha = vm.state.value.logins!!.single()

        vm.remove(alpha)

        val state = vm.state.value
        assertEquals(listOf("a"), state.logins?.map(VaultLogin::id))
        assertTrue(state.removing.isEmpty())
        assertEquals(said(Res.string.vault_remove_failed, "Alpha", detail = "vault is locked"), state.message)
    }

    @Test
    fun aListThatCantBeReadSaysWhyAndCanBeTriedAgain() = runTest(dispatcher) {
        var fail = true
        val (vm) = viewModel { if (fail) "error:5095:vault file is unreadable" else list(login("a", "Alpha")) }

        vm.bind(gateway, null)
        assertEquals("vault file is unreadable", vm.state.value.error)
        assertFalse(vm.state.value.loading)

        fail = false
        vm.refresh()
        assertNull(vm.state.value.error)
        assertEquals(listOf("a"), vm.state.value.logins?.map(VaultLogin::id))
    }

    @Test
    fun theListIsReadAgainWhenTheLinkComesBack() = runTest(dispatcher) {
        var logins = list(login("a", "Alpha"))
        val (vm, connection) = viewModel { logins }
        vm.bind(gateway, null)
        assertEquals(1, calls("vault.list").size)

        // Added elsewhere while the link was down.
        logins = list(login("a", "Alpha"), login("b", "Beta"))
        sockets.last().drop()
        connection.state.first { it !is ConnectionState.Connected }
        connection.state.first { it is ConnectionState.Connected }
        withTimeout(10_000) { vm.state.first { it.logins?.size == 2 } }

        assertEquals(2, calls("vault.list").size)
        assertEquals(listOf("a", "b"), vm.state.value.logins?.map(VaultLogin::id))
    }

    @Test
    fun signingOutOrExpiringClearsTheFormAndLogins() = runTest(dispatcher) {
        var ticketStatus = HttpStatusCode.OK
        val (vm, connection) = viewModel(ticketStatus = { ticketStatus }) { list(login("a", "Alpha")) }
        vm.bind(gateway, "work")
        vm.openForm()
        vm.fill(password = "secret1")
        vm.form.otp.setTextAndPlaceCursorAtEnd("JBSWY3DPEHPK3PXP")

        // Sign out sets the connection to Idle.
        connection.stop()
        assertTrue(vm.formIsEmpty())
        assertFalse(vm.state.value.adding)
        assertNull(vm.state.value.logins)

        // Sign in again and expire the session.
        connection.start(gateway.gatewayUrl)
        connection.state.first { it is ConnectionState.Connected }
        vm.bind(gateway, "work")
        vm.openForm()
        vm.fill(password = "secret2")
        ticketStatus = HttpStatusCode.Unauthorized
        sockets.last().drop()
        connection.state.first { it is ConnectionState.SessionExpired }

        assertTrue(vm.formIsEmpty())
        assertFalse(vm.state.value.adding)
        assertNull(vm.state.value.logins)
    }

    @Test
    fun anInFlightRefreshCannotResurrectARemovedLogin() = runTest(dispatcher) {
        val staleList = CompletableDeferred<Unit>()
        var listCalls = 0
        var removed = false
        val (vm) = viewModel { call ->
            when (call.method) {
                "vault.list" -> when (++listCalls) {
                    1 -> list(login("a", "Alpha"), login("b", "Beta"))
                    2 -> {
                        staleList.await()
                        list(login("a", "Alpha"), login("b", "Beta"))
                    }
                    else -> if (removed) list(login("b", "Beta")) else list(login("a", "Alpha"), login("b", "Beta"))
                }
                "vault.remove" -> {
                    removed = true
                    """{"removed":true}"""
                }
                else -> "{}"
            }
        }
        vm.bind(gateway, "work")
        val alpha = vm.state.value.logins!!.first { it.id == "a" }

        // A slow refresh starts before the user removes Alpha, then answers afterwards with the old list.
        vm.refresh()
        assertTrue(vm.state.value.loading)
        vm.remove(alpha)
        staleList.complete(Unit)

        assertEquals(listOf("b"), vm.state.value.logins?.map(VaultLogin::id))
        assertFalse(vm.state.value.loading)
    }
}
