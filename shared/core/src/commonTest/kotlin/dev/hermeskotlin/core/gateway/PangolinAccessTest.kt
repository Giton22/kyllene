package dev.hermeskotlin.core.gateway

import dev.hermeskotlin.core.network.ApiResult
import dev.hermeskotlin.core.network.GatewayFailure
import dev.hermeskotlin.core.network.PANGOLIN_ACCESS_BLOCKED
import dev.hermeskotlin.core.network.apiCall
import dev.hermeskotlin.core.network.createHttpClient
import dev.hermeskotlin.core.storage.InMemoryKeyValueStore
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandler
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.get
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull

class PangolinAccessTest {

    private val url = GatewayUrl.parse("https://hermes.example.com")
    private val token = PangolinAccessToken("pangolin-id", "pangolin-secret")
    private val store = InMemoryKeyValueStore()
    private val access = AccessTokens(store)
    private val seen = mutableListOf<HttpRequestData>()
    private val json = headersOf(HttpHeaders.ContentType, "application/json")

    private fun client(handler: MockRequestHandler) =
        createHttpClient(MockEngine { request -> seen += request; handler(request) }, access = access)

    @Test
    fun tokenGoesOnlyToItsOwnHost() = runTest {
        access.setPangolin("Hermes.Example.com", token)
        val http = client { respond("{}", HttpStatusCode.OK, json) }

        http.get("https://hermes.example.com/api/status")
        http.get("https://elsewhere.example.com/api/status")

        assertEquals("pangolin-id", seen[0].headers[PANGOLIN_ACCESS_TOKEN_ID])
        assertEquals("pangolin-secret", seen[0].headers[PANGOLIN_ACCESS_TOKEN])
        assertNull(seen[0].headers[CF_ACCESS_CLIENT_ID])
        assertNull(seen[1].headers[PANGOLIN_ACCESS_TOKEN_ID])
        assertNull(seen[1].headers[PANGOLIN_ACCESS_TOKEN])
    }

    @Test
    fun tokenIsNeverSentInPlainText() = runTest {
        access.setPangolin("hermes.example.com", token)
        val http = client { respond("{}", HttpStatusCode.OK, json) }

        http.get("http://hermes.example.com:9119/api/status")

        assertNull(seen.single().headers[PANGOLIN_ACCESS_TOKEN_ID])
        assertNull(seen.single().headers[PANGOLIN_ACCESS_TOKEN])
    }

    @Test
    fun blankTokenFieldsAreNotSent() = runTest {
        access.setPangolin("hermes.example.com", PangolinAccessToken("pangolin-id", ""))
        val http = client { respond("{}", HttpStatusCode.OK, json) }

        http.get("https://hermes.example.com/api/status")

        assertNull(access.getPangolin("hermes.example.com"))
        assertNull(seen.single().headers[PANGOLIN_ACCESS_TOKEN_ID])
        assertNull(seen.single().headers[PANGOLIN_ACCESS_TOKEN])
    }

    @Test
    fun tokensWithIllegalHeaderCharactersAreIgnoredWithoutThrowing() = runTest {
        for (bad in listOf(
            PangolinAccessToken("id\r\nEvil: 1", "secret"),
            PangolinAccessToken("id", "sec\nret"),
            PangolinAccessToken("id", "sec\u00A0ret"),
            PangolinAccessToken("id", "sec\u200Bret"),
        )) {
            access.setPangolin("hermes.example.com", bad)
            assertNull(access.getPangolin("hermes.example.com"), "expected $bad to be rejected")
            val http = client { respond("{}", HttpStatusCode.OK, json) }
            http.get("https://hermes.example.com/api/status")
            assertNull(seen.last().headers[PANGOLIN_ACCESS_TOKEN_ID])
            assertNull(seen.last().headers[PANGOLIN_ACCESS_TOKEN])
        }
    }

    @Test
    fun retainOnlyForgetsPangolinTokensOfOtherHosts() = runTest {
        access.setPangolin("hermes.example.com", token)
        access.setPangolin("old.example.com", token)

        access.retainOnly(listOf("HERMES.example.com."))

        assertEquals(token, access.getPangolin("hermes.example.com"))
        assertNull(access.getPangolin("old.example.com"))
    }

    @Test
    fun tokensSurviveARestartAndCanBeForgotten() = runTest {
        access.setPangolin("hermes.example.com", token)
        assertEquals(token, AccessTokens(store).getPangolin("hermes.example.com"))

        access.setPangolin("hermes.example.com", null)
        assertNull(AccessTokens(store).getPangolin("hermes.example.com"))
    }

    @Test
    fun cloudflareAndPangolinTokensCoexistIndependently() = runTest {
        val cf = AccessToken("cf-id.access", "cf-secret")
        access.set("hermes.example.com", cf)
        access.setPangolin("hermes.example.com", token)
        val http = client { respond("{}", HttpStatusCode.OK, json) }

        http.get("https://hermes.example.com/api/status")

        assertEquals("cf-id.access", seen.single().headers[CF_ACCESS_CLIENT_ID])
        assertEquals("cf-secret", seen.single().headers[CF_ACCESS_CLIENT_SECRET])
        assertEquals("pangolin-id", seen.single().headers[PANGOLIN_ACCESS_TOKEN_ID])
        assertEquals("pangolin-secret", seen.single().headers[PANGOLIN_ACCESS_TOKEN])
    }

    @Test
    fun pangolin401OnTokenAuthedProbeSaysInvalidPangolinToken() = runTest {
        access.setPangolin(url.host, token)
        val probe = GatewayProbe(client { respond("Unauthorized", HttpStatusCode.Unauthorized) })

        val result = assertIs<ProbeResult.PangolinAccessBlocked>(probe.probe(url))

        assertEquals(401, result.httpStatus)
        val failed = assertIs<StageResult.Failed>(result.toStageResult())
        assertEquals(CheckNote(CheckNote.Kind.PangolinTokenRefused, listOf("401")), failed.problem)
        assertEquals(CheckNote.Kind.FixCheckPangolinToken, failed.fix.kind)
    }

    @Test
    fun pangolin302OnTokenAuthedProbeSaysInvalidPangolinToken() = runTest {
        access.setPangolin(url.host, token)
        val redirect = headersOf(HttpHeaders.Location, "https://pangolin.example.com/auth")
        val probe = GatewayProbe(client { respond("", HttpStatusCode.Found, redirect) })

        val result = assertIs<ProbeResult.PangolinAccessBlocked>(probe.probe(url))

        assertEquals(302, result.httpStatus)
        val failed = assertIs<StageResult.Failed>(result.toStageResult())
        assertEquals(CheckNote(CheckNote.Kind.PangolinTokenRefused, listOf("302")), failed.problem)
        assertEquals(CheckNote.Kind.FixCheckPangolinToken, failed.fix.kind)
    }

    @Test
    fun probe401And302WithoutPangolinTokenStayNotHermes() = runTest {
        val unauthorizedProbe = GatewayProbe(client { respond("Unauthorized", HttpStatusCode.Unauthorized) })
        assertIs<ProbeResult.NotHermes>(unauthorizedProbe.probe(url))

        val redirectProbe = GatewayProbe(client { respond("", HttpStatusCode.Found, headersOf(HttpHeaders.Location, "/login")) })
        assertIs<ProbeResult.NotHermes>(redirectProbe.probe(url))
    }

    @Test
    fun apiCallRedirectWithPangolinTokenSaysInvalidPangolinToken() = runTest {
        access.setPangolin(url.host, token)
        val redirect = headersOf(HttpHeaders.Location, "https://pangolin.example.com/auth")
        val http = client { respond("", HttpStatusCode.Found, redirect) }

        val result = assertIs<ApiResult.Failed>(apiCall { http.get(url.resolve("api/auth/me")) })

        assertEquals(PANGOLIN_ACCESS_BLOCKED, result.message)
        assertEquals(GatewayFailure.PangolinAccessBlocked(302), result.failure)
    }

    @Test
    fun apiCall401WithPangolinTokenStillTriggersSessionExpired() = runTest {
        access.setPangolin(url.host, token)
        val http = client { respond("""{"detail":"Not authenticated"}""", HttpStatusCode.Unauthorized, json) }

        assertEquals(ApiResult.SessionExpired, apiCall { http.get(url.resolve("api/auth/me")) })
        assertEquals(ApiResult.InvalidCredentials, apiCall(isLogin = true) { http.get(url.resolve("auth/password-login")) })
    }

    @Test
    fun apiCallNonJson401WithPangolinTokenSaysInvalidPangolinToken() = runTest {
        access.setPangolin(url.host, token)
        val http = client { respond("Unauthorized", HttpStatusCode.Unauthorized, headersOf(HttpHeaders.ContentType, "text/plain")) }

        val me = assertIs<ApiResult.Failed>(apiCall { http.get(url.resolve("api/auth/me")) })
        assertEquals(PANGOLIN_ACCESS_BLOCKED, me.message)
        assertEquals(GatewayFailure.PangolinAccessBlocked(401), me.failure)

        val login = assertIs<ApiResult.Failed>(apiCall(isLogin = true) { http.get(url.resolve("auth/password-login")) })
        assertEquals(PANGOLIN_ACCESS_BLOCKED, login.message)
        assertEquals(GatewayFailure.PangolinAccessBlocked(401), login.failure)
    }
}
