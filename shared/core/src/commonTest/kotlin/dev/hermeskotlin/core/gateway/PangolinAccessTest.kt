package dev.hermeskotlin.core.gateway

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
import kotlin.test.assertNull

class PangolinAccessTest {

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

        assertNull(seen.single().headers[PANGOLIN_ACCESS_TOKEN_ID])
        assertNull(seen.single().headers[PANGOLIN_ACCESS_TOKEN])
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
}
