package dev.hermeskotlin.core.auth

import dev.hermeskotlin.core.gateway.GatewayRepository
import dev.hermeskotlin.core.gateway.SavedGateway
import dev.hermeskotlin.core.storage.InMemoryKeyValueStore
import io.ktor.http.Cookie
import io.ktor.http.CookieEncoding
import io.ktor.http.Url
import io.ktor.http.parseServerSetCookieHeader
import io.ktor.http.renderCookieHeader
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PersistentCookiesStorageTest {

    private var now = 1_000_000L
    private val storage = PersistentCookiesStorage(InMemoryKeyValueStore()) { now }
    private val https = Url("https://hermes.example.ts.net/api/status")

    @Test
    fun hostOnlyCookieDoesNotLeakToOtherHostsOrPlainHttp() = runTest {
        storage.addCookie(https, Cookie("a", "1", path = "/", secure = true))
        assertEquals(1, storage.get(https).size)
        assertTrue(storage.get(Url("https://other.ts.net/")).isEmpty())
        assertTrue(storage.get(Url("https://sub.hermes.example.ts.net/")).isEmpty())
        assertTrue(storage.get(Url("http://hermes.example.ts.net/")).isEmpty())
    }

    @Test
    fun maxAgeExpires() = runTest {
        storage.addCookie(https, Cookie("a", "1", maxAge = 10, path = "/"))
        assertEquals(1, storage.get(https).size)
        now += 11_000
        assertTrue(storage.get(https).isEmpty())
    }

    @Test
    fun replacingCookieKeepsOneCopyAndZeroMaxAgeDeletes() = runTest {
        storage.addCookie(https, Cookie("a", "1", maxAge = 100, path = "/"))
        storage.addCookie(https, Cookie("a", "2", maxAge = 100, path = "/"))
        assertEquals(listOf("2"), storage.get(https).map { it.value })
        storage.addCookie(https, Cookie("a", "", maxAge = 0, path = "/"))
        assertTrue(storage.get(https).isEmpty())
    }

    @Test
    fun base64urlTokenValueSurvivesStoreAndSendWithoutUriEncoding() = runTest {
        // Hermes signs session tokens as padded base64url, so the cookie value ends in '='.
        // Ktor's default URI encoding would send it as %3D and the server's HMAC check would fail.
        val token = "eyJzdWIiOiJoYW1vdWRpIn0.c2lnbmF0dXJl=="
        val setCookie = parseServerSetCookieHeader(
            "hermes_session_at=$token; HttpOnly; Max-Age=43200; Path=/; SameSite=lax",
        )
        assertEquals(CookieEncoding.RAW, setCookie.encoding)

        storage.addCookie(https, setCookie)
        val sent = storage.get(https).single()

        assertEquals(token, sent.value)
        assertEquals(CookieEncoding.RAW, sent.encoding)
        val header = renderCookieHeader(sent)
        assertEquals("hermes_session_at=$token", header)
        assertFalse(header.contains("%3D"), "value must not be URI-encoded on the wire")
    }

    @Test
    fun quotedTokenFromTheGatewayGoesBackAsTheGatewayReadsIt() = runTest {
        // The gateway's cookie library quotes a value containing '=', so the real header carries quotes (#67).
        // They come off on the way in; the padding has to survive on the way out.
        val token = "eyJzdWIiOiJoYW1vdWRpIn0.c2lnbmF0dXJl=="
        storage.addCookie(https, parseServerSetCookieHeader("hermes_session_at=\"$token\"; HttpOnly; Max-Age=43200; Path=/; SameSite=lax"))

        assertEquals("hermes_session_at=$token", renderCookieHeader(storage.get(https).single()))
    }

    @Test
    fun aQuotedValueWithASpaceStillGoesOut() = runTest {
        // The gateway's cookie library keeps a space inside the quotes. Raw, it goes back as the value itself
        // (which the gateway's parser reads as sent), not as `my%20sso`, and sending doesn't throw.
        storage.addCookie(https, parseServerSetCookieHeader("hermes_session_provider=\"my sso\"; HttpOnly; Path=/"))

        assertEquals("hermes_session_provider=my sso", renderCookieHeader(storage.get(https).single()))
    }

    @Test
    fun cookieStoredBeforeEncodingFieldExistedIsReSentRaw() = runTest {
        // A v1 StoredCookie JSON with no `encoding` field (as persisted before the fix).
        val legacy = InMemoryKeyValueStore().apply {
            put(
                "cookies.v1",
                """[{"name":"hermes_session_at","value":"tok==","domain":"hermes.example.ts.net",""" +
                    """"hostOnly":true,"path":"/","secure":true,"httpOnly":true,"expiresAt":null}]""",
            )
        }
        val sent = PersistentCookiesStorage(legacy) { now }.get(https).single()
        assertEquals(CookieEncoding.RAW, sent.encoding)
        assertEquals("hermes_session_at=tok==", renderCookieHeader(sent))
    }

    private val one = Url("http://hermes.example.ts.net:9119/api/status")
    private val other = Url("http://hermes.example.ts.net:9120/api/status")
    private val sessionNames = listOf(SESSION_AT, SESSION_RT, SESSION_PROVIDER)

    /** A sign-in as stored before a cookie's port was kept. */
    private suspend fun signedInWithoutPorts() = InMemoryKeyValueStore().apply {
        put(
            "cookies.v1",
            sessionNames.joinToString(",", "[", "]") {
                """{"name":"$it","value":"old","domain":"hermes.example.ts.net",""" +
                    """"hostOnly":true,"path":"/","secure":false,"httpOnly":true,"expiresAt":null}"""
            },
        )
    }

    @Test
    fun aHostOnlyCookieGoesBackToItsOwnPortOnly() = runTest {
        storage.addCookie(one, Cookie("hermes_session_at", "one", maxAge = 100, path = "/"))
        assertFalse(storage.hasCookies(other))

        storage.addCookie(other, Cookie("hermes_session_at", "other", maxAge = 100, path = "/"))
        assertEquals("one", storage.get(one).single().value)
        assertEquals("other", storage.get(other).single().value)
        assertEquals(listOf("hermes_session_at=one; Path=/"), storage.webCookies("http://hermes.example.ts.net:9119/kanban").values)

        // The port of a scheme's own is the same one, written or not, for calls and for the socket.
        storage.addCookie(https, Cookie("hermes_session_at", "tls", maxAge = 100, path = "/", secure = true))
        assertEquals("tls", storage.get(Url("https://hermes.example.ts.net:443/")).single().value)
        assertEquals("tls", storage.get(Url("wss://hermes.example.ts.net/api/ws")).single().value)

        // A cookie with a Domain is for every port.
        storage.addCookie(one, Cookie("scoped", "v", maxAge = 100, domain = "example.ts.net", path = "/"))
        assertEquals(listOf("hermes_session_at", "scoped"), storage.get(other).map { it.name })
    }

    @Test
    fun aCookieStoredWithoutItsPortStaysWithTheOneGatewaySavedThere() = runTest {
        val store = signedInWithoutPorts()
        val gateways = GatewayRepository(store)
        gateways.save(SavedGateway("http://hermes.example.ts.net:9119"))
        val jar = PersistentCookiesStorage(store, gateways) { now }
        assertFalse(jar.hasCookies(other))

        // The first thing after the update is a sign-in to a second gateway there, then the app starts again.
        for (name in sessionNames) jar.addCookie(other, Cookie(name, "other", maxAge = 100, path = "/"))
        gateways.save(SavedGateway("http://hermes.example.ts.net:9120"))
        val restarted = PersistentCookiesStorage(store, gateways) { now }
        assertEquals(List(3) { "old" }, restarted.get(one).map { it.value })
        assertEquals(List(3) { "other" }, restarted.get(other).map { it.value })

        restarted.clear(other)
        assertEquals(List(3) { "old" }, restarted.get(one).map { it.value })
    }

    @Test
    fun aCookieStoredWithoutItsPortGoesToEveryPortSavedThereUntilOneSetsIt() = runTest {
        val store = signedInWithoutPorts()
        val gateways = GatewayRepository(store)
        gateways.save(SavedGateway("http://hermes.example.ts.net:9119"))
        gateways.save(SavedGateway("http://hermes.example.ts.net:9120"))
        val jar = PersistentCookiesStorage(store, gateways) { now }
        for (gateway in listOf(one, other)) assertEquals(List(3) { "old" }, jar.get(gateway).map { it.value })

        for (name in sessionNames) jar.addCookie(one, Cookie(name, "new", maxAge = 100, path = "/"))
        assertEquals(List(3) { "new" }, jar.get(one).map { it.value })
        assertFalse(jar.hasCookies(other))
    }

    @Test
    fun aLegacySecureCookieStaysWithTheHttpsGatewayWhenPlainHttpSharesTheHost() = runTest {
        val store = InMemoryKeyValueStore().apply {
            put(
                "cookies.v1",
                """[{"name":"__Host-hermes_session_at","value":"tls-old","domain":"hermes.example.ts.net",""" +
                    """"hostOnly":true,"path":"/","secure":true,"httpOnly":true,"expiresAt":null}]""",
            )
        }
        val gateways = GatewayRepository(store)
        gateways.save(SavedGateway("https://hermes.example.ts.net"))
        gateways.save(SavedGateway("http://hermes.example.ts.net:9119"))
        val jar = PersistentCookiesStorage(store, gateways) { now }

        // A 401 from the plain-HTTP gateway clears all cookie variants (including __Host-...; Secure),
        // and signing out of the plain-HTTP gateway clears its cookies: neither may touch the HTTPS session.
        jar.addCookie(one, Cookie("__Host-hermes_session_at", "", maxAge = 0, path = "/", secure = true, httpOnly = true))
        jar.clear(one)
        assertEquals(listOf("tls-old"), jar.get(https).map { it.value })

        // And the migrated cookie carries the HTTPS port, so another HTTPS port on the same host does not get it.
        assertFalse(jar.hasCookies(Url("https://hermes.example.ts.net:8443/api/status")))
    }

    @Test
    fun plainHttpCannotClearUnmigratedSecureCookiesAndUppercaseHostClearsParentDomain() = runTest {
        val store = InMemoryKeyValueStore().apply {
            put(
                "cookies.v1",
                """[{"name":"__Host-hermes_session_at","value":"tls-old","domain":"hermes.example.ts.net",""" +
                    """"hostOnly":true,"path":"/","secure":true,"httpOnly":true,"expiresAt":null}]""",
            )
            // Also verify a malformed saved gateway entry never breaks loading cookies.
            put(
                "gateways.v1",
                """{"gateways":[{"url":"not://a-valid-gateway"},{"url":"https://hermes.example.ts.net"},{"url":"https://hermes.example.ts.net:8443"},{"url":"http://hermes.example.ts.net:9119"}]}""",
            )
        }
        val jar = PersistentCookiesStorage(store, GatewayRepository(store)) { now }

        // Two HTTPS ports exist so port stays null, yet plain HTTP still cannot delete the Secure cookie.
        jar.addCookie(one, Cookie("__Host-hermes_session_at", "", maxAge = 0, path = "/", secure = true, httpOnly = true))
        jar.clear(one)
        assertEquals(listOf("tls-old"), jar.get(https).map { it.value })

        // Uppercase host in URL still clears a parent-domain cookie on sign-out.
        val upperSub = Url("https://Sub.Example.TS.NET/api/status")
        jar.addCookie(upperSub, Cookie("scoped", "v", maxAge = 100, domain = "example.ts.net", path = "/", secure = true))
        assertTrue(jar.hasCookies(upperSub))
        jar.clear(upperSub)
        assertFalse(jar.hasCookies(upperSub))
    }

    @Test
    fun hostOnlyCookieClearOnOnePortLeavesDomainCookieAlone() = runTest {
        storage.addCookie(other, Cookie("shared", "domain-val", maxAge = 100, domain = "hermes.example.ts.net", path = "/"))
        storage.addCookie(one, Cookie("shared", "", maxAge = 0, path = "/"))
        assertEquals(listOf("domain-val"), storage.get(other).map { it.value })
    }

    @Test
    fun pathScoping() = runTest {
        storage.addCookie(https, Cookie("p", "1", maxAge = 100, path = "/prefix"))
        assertTrue(storage.get(Url("https://hermes.example.ts.net/prefix/api/ws")).isNotEmpty())
        assertTrue(storage.get(Url("https://hermes.example.ts.net/prefixed")).isEmpty())
        assertTrue(storage.get(Url("https://hermes.example.ts.net/")).isEmpty())
    }

    @Test
    fun webCookiesCarryWhatTheWebViewJarNeeds() = runTest {
        storage.addCookie(https, Cookie("hermes_session_at", "abc=", path = "/", secure = true, httpOnly = true))
        storage.addCookie(https, Cookie("scoped", "v", domain = "hermes.example.ts.net", path = "/", secure = true))
        val values = storage.webCookies("https://hermes.example.ts.net/example-board").values

        // A host-only cookie goes in without a Domain; one with an explicit scope keeps it.
        assertTrue("hermes_session_at=abc=; Path=/; Secure; HttpOnly" in values)
        assertTrue("scoped=v; Path=/; Domain=hermes.example.ts.net; Secure" in values)
    }

    @Test
    fun webCookiesSkipWhatDoesNotMatch() = runTest {
        storage.addCookie(https, Cookie("a", "1", path = "/", secure = true))
        // A secure session cookie never goes to a plain-http view, and an unreadable URL gets nothing.
        assertTrue(storage.webCookies("http://hermes.example.ts.net/").values.isEmpty())
        assertTrue(storage.webCookies("not a url").values.isEmpty())
    }

    @Test
    fun webCookiesCarryCookiesForOtherPathsOnTheHost() = runTest {
        // The page is opened at its own path but calls the gateway's API under /api, so an /api-scoped
        // session cookie must reach the view's jar too, still scoped to /api.
        storage.addCookie(https, Cookie("api_only", "v", path = "/api", secure = true))
        val values = storage.webCookies("https://hermes.example.ts.net/example-board").values
        assertEquals(listOf("api_only=v; Path=/api; Secure"), values)
    }

    @Test
    fun webCookiesKeepTheRefreshTokenAndSayWhenTheAccessTokenLapses() = runTest {
        storage.addCookie(https, Cookie("__Host-hermes_session_at", "at", maxAge = 3600, path = "/", secure = true, httpOnly = true))
        storage.addCookie(https, Cookie("__Host-hermes_session_rt", "rt", maxAge = 86400, path = "/", secure = true, httpOnly = true))
        storage.addCookie(https, Cookie("__Host-hermes_session_provider", "basic", path = "/", secure = true, httpOnly = true))

        val lent = storage.webCookies("https://hermes.example.ts.net/example-board")

        // Only the app renews: a page holding the rotating refresh token could replay it behind the app's back.
        assertEquals(listOf("__Host-hermes_session_at", "__Host-hermes_session_provider"), lent.values.map { it.substringBefore('=') })
        assertEquals(now + 3_600_000, lent.accessExpiresAt)
    }

    @Test
    fun webCookiesExcludeWebappSuffixedRefreshTokenAndKeepSignInBinding() = runTest {
        val gw = "7ded938bf98a6e38"
        storage.addCookie(https, Cookie("__Host-hermes_session_at_$gw", "at", maxAge = 900, path = "/", secure = true, httpOnly = true))
        storage.addCookie(https, Cookie("__Host-hermes_session_rt_$gw", "rt", maxAge = 86400, path = "/", secure = true, httpOnly = true))
        storage.addCookie(https, Cookie("__Host-hermes_session_provider_$gw", "basic", path = "/", secure = true, httpOnly = true))
        storage.addCookie(https, Cookie("__Host-hermes_webapp_signin_$gw", "sig", maxAge = 86400, path = "/", secure = true, httpOnly = true))

        val lent = storage.webCookies("https://hermes.example.ts.net/kanban")

        assertEquals(
            listOf(
                "__Host-hermes_session_at_$gw",
                "__Host-hermes_session_provider_$gw",
                "__Host-hermes_webapp_signin_$gw",
            ),
            lent.values.map { it.substringBefore('=') },
        )
        assertEquals(now + 900_000, lent.accessExpiresAt)
    }

    @Test
    fun webCookiesExcludeSecureAndBareSuffixedRefreshTokens() = runTest {
        val gw = "0123456789abcdef"
        storage.addCookie(https, Cookie("__Secure-hermes_session_at_$gw", "at", maxAge = 600, path = "/hermes", secure = true, httpOnly = true))
        storage.addCookie(https, Cookie("__Secure-hermes_session_rt_$gw", "rt", maxAge = 86400, path = "/hermes", secure = true, httpOnly = true))
        val lentHttps = storage.webCookies("https://hermes.example.ts.net/hermes/kanban")
        assertEquals(listOf("__Secure-hermes_session_at_$gw"), lentHttps.values.map { it.substringBefore('=') })
        assertEquals(now + 600_000, lentHttps.accessExpiresAt)

        val http = Url("http://127.0.0.1:9119/api/status")
        storage.addCookie(http, Cookie("hermes_session_at_$gw", "at2", maxAge = 300, path = "/", secure = false, httpOnly = true))
        storage.addCookie(http, Cookie("hermes_session_rt_$gw", "rt2", maxAge = 86400, path = "/", secure = false, httpOnly = true))
        val lentHttp = storage.webCookies("http://127.0.0.1:9119/kanban")
        assertEquals(listOf("hermes_session_at_$gw"), lentHttp.values.map { it.substringBefore('=') })
        assertEquals(now + 300_000, lentHttp.accessExpiresAt)
    }
}
