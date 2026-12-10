package dev.hermeskotlin.core.plugins

import dev.hermeskotlin.core.gateway.GatewayUrl
import dev.hermeskotlin.core.network.ApiResult
import dev.hermeskotlin.core.network.createHttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

class GenUiLivingTest {
    private val gateway = GatewayUrl.parse("https://fixture.example/prefix")
    private val json = headersOf(HttpHeaders.ContentType, "application/json")

    @Test
    fun historyAndLinksStayOnTheOwningProfileAndMarkdownUsesTheSelectedRevision() = runTest {
        val calls = mutableListOf<String>()
        createHttpClient(MockEngine { request ->
            calls += request.url.encodedPath + "?" + request.url.encodedQuery
            val body = when (request.url.encodedPath.substringAfter("/blocks/")) {
                "7f3a09bc" -> """{"links":[{"id":"0badc0de","note":"Previous chart"},{"id":"../bad"}]}"""
                "7f3a09bc/versions" -> """{"versions":[{"version":2,"current":true},{"version":1,"current":false}]}"""
                "7f3a09bc/markdown" -> """{"markdown":"# Archived board"}"""
                else -> error("unexpected route")
            }
            respond(body, headers = json)
        }).use { client ->
            val api = GenUiApi(client)
            val links = assertIs<ApiResult.Success<List<GenUiBoardLink>>>(api.links(gateway, "work", "7f3a09bc")).value
            assertEquals(listOf(GenUiBoardLink("0badc0de", "Previous chart")), links)
            val versions = assertIs<ApiResult.Success<List<GenUiRevision>>>(api.versions(gateway, "work", "7f3a09bc")).value
            assertEquals(listOf(GenUiRevision(2, true), GenUiRevision(1, false)), versions)
            assertEquals(ApiResult.Success("# Archived board"), api.markdown(gateway, "work", "7f3a09bc", 1))
            assertEquals(listOf("7f3a09bc?profile=work", "7f3a09bc/versions?profile=work",
                "7f3a09bc/markdown?profile=work&version=1"), calls.map { it.substringAfter("/blocks/") })
        }
    }
}
