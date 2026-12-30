package dev.hermeskotlin.core.auth

import dev.hermeskotlin.core.gateway.GatewayUrl
import dev.hermeskotlin.core.network.ApiResult
import dev.hermeskotlin.core.network.createHttpClient
import dev.hermeskotlin.core.storage.InMemoryKeyValueStore
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AuthApiTest {

    private val url = GatewayUrl.parse("https://hermes.example.ts.net")
    private val json = headersOf(HttpHeaders.ContentType, "application/json")
    private val store = InMemoryKeyValueStore()
    private val cookies = PersistentCookiesStorage(store)

    private fun api(handler: suspend MockRequestHandleScope.(HttpRequestData) -> HttpResponseData) =
        AuthApi(createHttpClient(MockEngine(handler), cookies), cookies)

    @Test
    fun signInStoresSessionCookiesAndSendsThemOnTicketMint() = runTest {
        var ticketCookie: String? = null
        val api = api { request ->
            when (request.url.encodedPath) {
                "/auth/password-login" -> {
                    val body = (request.body as OutgoingContent.ByteArrayContent).bytes().decodeToString()
                    assertTrue("\"provider\":\"basic\"" in body && "\"username\":\"me\"" in body)
                    respond(
                        """{"ok":true,"next":"/"}""", HttpStatusCode.OK,
                        headersOf(
                            HttpHeaders.SetCookie to listOf(
                                "__Host-hermes_session_at=AT1; Max-Age=900; Path=/; Secure; HttpOnly; SameSite=lax",
                                "__Host-hermes_session_rt=RT1; Max-Age=86400; Path=/; Secure; HttpOnly; SameSite=lax",
                            ),
                            HttpHeaders.ContentType to listOf("application/json"),
                        ),
                    )
                }
                "/api/auth/ws-ticket" -> {
                    ticketCookie = request.headers[HttpHeaders.Cookie]
                    respond("""{"ticket":"T-123","ttl_seconds":30}""", HttpStatusCode.OK, json)
                }
                else -> error("unexpected ${request.url}")
            }
        }

        assertIs<ApiResult.Success<Unit>>(api.signIn(url, "basic", "me", "pw"))
        assertTrue(api.hasStoredSession(url))

        val ticket = assertIs<ApiResult.Success<WsTicket>>(api.mintWsTicket(url))
        assertEquals("T-123", ticket.value.ticket)
        assertTrue(ticketCookie!!.contains("__Host-hermes_session_at=AT1"))
        assertTrue(ticketCookie!!.contains("__Host-hermes_session_rt=RT1"))

        // Persisted: a fresh jar over the same store still has the session.
        assertTrue(PersistentCookiesStorage(store).hasCookies(io.ktor.http.Url(url.value)))
    }

    @Test
    fun badPasswordIsInvalidCredentials() = runTest {
        val api = api { respond("""{"detail":"Invalid credentials"}""", HttpStatusCode.Unauthorized, json) }
        assertEquals(ApiResult.InvalidCredentials, api.signIn(url, "basic", "me", "wrong"))
    }

    @Test
    fun rateLimited() = runTest {
        val api = api { respond("""{"detail":"Too many login attempts."}""", HttpStatusCode.TooManyRequests, json) }
        assertEquals(ApiResult.RateLimited, api.signIn(url, "basic", "me", "pw"))
    }

    @Test
    fun expiredSessionOnTicketMint() = runTest {
        val api = api { respond("""{"reason":"session_expired"}""", HttpStatusCode.Unauthorized, json) }
        assertEquals(ApiResult.SessionExpired, api.mintWsTicket(url))
    }

    @Test
    fun serverErrorIsUnavailableWithDetail() = runTest {
        val api = api { respond("""{"detail":"Provider unreachable: boom"}""", HttpStatusCode.ServiceUnavailable, json) }
        val result = assertIs<ApiResult.Unavailable>(api.signIn(url, "basic", "me", "pw"))
        assertEquals("Provider unreachable: boom", result.message)
    }

    @Test
    fun meParsesUser() = runTest {
        val api = api { respond("""{"user_id":"u1","display_name":"Ada","provider":"basic","extra":1}""", HttpStatusCode.OK, json) }
        val me = assertIs<ApiResult.Success<AuthUser>>(api.me(url))
        assertEquals("Ada", me.value.label)
    }

    @Test
    fun signOutClearsCookiesEvenWhenOffline() = runTest {
        cookies.addCookie(io.ktor.http.Url(url.value), io.ktor.http.Cookie("hermes_session_rt", "RT", maxAge = 100, path = "/"))
        val api = api { throw IllegalStateException("offline") }
        api.signOut(url)
        assertFalse(api.hasStoredSession(url))
        assertNull(cookies.get(io.ktor.http.Url(url.value)).firstOrNull())
    }

    @Test
    fun twoGatewaysOnOneHostEachKeepTheirOwnSignIn() = runTest {
        val one = GatewayUrl.parse("http://hermes.example.ts.net:9119")
        val other = GatewayUrl.parse("http://hermes.example.ts.net:9120")
        val signedIn = mutableSetOf(9119, 9120)
        // As the gateway does: it signs in with cookies of one name on every port, knows only the token it gave
        // out itself, and takes the cookies back with the refusal.
        val api = api { request ->
            val port = request.url.port
            when {
                request.url.encodedPath == "/auth/password-login" ->
                    respond("{}", HttpStatusCode.OK, headersOf(HttpHeaders.SetCookie, "hermes_session_at=AT$port; Max-Age=900; Path=/; HttpOnly"))
                port in signedIn && request.headers[HttpHeaders.Cookie] == "hermes_session_at=AT$port" ->
                    respond("""{"user_id":"$port"}""", HttpStatusCode.OK, json)
                else -> respond(
                    """{"reason":"session_expired"}""", HttpStatusCode.Unauthorized,
                    headersOf(HttpHeaders.SetCookie, "hermes_session_at=; Max-Age=0; Path=/; HttpOnly"),
                )
            }
        }
        suspend fun whoAt(gateway: GatewayUrl) = (api.me(gateway) as? ApiResult.Success)?.value?.userId

        assertIs<ApiResult.Success<Unit>>(api.signIn(one, "basic", "me", "pw"))
        assertIs<ApiResult.Success<Unit>>(api.signIn(other, "basic", "me", "pw"))
        assertEquals(listOf("9119", "9120"), listOf(whoAt(one), whoAt(other)))

        // Neither a session that ran out on one nor signing out of it takes the other's along.
        signedIn -= 9120
        assertNull(whoAt(other))
        assertEquals("9119", whoAt(one))
        api.signOut(other)
        assertEquals("9119", whoAt(one))
    }
}
