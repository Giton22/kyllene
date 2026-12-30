package dev.hermeskotlin.ui.signin

import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import dev.hermeskotlin.core.auth.AuthApi
import dev.hermeskotlin.core.auth.BrowserSignIn
import dev.hermeskotlin.core.auth.LoopbackListener
import dev.hermeskotlin.core.auth.LoopbackReceiver
import dev.hermeskotlin.core.auth.NativeTokens
import dev.hermeskotlin.core.auth.PersistentCookiesStorage
import dev.hermeskotlin.core.auth.SignInKeepAlive
import dev.hermeskotlin.core.cache.InMemoryOfflineDao
import dev.hermeskotlin.core.cache.OfflineCache
import dev.hermeskotlin.core.cache.OfflineDao
import dev.hermeskotlin.core.cache.PlainSealer
import dev.hermeskotlin.core.gateway.GatewayProbe
import dev.hermeskotlin.core.gateway.SavedGateway
import dev.hermeskotlin.core.network.createHttpClient
import dev.hermeskotlin.core.sessions.AllProfilesGateway
import dev.hermeskotlin.core.sessions.AllProfilesPrefs
import dev.hermeskotlin.core.sessions.ChatListPrefsStore
import dev.hermeskotlin.core.sessions.KnownProfile
import dev.hermeskotlin.core.sessions.SessionListFilter
import dev.hermeskotlin.core.sessions.SessionSummary
import dev.hermeskotlin.core.storage.InMemoryKeyValueStore
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockEngineConfig
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.respondError
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.Url
import io.ktor.http.headersOf
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class SignInViewModelTest {

    private val dispatcher = UnconfinedTestDispatcher()

    @BeforeTest fun setUp() = Dispatchers.setMain(dispatcher)
    @AfterTest fun tearDown() = Dispatchers.resetMain()

    private val sso = SavedGateway("https://sso.example.com")
    private val password = SavedGateway("https://pw.example.com")
    private val offline = SavedGateway("https://offline.example.com")

    private val store = InMemoryKeyValueStore()
    private val cookies = PersistentCookiesStorage(store)
    private val tokens = NativeTokens(store)
    private val listPrefs = ChatListPrefsStore(store)

    /** Holds the deletion of saved lists until the test completes it. */
    private var deleting = CompletableDeferred(Unit)
    private val dao = InMemoryOfflineDao()
    private val cache = OfflineCache(
        object : OfflineDao by dao {
            override suspend fun clearLists(gateway: String, filters: Set<String>) {
                deleting.await()
                dao.clearLists(gateway, filters)
            }
        },
        PlainSealer,
        EmptyCoroutineContext,
    ) { 0L }

    /** The paths the gateways were asked for. */
    private val asked = mutableListOf<String>()

    /** The browser's answer for the sign-in in progress; completed by the test. */
    private var callback = CompletableDeferred<Map<String, String>>()
    private var opened: Url? = null
    private var listenersClosed = 0

    private val loopback = LoopbackReceiver {
        object : LoopbackListener {
            override val redirectUri = "http://127.0.0.1:5/callback"
            override suspend fun awaitCallback() = callback.await()
            override fun close() {
                listenersClosed++
            }
        }
    }

    private val restricted = MutableStateFlow(false)
    private val keepAlive = object : SignInKeepAlive {
        var holding = false
        override val restricted = this@SignInViewModelTest.restricted
        override fun hold(): Boolean {
            holding = true
            return true
        }
        override fun release() {
            holding = false
        }
    }

    private fun viewModel(): SignInViewModel {
        val json = headersOf(HttpHeaders.ContentType, "application/json")
        val config = MockEngineConfig()
        config.dispatcher = dispatcher
        config.addHandler { request ->
            asked += request.url.encodedPath
            when {
                request.url.host == offline.gatewayUrl.host -> respondError(HttpStatusCode.BadGateway)
                request.url.encodedPath == "/auth/native/token" -> respond(
                    """{"access_token":"AT","refresh_token":"RT","expires_at":1900000000,"provider":"self-hosted"}""",
                    HttpStatusCode.OK, json,
                )
                request.url.host == sso.gatewayUrl.host -> respond(
                    """{"version":"0.23.4","auth_required":true,"auth_providers":["self-hosted"],"auth_flows":["cookie","native_pkce"]}""",
                    HttpStatusCode.OK, json,
                )
                else -> respond("""{"version":"0.23.4","auth_required":true,"auth_providers":["basic"]}""", HttpStatusCode.OK, json)
            }
        }
        val client = createHttpClient(MockEngine(config), cookies, bearer = tokens)
        val auth = AuthApi(client, cookies, tokens)
        return SignInViewModel(auth, GatewayProbe(client), BrowserSignIn(auth, loopback, keepAlive), listPrefs, cache)
    }

    private fun answer() = callback.complete(mapOf("code" to "C", "state" to opened!!.parameters["state"]!!))

    @Test
    fun anSsoOnlyGatewayOffersJustTheBrowser() = runTest {
        val vm = viewModel()
        vm.load(sso)
        assertEquals(SignInMethods(password = false, browser = true), vm.state.value.methods)

        vm.load(password)
        assertEquals(SignInMethods(password = true, browser = false), vm.state.value.methods)
    }

    @Test
    fun aGatewayThatCantBeAskedOffersBoth() = runTest {
        val vm = viewModel()
        vm.load(offline)
        assertEquals(SignInMethods(password = true, browser = true), vm.state.value.methods)
    }

    @Test
    fun aBrowserSignInSignsItsGatewayIn() = runTest {
        val vm = viewModel()
        vm.load(sso)
        vm.signInWithBrowser(sso) { opened = Url(it) }
        assertTrue(vm.state.value.waitingForBrowser)

        answer()

        assertEquals(sso.url, vm.state.value.signedInUrl)
        assertFalse(vm.state.value.waitingForBrowser)
        assertEquals("AT", tokens.get(sso.gatewayUrl)?.accessToken)
    }

    @Test
    fun switchingGatewaysDropsTheUnfinishedBrowserSignIn() = runTest {
        val vm = viewModel()
        vm.load(sso)
        vm.signInWithBrowser(sso) { opened = Url(it) }

        vm.load(password)

        assertFalse(vm.state.value.waitingForBrowser)
        assertFalse(vm.state.value.signingIn)
        assertEquals(1, listenersClosed)
        answer()
        assertNull(vm.state.value.signedInUrl)
        assertNull(tokens.get(sso.gatewayUrl))
    }

    @Test
    fun cancelStopsWaiting() = runTest {
        val vm = viewModel()
        vm.load(sso)
        vm.signInWithBrowser(sso) { opened = Url(it) }
        vm.cancelBrowser()
        assertFalse(vm.state.value.signingIn)
        assertEquals(1, listenersClosed)
    }

    @Test
    fun theAppIsHeldUpOnlyWhileTheBrowserIsWaitedFor() = runTest {
        val vm = viewModel()
        vm.load(sso)
        vm.signInWithBrowser(sso) { opened = Url(it) }
        assertTrue(keepAlive.holding)
        answer()
        assertFalse(keepAlive.holding)

        // A new sign-in waits for a new answer.
        callback = CompletableDeferred()
        vm.signInWithBrowser(sso) { opened = Url(it) }
        vm.cancelBrowser()
        assertFalse(keepAlive.holding)

        vm.signInWithBrowser(sso) { opened = Url(it) }
        vm.load(password)
        assertFalse(keepAlive.holding)
    }

    @Test
    fun saysWhenBatteryRestrictionsKeepTheBrowserFromComingBack() = runTest {
        val vm = viewModel()
        vm.load(sso)
        assertFalse(vm.state.value.batteryRestricted)
        restricted.value = true
        vm.signInWithBrowser(sso) { opened = Url(it) }
        assertTrue(vm.state.value.batteryRestricted)
        // Lifted in the battery settings while the sign-in still waits.
        restricted.value = false
        assertFalse(vm.state.value.batteryRestricted)
        assertTrue(vm.state.value.waitingForBrowser)
        // Another gateway's screen still knows.
        restricted.value = true
        vm.load(password)
        assertTrue(vm.state.value.batteryRestricted)
    }

    /** Somebody else may sign in after a sign-in that ran out, and the app may be closed before it opens on the new one. */
    @Test
    fun aSignInIsNotSentBeforeWhatTheListOfAllProfilesSavedIsGone() = runTest {
        val saved = AllProfilesGateway(on = true, profiles = listOf(KnownProfile("default"), KnownProfile("secret")), launch = "default")
        val lists = listOf(SessionListFilter.Chats, SessionListFilter.ScheduledRuns)
        listPrefs.edit { prefs -> prefs.copy(allProfiles = AllProfilesPrefs(byGateway = listOf(password, sso).associate { it.gatewayUrl.value to saved })) }
        for (gateway in listOf(password, sso)) for (list in lists) cache.saveList(gateway.gatewayUrl, "secret", list, listOf(SessionSummary("theirs")))
        val vm = viewModel()

        suspend fun signIn(gateway: SavedGateway, path: String, start: () -> Unit) {
            deleting = CompletableDeferred()
            vm.load(gateway)
            start()
            assertTrue(vm.state.value.signingIn)
            assertNull(opened)
            assertFalse(path in asked)
            deleting.complete(Unit)
            for (list in lists) assertNull(cache.savedList(gateway.gatewayUrl, "secret", list))
            assertEquals(AllProfilesGateway(on = true), listPrefs.read().allProfiles.byGateway[gateway.gatewayUrl.value])
        }

        vm.username.setTextAndPlaceCursorAtEnd("me")
        vm.password.setTextAndPlaceCursorAtEnd("pw")
        signIn(password, "/auth/password-login") { vm.signIn(password) }
        assertEquals(password.url, vm.state.value.signedInUrl)
        // Another gateway's stays.
        for (list in lists) assertNotNull(cache.savedList(sso.gatewayUrl, "secret", list))
        assertEquals(saved, listPrefs.read().allProfiles.byGateway[sso.gatewayUrl.value])

        signIn(sso, "/auth/native/token") { vm.signInWithBrowser(sso) { opened = Url(it) } }
        answer()
        assertEquals(sso.url, vm.state.value.signedInUrl)
    }
}
