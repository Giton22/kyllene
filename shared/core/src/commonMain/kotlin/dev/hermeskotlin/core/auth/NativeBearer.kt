package dev.hermeskotlin.core.auth

import dev.hermeskotlin.core.gateway.GatewayUrl
import dev.hermeskotlin.core.gateway.PANGOLIN_ACCESS_TOKEN_ID
import dev.hermeskotlin.core.gateway.isPangolinApiRefusal
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.plugins.api.Send
import io.ktor.client.plugins.api.createClientPlugin
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.request
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.URLProtocol
import io.ktor.http.contentType
import io.ktor.http.encodedPath
import io.ktor.http.isSuccess
import io.ktor.util.date.getTimeMillis
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.io.IOException
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
private data class NativeRefreshBody(@SerialName("refresh_token") val refreshToken: String, val provider: String)

/**
 * Sends the browser sign-in's access token as `Authorization: Bearer` on the `/api/` calls to its gateway. The
 * gateway doesn't refresh a bearer session itself, so this does when a call comes back 401, then retries it once.
 * The `/auth/` routes are public and get no token, and the `/api/ws` upgrade carries a ticket instead.
 *
 * A refresh the gateway turns down (`session_expired`) forgets the tokens, and the call's 401 then signs the user
 * out as usual. A refresh it can't do (its identity provider is down, 503) keeps them, and the call fails as
 * unreachable, so the app retries instead of signing out.
 */
fun nativeBearer(tokens: NativeTokens, clock: () -> Long = { getTimeMillis() }) = createClientPlugin("NativeBearer") {
    on(Send) { request ->
        val protocol = request.url.protocol
        if (protocol != URLProtocol.HTTP && protocol != URLProtocol.HTTPS || API_PATH !in request.url.encodedPath) {
            return@on proceed(request)
        }
        val session = tokens.forRequest(request.url.build()) ?: return@on proceed(request)
        request.headers[HttpHeaders.Authorization] = "Bearer ${session.accessToken}"
        val call = proceed(request)
        if (call.response.status != HttpStatusCode.Unauthorized) return@on call
        val isJson = call.response.contentType()?.match(ContentType.Application.Json) == true
        if (isPangolinApiRefusal(call.response.status.value, isJson, call.request.headers[PANGOLIN_ACCESS_TOKEN_ID] != null)) {
            return@on call
        }
        when (val refresh = refreshNativeSession(client, tokens, session, clock)) {
            is NativeRefreshOutcome.Done -> {
                val retry = HttpRequestBuilder().takeFrom(request)
                retry.headers[HttpHeaders.Authorization] = "Bearer ${refresh.session.accessToken}"
                proceed(retry)
            }
            NativeRefreshOutcome.Rejected -> call
            NativeRefreshOutcome.Unreachable -> throw IOException("The gateway couldn't renew the sign-in: its sign-in provider is unreachable.")
        }
    }
}

internal sealed interface NativeRefreshOutcome {
    data class Done(val session: NativeSession) : NativeRefreshOutcome
    /** The gateway turned the refresh token down; the tokens are forgotten. */
    data object Rejected : NativeRefreshOutcome
    /** No answer, or a 503: try again later. */
    data object Unreachable : NativeRefreshOutcome
}

/**
 * One refresh at a time per gateway: a burst of 401s or a proactive WebView renewal must not replay a rotated
 * refresh token. A refresh that couldn't get through is the answer for every call waiting on it, and for
 * [RETRY_AFTER_MS] after.
 */
internal suspend fun refreshNativeSession(
    client: HttpClient,
    tokens: NativeTokens,
    used: NativeSession,
    clock: () -> Long = { getTimeMillis() },
): NativeRefreshOutcome {
    val slot = tokens.refreshSlotFor(used.baseUrl)
    return slot.mutex.withLock {
        val gateway = GatewayUrl.parse(used.baseUrl)
        val current = tokens.get(gateway) ?: return@withLock NativeRefreshOutcome.Rejected
        // Another call refreshed while this one waited.
        if (current.accessToken != used.accessToken) return@withLock NativeRefreshOutcome.Done(current)
        if (slot.failedToken == current.accessToken && clock() - slot.failedAt < RETRY_AFTER_MS) {
            return@withLock NativeRefreshOutcome.Unreachable
        }
        val outcome = try {
            val response = client.post(gateway.resolve("auth/native/refresh")) {
                contentType(ContentType.Application.Json)
                setBody(NativeRefreshBody(current.refreshToken, current.provider.orEmpty()))
            }
            val isJson = response.contentType()?.match(ContentType.Application.Json) == true
            val pangolinRefused = isPangolinApiRefusal(response.status.value, isJson, response.request.headers[PANGOLIN_ACCESS_TOKEN_ID] != null)
            when {
                response.status.isSuccess() -> NativeRefreshOutcome.Done(response.body<NativeSession>().also { tokens.set(gateway, it) })
                pangolinRefused -> NativeRefreshOutcome.Unreachable
                response.status == HttpStatusCode.Unauthorized || response.status == HttpStatusCode.BadRequest -> {
                    tokens.set(gateway, null)
                    NativeRefreshOutcome.Rejected
                }
                else -> NativeRefreshOutcome.Unreachable
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            NativeRefreshOutcome.Unreachable
        }
        if (outcome == NativeRefreshOutcome.Unreachable) {
            slot.failedToken = current.accessToken
            slot.failedAt = clock()
        } else {
            if (slot.failedToken == current.accessToken) slot.failedToken = null
            if (outcome is NativeRefreshOutcome.Done) slot.refreshedAt = clock()
        }
        outcome
    }
}

private const val API_PATH = "/api/"
private const val RETRY_AFTER_MS = 30_000L
