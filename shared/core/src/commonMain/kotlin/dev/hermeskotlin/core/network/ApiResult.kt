package dev.hermeskotlin.core.network

import dev.hermeskotlin.core.gateway.CF_ACCESS_CLIENT_ID
import dev.hermeskotlin.core.gateway.PANGOLIN_ACCESS_TOKEN_ID
import dev.hermeskotlin.core.gateway.isAccessLoginRedirect
import dev.hermeskotlin.core.gateway.isCloudflareRefusal
import dev.hermeskotlin.core.gateway.isPangolinApiRefusal
import io.ktor.client.call.body
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.request
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.Serializable

/** Outcome of an authenticated dashboard call. */
sealed interface ApiResult<out T> {
    data class Success<T>(val value: T) : ApiResult<T>

    /** 401 on login: wrong username/password. */
    data object InvalidCredentials : ApiResult<Nothing>

    /** 401 on an authenticated call: cookies missing/expired and refresh failed — sign in again. */
    data object SessionExpired : ApiResult<Nothing>

    /** 429: login rate limit. */
    data object RateLimited : ApiResult<Nothing>

    /** Network failure or 5xx: worth retrying. [failure] says which, for the words the user sees; [message] is for logs. */
    data class Unavailable(val message: String, val failure: GatewayFailure = GatewayFailure.Other) : ApiResult<Nothing>

    /** Anything else (4xx with a message); [failure] when it says more than its status does. */
    data class Failed(val status: Int, val message: String, val failure: GatewayFailure? = null) : ApiResult<Nothing>
}

@Serializable
private data class ErrorBody(val detail: String? = null, val error: String? = null, val message: String? = null)

/** Runs [block] and classifies the response. [isLogin] maps 401 to [ApiResult.InvalidCredentials]. */
internal suspend fun apiCall(isLogin: Boolean = false, block: suspend () -> HttpResponse): ApiResult<HttpResponse> =
    try {
        val response = block()
        val status = response.status
        when {
            status.isSuccess() -> ApiResult.Success(response)
            isAccessLoginRedirect(status.value, response.headers[HttpHeaders.Location]) ||
                isCloudflareRefusal(status.value, response.headers[HttpHeaders.Server], response.isJson) ->
                ApiResult.Failed(
                    status.value, ACCESS_BLOCKED,
                    GatewayFailure.AccessBlocked(status.value, tokenSent = response.request.headers[CF_ACCESS_CLIENT_ID] != null),
                )
            isPangolinApiRefusal(status.value, response.isJson, response.request.headers[PANGOLIN_ACCESS_TOKEN_ID] != null) ->
                ApiResult.Failed(
                    status.value, PANGOLIN_ACCESS_BLOCKED,
                    GatewayFailure.PangolinAccessBlocked(status.value),
                )
            status == HttpStatusCode.Unauthorized ->
                if (isLogin) ApiResult.InvalidCredentials else ApiResult.SessionExpired
            status == HttpStatusCode.TooManyRequests -> ApiResult.RateLimited
            status.value >= 500 -> ApiResult.Unavailable(response.errorMessage(), GatewayFailure.ServerError(status.value))
            else -> ApiResult.Failed(status.value, response.errorMessage())
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        ApiResult.Unavailable(e.message ?: e::class.simpleName ?: "Connection failed", gatewayFailure(e))
    }

/** What a request stopped by Cloudflare Access fails with, on any gateway call. */
const val ACCESS_BLOCKED =
    "Cloudflare stopped the request before it reached Hermes. If Cloudflare Access protects this address, check its service token."

/** What a request stopped by Pangolin after sending a resource access token fails with, on any gateway call. */
const val PANGOLIN_ACCESS_BLOCKED =
    "Invalid Pangolin access token. Check the Token ID and Token Secret for this gateway."

private val HttpResponse.isJson: Boolean get() = contentType()?.match(ContentType.Application.Json) == true

/** `detail` is FastAPI's error key; it is a plain string except for a few structured 503s. */
private suspend fun HttpResponse.errorMessage(): String {
    val body = runCatching { body<ErrorBody>() }.getOrNull()
    return body?.detail ?: body?.message ?: body?.error ?: "HTTP ${status.value}"
}

/** Transforms a success value; a failing transform (bad JSON) becomes [ApiResult.Failed]. */
suspend fun <T, R> ApiResult<T>.map(transform: suspend (T) -> R): ApiResult<R> = when (this) {
    is ApiResult.Success -> try {
        ApiResult.Success(transform(value))
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        ApiResult.Failed(0, "Unexpected response: ${e.message}")
    }
    is ApiResult.InvalidCredentials -> this
    is ApiResult.SessionExpired -> this
    is ApiResult.RateLimited -> this
    is ApiResult.Unavailable -> this
    is ApiResult.Failed -> this
}

/** A short, user-facing description of a non-success result. */
val ApiResult<*>.errorMessage: String?
    get() = when (this) {
        is ApiResult.Success -> null
        ApiResult.InvalidCredentials -> "Wrong username or password."
        ApiResult.SessionExpired -> "Your session expired. Sign in again."
        ApiResult.RateLimited -> "Too many attempts. Wait a minute and try again."
        is ApiResult.Unavailable -> "Can't reach the gateway: $message"
        is ApiResult.Failed -> message
    }
