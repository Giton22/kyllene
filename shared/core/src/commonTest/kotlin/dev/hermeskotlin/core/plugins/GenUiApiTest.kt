package dev.hermeskotlin.core.plugins

import dev.hermeskotlin.core.gateway.GatewayUrl
import dev.hermeskotlin.core.network.createHttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class GenUiApiTest {
    private val url = GatewayUrl.parse("https://hermes.example.ts.net")
    private val headers = headersOf(HttpHeaders.ContentType to listOf("text/html; charset=utf-8"), "X-Hermes-GenUI-Page" to listOf("1"))

    @Test
    fun missingBoardsDoNotPreventOtherBoardsFromLoadingOnTheirOwningProfile() = runTest {
        val seen = mutableListOf<String>()
        // A valid standalone page can exceed 2 MiB after the renderer and escaped board data are added.
        val fixture = "<!doctype html><button>Fixture board</button><!--" + "x".repeat(2_200_000) + "-->"
        createHttpClient(MockEngine { request ->
            seen += request.url.encodedPath + "?" + request.url.encodedQuery
            if (request.url.encodedPath.endsWith("0badc0de/page")) respond("", HttpStatusCode.NotFound)
            else respond(fixture, headers = headers)
        }).use { client ->
            val api = GenUiApi(client)
            assertEquals(GenUiPage.Missing, api.page(url, "work", "0badc0de"))
            val board = assertIs<GenUiPage.Ready>(api.page(url, "work", "7f3a09bc"))
            assertTrue(board.html == fixture, "The complete fixture should reach the browser.")
            assertEquals(
                listOf("/api/plugins/hermes-genui/blocks/0badc0de/page?profile=work", "/api/plugins/hermes-genui/blocks/7f3a09bc/page?profile=work"),
                seen,
            )
        }
    }

    @Test
    fun nonGenUiHtmlAndOversizedPagesNeverBecomeDocuments() = runTest {
        createHttpClient(MockEngine { request ->
            if (request.url.encodedPath.endsWith("0badc0de/page")) {
                respond("<html>Log in</html>", headers = headersOf(HttpHeaders.ContentType, "text/html"))
            } else {
                respond("a".repeat(4_000_001), headers = headers)
            }
        }).use { client ->
            val api = GenUiApi(client)
            assertEquals(GenUiPage.Failed, api.page(url, null, "0badc0de"))
            assertEquals(GenUiPage.Failed, api.page(url, null, "7f3a09bc"))
        }
    }

    @Test
    fun anInvalidIdMakesNoRequestAndARedirectIsNeverFollowed() = runTest {
        var calls = 0
        createHttpClient(MockEngine {
            calls++
            respond("", HttpStatusCode.Found, headersOf(HttpHeaders.Location, "https://elsewhere.test/"))
        }).use { client ->
            val api = GenUiApi(client)
            assertEquals(GenUiPage.Failed, api.page(url, null, "../secret"))
            assertEquals(GenUiPage.Failed, api.page(url, null, "7f3a09bc"))
            assertEquals(1, calls)
        }
    }
}
