package dev.hermeskotlin.core.auth

import dev.hermeskotlin.core.chat.boolean
import dev.hermeskotlin.core.chat.string
import dev.hermeskotlin.core.gateway.GatewayUrl
import dev.hermeskotlin.core.media.webUrl
import dev.hermeskotlin.core.rpc.JsonRpcClient
import dev.hermeskotlin.core.rpc.RpcTimeoutException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import dev.hermeskotlin.core.network.ApiResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.decrementAndFetch
import kotlin.concurrent.atomics.incrementAndFetch
import kotlin.io.encoding.Base64
import kotlin.time.Duration.Companion.minutes

enum class McpSignInResult { Approved, Desktop, Failed, TimedOut, Restricted }

/** Listens on the phone's loopback address for the browser to come back from the sign-in. */
fun interface LoopbackReceiver {
    /** Starts listening on 127.0.0.1 at a free port. */
    suspend fun start(): LoopbackListener
}

interface LoopbackListener : AutoCloseable {
    /** `http://127.0.0.1:<port>/<path>`: where the gateway sends the browser back to. */
    val redirectUri: String

    /** The query of the next request to [redirectUri]'s path; that request is answered by sending the browser back to the app. */
    suspend fun awaitCallback(): Map<String, String>
}

/**
 * Signs in through the system browser, the way the gateway's native sign-in (RFC 8252 + PKCE) works: the browser
 * opens `/auth/native/authorize`, the user signs in with whatever the gateway offers (an OIDC provider, Nous, or
 * its own password page), and the gateway sends the browser to [LoopbackReceiver]'s address with a one-time code.
 * The code and the PKCE verifier, which never left the app, then buy the bearer tokens.
 */
class BrowserSignIn(
    private val auth: AuthApi,
    private val loopback: LoopbackReceiver,
    private val keepAlive: SignInKeepAlive = SignInKeepAlive.None,
) {

    /**
     * Sign-ins waiting for the browser. Usually one, but a cancelled one lets go only once its listener notices, which
     * can be after the next one started: the app is held while any waits.
     */
    @OptIn(ExperimentalAtomicApi::class)
    private val waiting = AtomicInt(0)

    /** The platform won't let the browser hand a sign-in back (battery usage Restricted): see [SignInKeepAlive.restricted]. */
    val restricted: StateFlow<Boolean> get() = keepAlive.restricted

    /** [openBrowser] shows the sign-in page. A blank [provider] lets the gateway pick, or ask when it has several. */
    suspend fun signIn(url: GatewayUrl, provider: String?, openBrowser: (String) -> Unit): ApiResult<Unit> {
        val listener = try {
            loopback.start()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return ApiResult.Failed(0, "Couldn't get ready for the browser to come back: ${e.message}")
        }
        return listener.use {
            val verifier = pkceVerifier()
            val state = randomToken(16)
            // Held while the app is still in front, which is when Android allows it, and until the code is redeemed.
            hold()
            try {
                openBrowser(auth.nativeAuthorizeUrl(url, provider, pkceChallenge(verifier), listener.redirectUri, state))
                // The gateway forgets an unfinished sign-in after 10 minutes. Anything else that reaches the address (a
                // reload of an old page, another app) doesn't carry this sign-in's state and is passed over.
                val code = withTimeoutOrNull(10.minutes) {
                    var query = listener.awaitCallback()
                    while (query["state"] != state || query["code"].isNullOrEmpty()) query = listener.awaitCallback()
                    query.getValue("code")
                }
                if (code == null) ApiResult.Failed(0, "The sign-in took too long. Try again.")
                else auth.redeemNativeCode(url, code, verifier)
            } finally {
                release()
            }
        }
    }

    /** Hermes owns the OAuth flow. Only relay a response for this listener, profile and flow. */
    suspend fun signInMcp(
        client: JsonRpcClient, profile: String?, name: String, openBrowser: (String) -> Unit,
    ): McpSignInResult {
        var flow: String? = null
        var approved = false
        suspend fun call(action: String, fields: Map<String, String> = emptyMap()): JsonObject {
            val params = buildJsonObject {
                put("name", name)
                profile?.let { put("profile", it) }
                flow?.let { put("session_id", it) }
                fields.forEach { (key, value) -> put(key, value) }
            }
            val result = client.request("mcp.servers.oauth.$action", params, 45_000) as JsonObject
            if (action == "start") check(result.boolean("ok") == true)
            return result
        }
        try {
            loopback.start().use { listener ->
                hold()
                try {
                    if (restricted.value) return McpSignInResult.Restricted
                    val redirect = listener.redirectUri
                    currentCoroutineContext().ensureActive()
                    // Hermes blocks another attempt until we cancel the session returned by start.
                    val start = withContext(NonCancellable) {
                        call("start", mapOf("client_redirect_uri" to redirect)).also {
                            flow = it.string("session_id")?.takeIf { id -> id.isNotBlank() }
                        }
                    }
                    currentCoroutineContext().ensureActive()
                    if (flow == null) return McpSignInResult.Desktop
                    val link = start.string("auth_url") ?: return McpSignInResult.Desktop
                    val url = webUrl(link)?.takeIf { it.protocol.name == "https" } ?: return McpSignInResult.Desktop
                    if (url.parameters.getAll("redirect_uri") != listOf(redirect)) return McpSignInResult.Desktop
                    val state = url.parameters.getAll("state")?.singleOrNull()?.takeIf { it.isNotBlank() } ?: return McpSignInResult.Desktop
                    openBrowser(link)
                    return withTimeoutOrNull(5.minutes) {
                        var query = listener.awaitCallback()
                        while (query["state"] != state) {
                            currentCoroutineContext().ensureActive()
                            query = listener.awaitCallback()
                        }
                        if ("error" in query || query["code"].isNullOrBlank()) return@withTimeoutOrNull McpSignInResult.Failed
                        val reply = call("callback", query.filterKeys { it == "state" || it == "code" || it == "iss" })
                        if (reply.boolean("ok") != true) return@withTimeoutOrNull McpSignInResult.Failed
                        var poll = call("poll")
                        while (poll.boolean("ok") == true && poll.string("status") == "pending") {
                            delay(1_000)
                            poll = call("poll")
                        }
                        approved = poll.boolean("ok") == true && poll.string("status") == "approved"
                        if (approved) McpSignInResult.Approved else McpSignInResult.Failed
                    } ?: McpSignInResult.TimedOut
                } finally {
                    release()
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: RpcTimeoutException) {
            return McpSignInResult.TimedOut
        } catch (_: Exception) {
            return McpSignInResult.Desktop
        } finally {
            if (flow != null && !approved) withContext(NonCancellable) {
                withTimeoutOrNull(3_000) { runCatching { call("cancel") } }
            }
        }
    }

    @OptIn(ExperimentalAtomicApi::class)
    private fun hold() {
        if (waiting.incrementAndFetch() == 1) keepAlive.hold()
    }

    @OptIn(ExperimentalAtomicApi::class)
    private fun release() {
        if (waiting.decrementAndFetch() == 0) keepAlive.release()
    }
}

/** RFC 7636 code verifier: 32 random bytes, base64url, 43 characters. */
internal fun pkceVerifier(): String = randomToken(32)

/** The S256 challenge for [verifier]: base64url of its SHA-256, without padding. */
internal fun pkceChallenge(verifier: String): String = UrlSafe.encode(sha256(verifier.encodeToByteArray()))

private fun randomToken(bytes: Int): String = UrlSafe.encode(secureRandomBytes(bytes))

private val UrlSafe = Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT)

internal expect fun sha256(bytes: ByteArray): ByteArray

internal expect fun secureRandomBytes(count: Int): ByteArray
