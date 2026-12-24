package dev.hermeskotlin.desktop.web

import dev.hermeskotlin.core.auth.WebSession
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The app's session as a plugin page's Chromium gets it, and which pages count as the gateway's own. */
class GatewayCookieTest {

    @Test
    fun aSessionCookieKeepsItsAttributes() {
        val before = System.currentTimeMillis()
        val cookie = assertNotNull(parseSetCookie("session=abc=123; Path=/api; Secure; HttpOnly; Max-Age=60"))
        assertEquals("session", cookie.name)
        // Only the first = splits: the value may hold more.
        assertEquals("abc=123", cookie.value)
        assertEquals("/api", cookie.path)
        assertTrue(cookie.secure)
        assertTrue(cookie.httponly)
        assertTrue(cookie.hasExpires)
        val expires = assertNotNull(cookie.expires).time
        assertTrue(expires >= before + 60_000 && expires <= System.currentTimeMillis() + 60_000)
    }

    @Test
    fun aCookieWithoutDomainStaysTheHostsAndLastsTheSession() {
        val cookie = assertNotNull(parseSetCookie("token=xyz"))
        assertEquals("", cookie.domain)
        assertEquals("/", cookie.path)
        assertFalse(cookie.secure)
        assertFalse(cookie.hasExpires)
    }

    @Test
    fun aDomainCoversItsSubdomains() {
        assertEquals(".example.com", parseSetCookie("a=b; Domain=example.com")?.domain)
        assertEquals(".example.com", parseSetCookie("a=b; domain=.example.com")?.domain)
    }

    @Test
    fun somethingThatIsNoCookieIsLeftOut() {
        assertNull(parseSetCookie(""))
        assertNull(parseSetCookie("novalue"))
        assertNull(parseSetCookie("=value"))
    }

    @Test
    fun bearerAndAccessHeadersStayScopedToGatewayMountAndExcludeAuthPaths() {
        val gateway = "https://hermes.example.com/hermes"
        val access = mapOf("CF-Access-Client-Id" to "id", "CF-Access-Client-Secret" to "secret")

        val boardPlan = planGatewayHeaders("$gateway/api/plugins/kanban/board", gateway, access, "AT1")
        assertEquals(access + (AUTHORIZATION_HEADER to "Bearer AT1"), boardPlan.set)
        assertTrue(boardPlan.strip.isEmpty())

        // /api/auth/* is an authenticated API route, not a public /auth/* redirect route.
        val mePlan = planGatewayHeaders("$gateway/api/auth/me", gateway, access, "AT1")
        assertEquals(access + (AUTHORIZATION_HEADER to "Bearer AT1"), mePlan.set)
        assertTrue(mePlan.strip.isEmpty())

        // /auth/* and /login keep access headers for zero-trust proxies, but always strip Authorization.
        val authPlan = planGatewayHeaders("$gateway/auth/login?provider=stub&next=%2Fkanban", gateway, access, "AT1")
        assertEquals(access, authPlan.set)
        assertEquals(setOf(AUTHORIZATION_HEADER), authPlan.strip)

        val loginPlan = planGatewayHeaders("$gateway/login?next=%2Fkanban", gateway, access, "AT1")
        assertEquals(access, loginPlan.set)
        assertEquals(setOf(AUTHORIZATION_HEADER), loginPlan.strip)

        // Sibling paths outside /hermes mount and cross-origin URLs strip both Authorization and access headers.
        val siblingPlan = planGatewayHeaders("https://hermes.example.com/hermes2/api/data", gateway, access, "AT1")
        assertTrue(siblingPlan.set.isEmpty())
        assertEquals(access.keys + AUTHORIZATION_HEADER, siblingPlan.strip)

        val otherAppPlan = planGatewayHeaders("https://hermes.example.com/other/app", gateway, access, "AT1")
        assertTrue(otherAppPlan.set.isEmpty())
        assertEquals(access.keys + AUTHORIZATION_HEADER, otherAppPlan.strip)

        val crossOriginPlan = planGatewayHeaders("https://idp.example.org/authorize", gateway, access, "AT1")
        assertTrue(crossOriginPlan.set.isEmpty())
        assertEquals(access.keys + AUTHORIZATION_HEADER, crossOriginPlan.strip)
    }

    @Test
    fun jcefSkipsCookieLendingForBearerSessionsAndLendsCookiesForPasswordSessions() {
        val bearerSession = WebSession(
            cookies = listOf("__Host-hermes_session_at=AT1; Path=/; Secure; HttpOnly"),
            headers = emptyMap(),
            expiresAt = 1_900_000_000_000,
            bearerToken = "AT1",
        )
        assertTrue(cookiesForJcef(bearerSession).isEmpty())

        val cookieSession = WebSession(
            cookies = listOf("__Host-hermes_session_at_abc=at; Path=/; Secure; HttpOnly", "__Host-hermes_webapp_signin_abc=sig; Path=/; Secure; HttpOnly"),
            headers = emptyMap(),
            expiresAt = 1_900_000_000_000,
            bearerToken = null,
        )
        assertEquals(cookieSession.cookies, cookiesForJcef(cookieSession))
    }

    @Test
    fun browseRecoveryCatchesBothLoginAndAuthLoginUnderGatewayMount() {
        val gateway = "https://hermes.example.com/hermes"
        assertTrue(shouldRecoverBrowse("$gateway/login?next=%2Fkanban", gateway))
        assertTrue(shouldRecoverBrowse("$gateway/auth/login?provider=stub&next=%2Fkanban", gateway))
        assertFalse(shouldRecoverBrowse("$gateway/kanban", gateway))
        assertFalse(shouldRecoverBrowse("https://hermes.example.com/login", gateway))
        assertFalse(shouldRecoverBrowse("https://idp.example.org/auth/login", gateway))
    }

    @Test
    fun percentEncodedAuthAndLoginPathsStripAuthorizationAndRecoverBrowse() {
        val gateway = "https://hermes.example.com/hermes"
        val access = mapOf("CF-Access-Client-Id" to "id")

        val encodedAuth = planGatewayHeaders("$gateway/%61uth/login?provider=stub", gateway, access, "AT1")
        assertEquals(access, encodedAuth.set)
        assertEquals(setOf(AUTHORIZATION_HEADER), encodedAuth.strip)
        assertTrue(shouldRecoverBrowse("$gateway/%61uth/login?provider=stub", gateway))

        val encodedLogin = planGatewayHeaders("$gateway/%6cogin", gateway, access, "AT1")
        assertEquals(access, encodedLogin.set)
        assertEquals(setOf(AUTHORIZATION_HEADER), encodedLogin.strip)
        assertTrue(shouldRecoverBrowse("$gateway/%6cogin", gateway))
    }

    @Test
    fun jcefReloadPlanAvoidsSameDocumentFragmentNoOp() {
        val base = "https://hermes.example.com/hermes/kanban"
        assertEquals(JcefReloadAction.ReloadIgnoreCache, planJcefReload("$base#/kanban", "$base#/kanban"))
        assertEquals(JcefReloadAction.BounceViaBlank, planJcefReload("$base#/settings", "$base#/kanban"))
        assertEquals(JcefReloadAction.BounceViaBlank, planJcefReload(base, "$base#/kanban"))
        assertEquals(JcefReloadAction.LoadUrl, planJcefReload("about:blank", "$base#/kanban"))
        assertEquals(JcefReloadAction.LoadUrl, planJcefReload(base, base))
    }
}
