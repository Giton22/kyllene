package dev.hermeskotlin.core.plugins

import dev.hermeskotlin.core.gateway.GatewayUrl
import dev.hermeskotlin.core.network.ApiResult
import dev.hermeskotlin.core.network.createHttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull

class GenUiDashboardsTest {
    private val gateway = GatewayUrl.parse("https://fixture.example/prefix")
    private val json = headersOf(HttpHeaders.ContentType, "application/json")

    @Test
    fun dashboardLinksPreserveMountAndProfileAndUseTheBrowserForASeparateAddress() {
        val same = webappConfig("""{"enabled":true,"public_url":"https://fixture.example:443/prefix/"}""")
        assertEquals(
            GenUiDashboardLink("https://fixture.example/prefix/?profile=vail#/genui-today", inApp = true),
            genUiDashboardLink(gateway, same, "vail", "today"),
        )
        val separate = webappConfig("""{"enabled":true,"public_url":"https://web.example:8443/hermes"}""")
        assertEquals(
            GenUiDashboardLink("https://web.example:8443/hermes/?profile=a%2Bb#/genui-board/sales", inApp = false),
            genUiDashboardLink(gateway, separate, "a+b", "sales"),
        )
        val differentPort = webappConfig("""{"enabled":true,"public_url":"https://fixture.example:9120/prefix"}""")
        assertEquals(
            GenUiDashboardLink("https://fixture.example:9120/prefix/?profile=default#/genui-today", inApp = false),
            genUiDashboardLink(gateway, differentPort, "default", "today"),
        )
    }

    @Test
    fun dashboardLinksRequireAnEnabledWebappAndAKnownAddress() {
        assertNull(genUiDashboardLink(gateway, webappConfig("""{"enabled":true,"port":9120}"""), "default", "today"))
        assertNull(genUiDashboardLink(gateway, webappConfig("""{"enabled":false,"port":443}"""), "default", "today"))
        val same = webappConfig("""{"enabled":true,"port":443}""")
        assertEquals(
            GenUiDashboardLink("https://fixture.example/prefix/?profile=default#/genui-board/sales", inApp = true),
            genUiDashboardLink(gateway, same, "default", "sales"),
        )
        assertNull(genUiDashboardLink(gateway, same, "default", "../unrelated"))
        assertNull(genUiDashboardLink(gateway, webappConfig(
            """{"enabled":true,"public_url":"https://user:secret@web.example"}""",
        ), "default", "today"))
    }

    private fun webappConfig(value: String) = Json.parseToJsonElement("""{"webapp":$value}""").jsonObject

    @Test
    fun discoversTodayAndSavedDashboardsAndRefreshesOnlyTheSelectedPage() = runTest {
        val calls = mutableListOf<String>()
        createHttpClient(MockEngine { request ->
            calls += request.method.value + " " + request.url.encodedPath.substringAfter("/hermes-genui/") +
                "?" + request.url.encodedQuery
            val body = when (request.url.encodedPath.substringAfter("/hermes-genui/")) {
                "dashboard/head" -> """{"title":"Today"}"""
                "dashboard" -> """{"title":"Today","blocks":[]}"""
                "pages" -> """{"pages":[{"slug":"sales","title":"Sales","kind":"dashboard"},{"slug":"../elsewhere","title":"Bad","kind":"dashboard"}]}"""
                "pages/sales" -> """{"title":"Sales","at":null,"refreshing":false,"error":null,"blocks":[]}"""
                "pages/sales/refresh" -> """{"at":null,"refreshing":true,"error":null}"""
                else -> error("unexpected route")
            }
            respond(body, headers = json)
        }).use { client ->
            val api = GenUiApi(client)
            assertEquals(ApiResult.Success(GenUiToday("Today")), api.today(gateway, "work"))
            assertNull(assertIs<ApiResult.Success<GenUiDashboardStatus?>>(api.dashboardStatus(gateway, "work", "today")).value)
            val pages = assertIs<ApiResult.Success<List<GenUiDashboard>>>(api.dashboards(gateway, "work")).value
            assertEquals(listOf(GenUiDashboard("sales", "Sales", "dashboard")), pages)
            assertEquals(ApiResult.Success(GenUiDashboardStatus(refreshing = false)), api.dashboardStatus(gateway, "work", "sales"))
            assertEquals(ApiResult.Success(GenUiDashboardStatus(refreshing = true)), api.refreshDashboard(gateway, "work", "sales"))
            assertIs<ApiResult.Failed>(api.refreshDashboard(gateway, "work", "../elsewhere"))
            assertEquals(listOf("GET dashboard/head?profile=work", "GET dashboard?profile=work", "GET pages?profile=work",
                "GET pages/sales?profile=work", "POST pages/sales/refresh?profile=work"), calls)
        }
    }
    @Test
    fun unknownRefreshRepliesCannotBeTreatedAsAnIdleDashboard() = runTest {
        createHttpClient(MockEngine { respond("{}", headers = json) }).use { client ->
            val api = GenUiApi(client)
            assertIs<ApiResult.Failed>(api.refreshDashboard(gateway, "work", "sales"))
            assertIs<ApiResult.Failed>(api.dashboardStatus(gateway, "work", "sales"))
        }
    }

}
