package dev.hermeskotlin.core.auth

import dev.hermeskotlin.core.gateway.AccessToken
import dev.hermeskotlin.core.gateway.AccessTokens
import dev.hermeskotlin.core.gateway.CF_ACCESS_CLIENT_ID
import dev.hermeskotlin.core.gateway.CF_ACCESS_CLIENT_SECRET
import dev.hermeskotlin.core.gateway.GatewayUrl
import dev.hermeskotlin.core.gateway.PANGOLIN_ACCESS_TOKEN
import dev.hermeskotlin.core.gateway.PANGOLIN_ACCESS_TOKEN_ID
import dev.hermeskotlin.core.gateway.PangolinAccessToken
import dev.hermeskotlin.core.network.createHttpClient
import dev.hermeskotlin.core.storage.InMemoryKeyValueStore
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandler
import io.ktor.client.engine.mock.respond
import io.ktor.http.Cookie
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.Url
import io.ktor.http.headersOf
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WebCookieJarTest {

    private val gateway = "https://hermes.example.ts.net"
    private val page = "$gateway/example-board"
    private var now = 1_000_000L
    private val store = InMemoryKeyValueStore()
    private val cookies = PersistentCookiesStorage(store) { now }
    private val access = AccessTokens(store)
    private val tokens = NativeTokens(store)

    private fun jar(handler: MockRequestHandler = { error("no calls") }): WebCookieJar {
        val client = createHttpClient(MockEngine(handler), cookies = cookies, access = access, bearer = tokens)
        return WebCookieJar(cookies, access, tokens, AuthApi(client, cookies, tokens)) { now }
    }

    @Test
    fun aCookieSessionLendsTheAccessTokenButNeverTheRefreshToken() = runTest {
        cookies.addCookie(Url(gateway), Cookie("__Host-hermes_session_at", "at", maxAge = 600, path = "/", secure = true, httpOnly = true))
        cookies.addCookie(Url(gateway), Cookie("__Host-hermes_session_rt", "rt", maxAge = 86400, path = "/", secure = true, httpOnly = true))

        val session = jar().sessionFor(page, gateway)

        assertEquals(listOf("__Host-hermes_session_at=at; Path=/; Secure; HttpOnly"), session.cookies)
        assertEquals(now + 600_000, session.expiresAt)
    }

    @Test
    fun aBrowserSignInLendsItsBearerTokenAsTheSessionCookie() = runTest {
        // The gateway checks the access-token cookie with the same providers as a bearer token.
        tokens.set(GatewayUrl.parse(gateway), NativeSession("AT1", "RT1", expiresAt = 1_900_000_000, provider = "oidc"))

        val session = jar().sessionFor(page, gateway)

        // Over https the gateway reads only the name it sets itself there (hermes-agent 0.23.2, #456).
        assertEquals(
            listOf("__Host-hermes_session_at=AT1; Path=/; Secure; HttpOnly", "__Host-hermes_session_provider=oidc; Path=/; Secure; HttpOnly"),
            session.cookies,
        )
        assertEquals(1_900_000_000_000, session.expiresAt)
    }

    @Test
    fun aBrowserSignInBehindAPathPrefixLendsBothNamesTheGatewayMayRead() = runTest {
        // With X-Forwarded-Prefix the gateway reads __Secure- at the prefix; without it, __Host- at the root.
        val mounted = "https://hermes.example.ts.net/hermes"
        tokens.set(GatewayUrl.parse(mounted), NativeSession("AT1", "RT1", expiresAt = 1_900_000_000, provider = "oidc"))

        val session = jar().sessionFor("$mounted/example-board", "$mounted/")

        assertEquals(
            listOf(
                "__Host-hermes_session_at=AT1; Path=/; Secure; HttpOnly",
                "__Host-hermes_session_provider=oidc; Path=/; Secure; HttpOnly",
                "__Secure-hermes_session_at=AT1; Path=/hermes; Secure; HttpOnly",
                "__Secure-hermes_session_provider=oidc; Path=/hermes; Secure; HttpOnly",
            ),
            session.cookies,
        )
    }

    @Test
    fun aBrowserSignInOverPlainHttpLendsTheBareNames() = runTest {
        // Prefixed names need Secure, which plain http can't carry; the gateway sets and reads bare ones there.
        val plain = "http://hermes.example.ts.net:9119"
        tokens.set(GatewayUrl.parse(plain), NativeSession("AT1", "RT1", expiresAt = 1_900_000_000, provider = "oidc"))

        val session = jar().sessionFor("$plain/example-board", plain)

        assertEquals(listOf("hermes_session_at=AT1; Path=/; HttpOnly", "hermes_session_provider=oidc; Path=/; HttpOnly"), session.cookies)
    }

    @Test
    fun theAccessServiceTokenGoesOverHttpsOnly() = runTest {
        access.set("hermes.example.ts.net", AccessToken("id", "secret"))

        assertEquals(mapOf(CF_ACCESS_CLIENT_ID to "id", CF_ACCESS_CLIENT_SECRET to "secret"), jar().sessionFor(page, gateway).headers)
        assertTrue(jar().sessionFor("http://hermes.example.ts.net/example-board", "http://hermes.example.ts.net").headers.isEmpty())
        assertTrue(jar().sessionFor("https://other.ts.net/example-board", "https://other.ts.net").headers.isEmpty())
    }

    @Test
    fun thePangolinAccessTokenGoesOverHttpsOnly() = runTest {
        access.setPangolin("hermes.example.ts.net", PangolinAccessToken("p-id", "p-secret"))

        assertEquals(mapOf(PANGOLIN_ACCESS_TOKEN_ID to "p-id", PANGOLIN_ACCESS_TOKEN to "p-secret"), jar().sessionFor(page, gateway).headers)
        assertTrue(jar().sessionFor("http://hermes.example.ts.net/example-board", "http://hermes.example.ts.net").headers.isEmpty())
        assertTrue(jar().sessionFor("https://other.ts.net/example-board", "https://other.ts.net").headers.isEmpty())
    }

    @Test
    fun renewingLetsTheGatewayRotateTheAppsSessionThenLendsTheNewToken() = runTest {
        cookies.addCookie(Url(gateway), Cookie("__Host-hermes_session_at", "old", maxAge = 600, path = "/", secure = true, httpOnly = true))
        cookies.addCookie(Url(gateway), Cookie("__Host-hermes_session_rt", "rt1", maxAge = 86400, path = "/", secure = true, httpOnly = true))
        var sent: String? = null
        val jar = jar { request ->
            sent = request.headers[HttpHeaders.Cookie]
            // The gateway's cookie gate: no access token but a refresh token, so it rotates both.
            respond(
                """{"user_id":"u1"}""", HttpStatusCode.OK,
                headersOf(
                    HttpHeaders.ContentType to listOf("application/json"),
                    HttpHeaders.SetCookie to listOf(
                        "__Host-hermes_session_at=new; Max-Age=600; Path=/; Secure; HttpOnly",
                        "__Host-hermes_session_rt=rt2; Max-Age=86400; Path=/; Secure; HttpOnly",
                    ),
                ),
            )
        }
        now += 601_000

        jar.renew(gateway, page)

        assertEquals("__Host-hermes_session_rt=rt1", sent)
        val session = jar.sessionFor(page, gateway)
        assertEquals(listOf("__Host-hermes_session_at=new; Path=/; Secure; HttpOnly"), session.cookies)
        assertEquals(now + 600_000, session.expiresAt)
    }

    @Test
    fun renewalsAtTheSameMomentRotateTheRefreshTokenOnce() = runTest {
        // The page's timer, its trip to the sign-in and Try again can all fire at once; a second renewal
        // carrying the same refresh token would replay it.
        cookies.addCookie(Url(gateway), Cookie("__Host-hermes_session_at", "old", maxAge = 600, path = "/", secure = true, httpOnly = true))
        cookies.addCookie(Url(gateway), Cookie("__Host-hermes_session_rt", "rt1", maxAge = 86400, path = "/", secure = true, httpOnly = true))
        var calls = 0
        val jar = jar {
            calls++
            respond(
                """{"user_id":"u1"}""", HttpStatusCode.OK,
                headersOf(
                    HttpHeaders.ContentType to listOf("application/json"),
                    HttpHeaders.SetCookie to listOf("__Host-hermes_session_at=new; Max-Age=600; Path=/; Secure; HttpOnly"),
                ),
            )
        }

        jar.renew(gateway, page)
        assertEquals(0, calls, "a token that hasn't lapsed isn't renewed")

        now += 601_000
        coroutineScope { repeat(3) { launch { jar.renew(gateway, page) } } }
        assertEquals(1, calls)
    }

    @Test
    fun aBrowserSignInExposesBearerTokenWhileKeepingStandaloneCookies() = runTest {
        tokens.set(GatewayUrl.parse(gateway), NativeSession("AT1", "RT1", expiresAt = 1_900_000_000, provider = "oidc"))

        val session = jar().sessionFor(page, gateway)

        assertEquals("AT1", session.bearerToken)
        assertEquals(
            listOf("__Host-hermes_session_at=AT1; Path=/; Secure; HttpOnly", "__Host-hermes_session_provider=oidc; Path=/; Secure; HttpOnly"),
            session.cookies,
        )
        assertEquals(1_900_000_000_000, session.expiresAt)
    }

    @Test
    fun aCookieSessionHasNoBearerToken() = runTest {
        cookies.addCookie(Url(gateway), Cookie("__Host-hermes_session_at", "at", maxAge = 600, path = "/", secure = true, httpOnly = true))

        val session = jar().sessionFor(page, gateway)

        assertNull(session.bearerToken)
    }

    @Test
    fun forcedRenewRefreshesNativeTokenEvenBeforeLocalExpiryAndDeduplicatesConcurrentCalls() = runTest {
        tokens.set(GatewayUrl.parse(gateway), NativeSession("AT1", "RT1", expiresAt = (now + 600_000) / 1000, provider = "oidc"))
        var refreshCalls = 0
        val jar = jar { request ->
            assertEquals("/auth/native/refresh", request.url.encodedPath)
            refreshCalls++
            respond(
                """{"access_token":"AT2","refresh_token":"RT2","expires_at":${(now + 1_200_000) / 1000},"provider":"oidc"}""",
                HttpStatusCode.OK,
                headersOf(HttpHeaders.ContentType to listOf("application/json")),
            )
        }

        // Without force, a still-valid token is not refreshed.
        jar.renew(gateway, page)
        assertEquals(0, refreshCalls)

        // With force = true, concurrent callers serialize and refresh once.
        coroutineScope { repeat(3) { launch { jar.renew(gateway, page, force = true) } } }
        assertEquals(1, refreshCalls)

        val updated = jar.sessionFor(page, gateway)
        assertEquals("AT2", updated.bearerToken)
        assertEquals(((now + 1_200_000) / 1000) * 1000, updated.expiresAt)
    }

    @Test
    fun sameGatewayChecksOriginAndMountPrefix() {
        val root = "https://Hermes.example.ts.net"
        assertTrue(sameGateway("https://hermes.example.ts.net:443/kanban", root))
        assertTrue(sameGateway("https://hermes.example.ts.net/kanban?filter={a|b}#top", root))
        assertFalse(sameGateway("http://hermes.example.ts.net/kanban", root))
        assertFalse(sameGateway("https://hermes.example.ts.net:8443/kanban", root))
        assertFalse(sameGateway("https://other.example.ts.net/kanban", root))
        assertFalse(sameGateway("about:blank", root))

        val mounted = "https://hermes.example.ts.net/hermes"
        assertTrue(sameGateway("https://hermes.example.ts.net/hermes", mounted))
        assertTrue(sameGateway("https://hermes.example.ts.net/hermes/", mounted))
        assertTrue(sameGateway("https://hermes.example.ts.net/hermes/kanban", mounted))
        assertFalse(sameGateway("https://hermes.example.ts.net/hermes2", mounted))
        assertFalse(sameGateway("https://hermes.example.ts.net/hermes2/kanban", mounted))
        assertFalse(sameGateway("https://hermes.example.ts.net/other", mounted))
        assertFalse(sameGateway("https://hermes.example.ts.net/hermes/../other", mounted))
        assertFalse(sameGateway("https://hermes.example.ts.net/hermes/%2e%2e/other", mounted))
        assertFalse(sameGateway("https://hermes.example.ts.net/hermes/%2e%2e%2fother", mounted))
    }

    @Test
    fun authAndLoginPathHelpersMatchRootAndPrefixedGateways() {
        val root = "https://hermes.example.ts.net"
        assertTrue(isAuthPath("$root/auth", root))
        assertTrue(isAuthPath("$root/auth/login?provider=stub&next=%2Fkanban", root))
        assertTrue(isAuthPath("$root/auth/callback?code=1", root))
        assertFalse(isAuthPath("$root/api/auth/me", root))
        assertFalse(isAuthPath("$root/authorize", root))
        assertFalse(isAuthPath("$root/login", root))

        assertTrue(isLoginPath("$root/login?next=%2Fkanban", root))
        assertTrue(isLoginPath("$root/auth/login?provider=stub&next=%2Fkanban", root))
        assertFalse(isLoginPath("$root/auth/callback", root))
        assertFalse(isLoginPath("$root/kanban", root))

        val mounted = "https://hermes.example.ts.net/hermes"
        assertTrue(isAuthPath("$mounted/auth/login?provider=stub", mounted))
        assertFalse(isAuthPath("$mounted/api/auth/ws-ticket", mounted))
        assertTrue(isLoginPath("$mounted/login", mounted))
        assertTrue(isLoginPath("$mounted/auth/login?provider=stub", mounted))
        assertFalse(isLoginPath("https://hermes.example.ts.net/login", mounted))
        assertFalse(isLoginPath("https://hermes.example.ts.net/other/auth/login", mounted))

        assertTrue(isGatewayApiPath("$mounted/api/plugins/kanban/board", mounted))
        assertFalse(isGatewayApiPath("https://hermes.example.ts.net/api/plugins/kanban/board", mounted))
        assertFalse(isGatewayApiPath("$mounted/kanban", mounted))
    }

    @Test
    fun pluginPageUrlAppendsRelativeHashForHashRouterCompatibility() {
        assertEquals(
            "https://hermes.example.ts.net/kanban#/kanban",
            pluginPageUrl(GatewayUrl.parse("https://hermes.example.ts.net"), "/kanban"),
        )
        assertEquals(
            "https://hermes.example.ts.net/kanban#/kanban",
            pluginPageUrl(GatewayUrl.parse("https://hermes.example.ts.net"), "kanban"),
        )
        assertEquals(
            "https://hermes.example.ts.net/hermes/kanban#/kanban",
            pluginPageUrl(GatewayUrl.parse("https://hermes.example.ts.net/hermes"), "/kanban"),
        )
        assertEquals(
            "https://hermes.example.ts.net/hermes/kanban?view=compact#/kanban?view=compact",
            pluginPageUrl(GatewayUrl.parse("https://hermes.example.ts.net/hermes"), "/kanban?view=compact"),
        )
        assertEquals(
            "https://hermes.example.ts.net/hermes/kanban#existing",
            pluginPageUrl(GatewayUrl.parse("https://hermes.example.ts.net/hermes"), "/kanban#existing"),
        )
    }
}
