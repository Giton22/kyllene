package dev.hermeskotlin.ui.plugins

import android.content.ComponentName
import android.net.Uri
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebView
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.composeunstyled.theme.ColorScheme
import dev.hermeskotlin.core.auth.AuthApi
import dev.hermeskotlin.core.auth.NativeSession
import dev.hermeskotlin.core.auth.NativeTokens
import dev.hermeskotlin.core.auth.PersistentCookiesStorage
import dev.hermeskotlin.core.auth.WebCookieJar
import dev.hermeskotlin.core.connection.ConnectionState
import dev.hermeskotlin.core.connection.GatewayConnection
import dev.hermeskotlin.core.gateway.AccessToken
import dev.hermeskotlin.core.gateway.AccessTokens
import dev.hermeskotlin.core.gateway.CF_ACCESS_CLIENT_ID
import dev.hermeskotlin.core.gateway.CF_ACCESS_CLIENT_SECRET
import dev.hermeskotlin.core.gateway.GatewayUrl
import dev.hermeskotlin.core.network.createHttpClient
import dev.hermeskotlin.core.rpc.RpcTransport
import dev.hermeskotlin.core.storage.InMemoryKeyValueStore
import dev.hermeskotlin.designsystem.HermesTheme
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandler
import io.ktor.client.engine.mock.respond
import io.ktor.http.Cookie
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.Url
import io.ktor.http.headersOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.rules.TestRule
import org.junit.runner.RunWith
import org.junit.runners.model.Statement
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A link on a plugin page that leaves the gateway opens like every other web link in the app: through
 * [LocalUriHandler], which on Android is the in-app browser (a Custom Tab), not a bare intent to the
 * system's browser.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PluginLinkTest {
    private val compose = createAndroidComposeRule<ComponentActivity>()

    @get:Rule
    val rules: TestRule = RuleChain.outerRule(TestRule { base, _ ->
        object : Statement() {
            override fun evaluate() {
                val app = RuntimeEnvironment.getApplication()
                Shadows.shadowOf(app.packageManager).addActivityIfNotPresent(
                    ComponentName(app.packageName, ComponentActivity::class.java.name),
                )
                base.evaluate()
            }
        }
    }).around(compose)

    private var connectionScope: CoroutineScope? = null

    @After
    fun tearDown() {
        connectionScope?.cancel()
        connectionScope = null
        stopKoin()
    }

    @Test
    fun aLinkOffTheGatewayOpensInTheAppsBrowser() {
        val opened = mutableListOf<String>()
        val webView = showPage(object : UriHandler {
            override fun openUri(uri: String) { opened += uri }
        })

        val handled = compose.runOnIdle { webView.webViewClient.shouldOverrideUrlLoading(webView, request("https://docs.example.org/plugin")) }

        assertTrue(handled, "the plugin page must not navigate away itself")
        assertEquals(listOf("https://docs.example.org/plugin"), opened)
        assertNull(Shadows.shadowOf(RuntimeEnvironment.getApplication()).nextStartedActivity, "no bare intent to the system browser")
    }

    @Test
    fun aLinkOnTheGatewayStaysOnThePage() {
        val opened = mutableListOf<String>()
        val webView = showPage(object : UriHandler {
            override fun openUri(uri: String) { opened += uri }
        })

        val handled = compose.runOnIdle { webView.webViewClient.shouldOverrideUrlLoading(webView, request("$GATEWAY/example-board/other")) }

        assertEquals(false, handled)
        assertEquals(emptyList(), opened)
    }

    @Test
    fun standaloneNativeSignInStaysInAppWithHttpsSessionCookie() {
        // PR #460 regression check: standalone hermes dashboard (session_authority = false) keeps in-app WebView
        // and lends __Host-hermes_session_at over HTTPS.
        val opened = mutableListOf<String>()
        var closed = false
        val webView = showPage(
            uris = object : UriHandler {
                override fun openUri(uri: String) { opened += uri }
            },
            nativeSession = NativeSession("AT_STANDALONE", "RT1", expiresAt = 2_000_000_000, provider = "oidc"),
            sessionAuthority = false,
            onClose = { closed = true },
        )

        assertNotNull(webView)
        assertTrue(opened.isEmpty(), "standalone dashboard must stay inside WebView")
        assertFalse(closed)
        val cookieHeader = CookieManager.getInstance().getCookie("$GATEWAY/example-board")
        assertNotNull(cookieHeader)
        assertTrue(cookieHeader.contains("__Host-hermes_session_at=AT_STANDALONE"), "expected __Host- access cookie, got: $cookieHeader")
    }

    @Test
    fun webappNativeSignInHandsOffToBrowserAndClosesWithoutWebView() {
        val opened = mutableListOf<String>()
        var closed = false
        mountPage(
            uris = object : UriHandler {
                override fun openUri(uri: String) { opened += uri }
            },
            nativeSession = NativeSession("AT_WEBAPP", "RT1", expiresAt = 2_000_000_000, provider = "oidc"),
            sessionAuthority = true,
            url = "$GATEWAY/kanban#/kanban",
            onClose = { closed = true },
        )

        assertEquals(listOf("$GATEWAY/kanban#/kanban"), opened)
        assertTrue(closed, "page should close cleanly after browser handoff so Back never hits a blank view")
        assertNull(compose.runOnIdle { compose.activity.window.decorView.findWebView() }, "WebView must not be created on Webapp handoff")
    }

    @Test
    fun webappPasswordSignInStaysInAppWithoutLeakingSuffixedRefreshToken() {
        val opened = mutableListOf<String>()
        val gw = "7ded938bf98a6e38"
        val webView = showPage(
            uris = object : UriHandler {
                override fun openUri(uri: String) { opened += uri }
            },
            passwordCookies = listOf(
                Cookie("__Host-hermes_session_at_$gw", "at-pw", maxAge = 900, path = "/", secure = true, httpOnly = true),
                Cookie("__Host-hermes_session_rt_$gw", "rt-secret", maxAge = 86400, path = "/", secure = true, httpOnly = true),
                Cookie("__Host-hermes_webapp_signin_$gw", "signin-hmac", maxAge = 86400, path = "/", secure = true, httpOnly = true),
            ),
            sessionAuthority = true,
            url = "$GATEWAY/kanban#/kanban",
        )

        assertNotNull(webView)
        assertTrue(opened.isEmpty(), "password sign-in on Webapp stays in-app")
        val cookieHeader = CookieManager.getInstance().getCookie("$GATEWAY/kanban")
        assertNotNull(cookieHeader)
        assertTrue(cookieHeader.contains("__Host-hermes_session_at_$gw=at-pw"), "missing access cookie: $cookieHeader")
        assertTrue(cookieHeader.contains("__Host-hermes_webapp_signin_$gw=signin-hmac"), "missing webapp signin cookie: $cookieHeader")
        assertFalse(cookieHeader.contains("rt-secret"), "refresh token leaked into WebView: $cookieHeader")
    }

    @Test
    fun authLoginBounceForcesNativeRenewAndOffersBrowserFallbackOnRepeat() {
        val opened = mutableListOf<String>()
        var closed = false
        val refreshCalls = AtomicInteger(0)
        val webView = showPage(
            uris = object : UriHandler {
                override fun openUri(uri: String) { opened += uri }
            },
            nativeSession = NativeSession("AT1", "RT1", expiresAt = 2_000_000_000, provider = "oidc"),
            sessionAuthority = null,
            url = "$GATEWAY/kanban#/kanban",
            onClose = { closed = true },
            handler = { req ->
                if (req.url.encodedPath == "/auth/native/refresh") {
                    refreshCalls.incrementAndGet()
                    respond(
                        """{"access_token":"AT2","refresh_token":"RT2","expires_at":2000001000,"provider":"oidc"}""",
                        HttpStatusCode.OK,
                        headersOf(HttpHeaders.ContentType to listOf("application/json")),
                    )
                } else {
                    respond("{}", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType to listOf("application/json")))
                }
            },
        )

        // First auto-SSO bounce to /auth/login triggers forced native refresh even before local expiry.
        val firstBounce = compose.runOnIdle {
            webView.webViewClient.shouldOverrideUrlLoading(webView, request("$GATEWAY/auth/login?provider=oidc&next=%2Fkanban"))
        }
        assertTrue(firstBounce)
        // Ktor's MockEngine runs off the main thread, so wait for the forced refresh and cookie lending to complete.
        compose.waitUntil(5_000) {
            refreshCalls.get() == 1 &&
                CookieManager.getInstance().getCookie("$GATEWAY/kanban")?.contains("AT2") == true
        }
        assertEquals(1, refreshCalls.get(), "first /auth/login bounce must trigger forced native refresh")

        // Second bounce inside recovery window transitions to error state with browser fallback button.
        val secondBounce = compose.runOnIdle {
            webView.webViewClient.shouldOverrideUrlLoading(webView, request("$GATEWAY/auth/login?provider=oidc&next=%2Fkanban"))
        }
        compose.waitForIdle()
        assertTrue(secondBounce)

        compose.onNodeWithText("Open link").assertIsDisplayed().performClick()
        compose.waitForIdle()
        assertEquals(listOf("$GATEWAY/kanban#/kanban"), opened)
        assertTrue(closed)
    }

    @Test
    fun hashFragmentBounceWithAccessHeadersBouncesThroughBlankToResendHeaders() {
        val refreshCalls = AtomicInteger(0)
        val webView = showPage(
            uris = object : UriHandler {
                override fun openUri(uri: String) = Unit
            },
            nativeSession = NativeSession("AT1", "RT1", expiresAt = 2_000_000_000, provider = "oidc"),
            accessToken = AccessToken("cf-id", "cf-secret"),
            sessionAuthority = false,
            url = "$GATEWAY/kanban#/kanban",
            handler = { req ->
                if (req.url.encodedPath == "/auth/native/refresh") {
                    refreshCalls.incrementAndGet()
                    respond(
                        """{"access_token":"AT2","refresh_token":"RT2","expires_at":2000001000,"provider":"oidc"}""",
                        HttpStatusCode.OK,
                        headersOf(HttpHeaders.ContentType to listOf("application/json")),
                    )
                } else {
                    respond("{}", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType to listOf("application/json")))
                }
            },
        )

        val shadow = Shadows.shadowOf(webView)
        assertEquals("cf-id", shadow.lastAdditionalHttpHeaders[CF_ACCESS_CLIENT_ID], "initial load must carry access headers")

        compose.runOnIdle {
            webView.webViewClient.onPageFinished(webView, "$GATEWAY/kanban#/kanban")
        }
        compose.waitForIdle()

        val handled = compose.runOnIdle {
            webView.webViewClient.shouldOverrideUrlLoading(webView, request("$GATEWAY/auth/login?provider=oidc"))
        }
        assertTrue(handled)
        compose.waitUntil(5_000) { refreshCalls.get() == 1 && shadow.lastLoadedUrl == "about:blank" }

        compose.runOnIdle {
            webView.webViewClient.onPageFinished(webView, "about:blank")
        }
        compose.waitForIdle()
        assertEquals("$GATEWAY/kanban#/kanban", shadow.lastLoadedUrl)
        assertEquals("cf-id", shadow.lastAdditionalHttpHeaders[CF_ACCESS_CLIENT_ID])
        assertEquals("cf-secret", shadow.lastAdditionalHttpHeaders[CF_ACCESS_CLIENT_SECRET])
    }

    @Test
    fun webViewReloadPlanHandlesFragmentAndHeaderCases() {
        val base = "$GATEWAY/kanban"
        assertEquals(WebViewReloadAction.ReloadInPlace, planWebViewReload("$base#/kanban", "$base#/kanban", hasExtraHeaders = false))
        assertEquals(WebViewReloadAction.BounceViaBlank, planWebViewReload("$base#/kanban", "$base#/kanban", hasExtraHeaders = true))
        assertEquals(WebViewReloadAction.BounceViaBlank, planWebViewReload("$base#/settings", "$base#/kanban", hasExtraHeaders = false))
        assertEquals(WebViewReloadAction.LoadUrl, planWebViewReload("about:blank", "$base#/kanban", hasExtraHeaders = true))
        assertEquals(WebViewReloadAction.LoadUrl, planWebViewReload(base, base, hasExtraHeaders = false))
    }

    @Test
    fun webappNativeSignInStillHandsOffDuringTransientReconnectUsingLastKnownSurface() {
        val opened = mutableListOf<String>()
        var closed = false
        mountPage(
            uris = object : UriHandler {
                override fun openUri(uri: String) { opened += uri }
            },
            nativeSession = NativeSession("AT_WEBAPP", "RT1", expiresAt = 2_000_000_000, provider = "oidc"),
            sessionAuthority = null,
            knownWebapp = true,
            url = "$GATEWAY/kanban#/kanban",
            onClose = { closed = true },
        )

        assertEquals(listOf("$GATEWAY/kanban#/kanban"), opened)
        assertTrue(closed)
        assertNull(compose.runOnIdle { compose.activity.window.decorView.findWebView() })
        assertTrue(isWebappGateway(ConnectionState.Reconnecting(1, 0L, "dropped"), GATEWAY, lastKnown = true))
        assertFalse(isWebappGateway(ConnectionState.Reconnecting(1, 0L, "dropped"), GATEWAY, lastKnown = false))
    }

    @Test
    fun webappBrowserHandoffClosesCleanlyEvenWhenUriHandlerThrows() {
        var closed = false
        mountPage(
            uris = object : UriHandler {
                override fun openUri(uri: String) { throw IllegalStateException("no browser") }
            },
            nativeSession = NativeSession("AT_WEBAPP", "RT1", expiresAt = 2_000_000_000, provider = "oidc"),
            sessionAuthority = true,
            url = "$GATEWAY/kanban#/kanban",
            onClose = { closed = true },
        )

        assertTrue(closed, "overlay must still close cleanly when openUri throws")
        assertNull(compose.runOnIdle { compose.activity.window.decorView.findWebView() })
    }

    private fun showPage(
        uris: UriHandler,
        nativeSession: NativeSession? = null,
        passwordCookies: List<Cookie> = emptyList(),
        accessToken: AccessToken? = null,
        sessionAuthority: Boolean? = null,
        knownWebapp: Boolean? = null,
        url: String = "$GATEWAY/example-board",
        onClose: () -> Unit = {},
        handler: MockRequestHandler = { respond("{}", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType to listOf("application/json"))) },
    ): WebView {
        mountPage(uris, nativeSession, passwordCookies, accessToken, sessionAuthority, knownWebapp, url, onClose, handler)
        return assertNotNull(compose.runOnIdle { compose.activity.window.decorView.findWebView() }, "no WebView on screen")
    }

    private fun mountPage(
        uris: UriHandler,
        nativeSession: NativeSession? = null,
        passwordCookies: List<Cookie> = emptyList(),
        accessToken: AccessToken? = null,
        sessionAuthority: Boolean? = null,
        knownWebapp: Boolean? = null,
        url: String = "$GATEWAY/example-board",
        onClose: () -> Unit = {},
        handler: MockRequestHandler = { respond("{}", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType to listOf("application/json"))) },
    ) {
        val store = InMemoryKeyValueStore()
        val cookies = PersistentCookiesStorage(store)
        val access = AccessTokens(store)
        val tokens = NativeTokens(store)
        runBlocking {
            if (nativeSession != null) tokens.set(GatewayUrl.parse(GATEWAY), nativeSession)
            if (accessToken != null) access.set("hermes.example.ts.net", accessToken)
            passwordCookies.forEach { cookies.addCookie(Url(GATEWAY), it) }
        }
        val client = createHttpClient(MockEngine { request ->
            if (request.url.encodedPath == "/api/auth/ws-ticket") {
                respond("""{"ticket":"t1","ttl_seconds":30}""", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType to listOf("application/json")))
            } else {
                handler(request)
            }
        }, cookies = cookies, access = access, bearer = tokens)
        val auth = AuthApi(client, cookies, tokens)
        val connection = sessionAuthority?.let { authority ->
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined).also { connectionScope = it }
            GatewayConnection(
                auth = auth,
                openSocket = { _, _ -> fakeReadyTransport(authority) },
                scope = scope,
            ).also { conn ->
                conn.start(GatewayUrl.parse(GATEWAY))
                runBlocking { withTimeout(5_000) { conn.state.first { it is ConnectionState.Connected } } }
            }
        }
        startKoin {
            modules(module {
                single { WebCookieJar(cookies, access, tokens, auth) }
                if (connection != null) single { connection }
            })
        }
        compose.setContent {
            HermesTheme(ColorScheme.Light) {
                CompositionLocalProvider(LocalUriHandler provides uris, LocalWebappGateway provides knownWebapp) {
                    PluginWebView(url, GATEWAY, "Example board", onClose = onClose)
                }
            }
        }
        compose.waitForIdle()
    }

    private fun fakeReadyTransport(sessionAuthority: Boolean): RpcTransport = object : RpcTransport {
        private val closed = CompletableDeferred<Unit>()
        override val incoming: Flow<String> = flow {
            val sa = if (sessionAuthority) ""","session_authority":true""" else ""
            emit("""{"jsonrpc":"2.0","method":"event","params":{"type":"gateway.ready","payload":{"heartbeat":false$sa}}}""")
            closed.await()
        }
        override suspend fun send(text: String) = Unit
        override suspend fun close(code: Short, reason: String) {
            closed.complete(Unit)
        }
    }

    private fun request(url: String) = object : WebResourceRequest {
        override fun getUrl(): Uri = Uri.parse(url)
        override fun isForMainFrame() = true
        override fun isRedirect() = false
        override fun hasGesture() = true
        override fun getMethod() = "GET"
        override fun getRequestHeaders() = emptyMap<String, String>()
    }

    private fun View.findWebView(): WebView? {
        if (this is WebView) return this
        if (this is ViewGroup) for (i in 0 until childCount) getChildAt(i).findWebView()?.let { return it }
        return null
    }

    private companion object {
        const val GATEWAY = "https://hermes.example.ts.net"
    }
}
