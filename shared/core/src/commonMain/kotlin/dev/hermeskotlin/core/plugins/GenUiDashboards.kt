package dev.hermeskotlin.core.plugins

import dev.hermeskotlin.core.gateway.GatewayUrl
import dev.hermeskotlin.core.network.ApiResult
import dev.hermeskotlin.core.network.apiCall
import dev.hermeskotlin.core.network.map
import io.ktor.client.call.body
import io.ktor.client.request.get
import io.ktor.client.request.parameter
import io.ktor.client.request.post
import io.ktor.http.URLBuilder
import io.ktor.http.Url
import io.ktor.http.encodedPath
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull

const val GENUI_PLUGIN = "hermes-genui"
const val GENUI_TODAY = "today"

@Serializable
data class GenUiToday(val title: String? = null)

@Serializable
data class GenUiDashboard(val slug: String, val title: String, val kind: String)

@Serializable
data class GenUiDashboardStatus(
    val at: String? = null,
    val refreshing: Boolean,
    val error: String? = null,
)

@Serializable
private data class PagesResponse(val pages: List<GenUiDashboard>)

@Serializable
private data class TodaySnapshot(val snapshots: GenUiDashboardStatus? = null)

private val pageSlug = Regex("[a-z0-9-]{1,40}")

data class GenUiDashboardLink(val url: String, val inApp: Boolean)

/** GenUI registers these routes in the Webapp's hash router using the page slug. */
fun genUiDashboardLink(
    gateway: GatewayUrl,
    config: JsonObject,
    profile: String,
    slug: String,
): GenUiDashboardLink? {
    if (!pageSlug.matches(slug)) return null
    val webapp = config["webapp"] as? JsonObject ?: return null
    if ((webapp["enabled"] as? JsonPrimitive)?.booleanOrNull != true) return null
    val publicUrl = (webapp["public_url"] as? JsonPrimitive)?.takeIf { it.isString }?.content.orEmpty()
    val current = Url(gateway.withoutUserInfo().value)
    val webappUrl = if (publicUrl.isBlank()) {
        val port = (webapp["port"] as? JsonPrimitive)?.intOrNull ?: 9120
        current.takeIf { it.port == port } ?: return null
    } else {
        if (!publicUrl.startsWith("https://", ignoreCase = true) && !publicUrl.startsWith("http://", ignoreCase = true)) return null
        val parsed = runCatching { Url(publicUrl) }.getOrNull() ?: return null
        if (parsed.host.isBlank() || parsed.encodedUser != null || parsed.encodedPassword != null ||
            !parsed.parameters.isEmpty() || parsed.fragment.isNotEmpty()) return null
        parsed
    }
    val inApp = webappUrl.protocol == current.protocol && webappUrl.host.equals(current.host, ignoreCase = true) &&
        webappUrl.port == current.port && webappUrl.encodedPath.trimEnd('/') == current.encodedPath.trimEnd('/')
    val link = URLBuilder(if (inApp) current else webappUrl).apply {
        encodedPath = encodedPath.trimEnd('/') + "/"
        parameters.append("profile", profile)
        encodedFragment = if (slug == GENUI_TODAY) "/genui-today" else "/genui-board/$slug"
    }
    return GenUiDashboardLink(link.buildString(), inApp)
}

suspend fun GenUiApi.today(url: GatewayUrl, profile: String?): ApiResult<GenUiToday> =
    dashboardResource(url, profile, "dashboard/head")

suspend fun GenUiApi.dashboards(url: GatewayUrl, profile: String?): ApiResult<List<GenUiDashboard>> =
    dashboardResource<PagesResponse>(url, profile, "pages").map { response ->
        response.pages.filter { it.kind == "dashboard" && it.slug != GENUI_TODAY && pageSlug.matches(it.slug) }
            .distinctBy { it.slug }
    }

suspend fun GenUiApi.dashboardStatus(
    url: GatewayUrl,
    profile: String?,
    slug: String,
): ApiResult<GenUiDashboardStatus?> {
    if (!pageSlug.matches(slug)) return ApiResult.Failed(400, "Invalid GenUI dashboard")
    if (slug == GENUI_TODAY) {
        return dashboardResource<TodaySnapshot>(url, profile, "dashboard").map { it.snapshots }
    }
    return dashboardResource<GenUiDashboardStatus>(url, profile, "pages/$slug")
}

suspend fun GenUiApi.refreshDashboard(
    url: GatewayUrl,
    profile: String?,
    slug: String,
): ApiResult<GenUiDashboardStatus> {
    if (!pageSlug.matches(slug)) return ApiResult.Failed(400, "Invalid GenUI dashboard")
    return apiCall {
        client.post(url.resolve("api/plugins/$GENUI_PLUGIN/pages/$slug/refresh")) {
            profile?.let { parameter("profile", it) }
        }
    }.map { it.body() }
}

private suspend inline fun <reified T> GenUiApi.dashboardResource(
    url: GatewayUrl,
    profile: String?,
    path: String,
): ApiResult<T> = apiCall {
    client.get(url.resolve("api/plugins/$GENUI_PLUGIN/$path")) {
        profile?.let { parameter("profile", it) }
    }
}.map { it.body<T>() }
