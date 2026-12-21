package dev.hermeskotlin.core.gateway

import dev.hermeskotlin.core.network.HermesJson
import dev.hermeskotlin.core.storage.KeyValueStore
import io.ktor.client.plugins.api.createClientPlugin
import io.ktor.http.Url
import io.ktor.http.isSecure
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer

/** A Cloudflare Access service token: lets the app through Access without a browser login. */
@Serializable
data class AccessToken(val clientId: String, val clientSecret: String)

/** A Pangolin resource access token: lets the app through Pangolin without a browser login. */
@Serializable
data class PangolinAccessToken(
    val pangolinAccessTokenId: String,
    val pangolinAccessTokenSecret: String,
)

/**
 * The service tokens for gateways behind Cloudflare Access or Pangolin, by host, kept in the encrypted
 * [KeyValueStore]. Access proxies protect a hostname, so a token goes with every request to that host and to no other.
 */
class AccessTokens(private val store: KeyValueStore) {

    private val mutex = Mutex()
    private var cache: Map<String, AccessToken>? = null
    private var pangolinCache: Map<String, PangolinAccessToken>? = null

    suspend fun get(host: String): AccessToken? = mutex.withLock {
        load()[accessHostKey(host)]?.takeIf { isValidHeaderToken(it.clientId) && isValidHeaderToken(it.clientSecret) }
    }

    /** A null [token] forgets the host's token. */
    suspend fun set(host: String, token: AccessToken?) = edit { tokens ->
        val valid = token?.takeIf { isValidHeaderToken(it.clientId) && isValidHeaderToken(it.clientSecret) }
        if (valid == null) tokens - accessHostKey(host) else tokens + (accessHostKey(host) to valid)
    }

    suspend fun getPangolin(host: String): PangolinAccessToken? = mutex.withLock {
        loadPangolin()[accessHostKey(host)]?.takeIf {
            isValidHeaderToken(it.pangolinAccessTokenId) && isValidHeaderToken(it.pangolinAccessTokenSecret)
        }
    }

    /** A null [token] forgets the host's Pangolin access token. */
    suspend fun setPangolin(host: String, token: PangolinAccessToken?) = editPangolin { tokens ->
        val valid = token?.takeIf {
            isValidHeaderToken(it.pangolinAccessTokenId) && isValidHeaderToken(it.pangolinAccessTokenSecret)
        }
        if (valid == null) tokens - accessHostKey(host) else tokens + (accessHostKey(host) to valid)
    }

    /** Forgets the tokens of every host not in [hosts], e.g. one tested but never signed in to. */
    suspend fun retainOnly(hosts: Collection<String>) {
        val keep = hosts.mapTo(HashSet(), ::accessHostKey)
        edit { tokens -> tokens.filterKeys { it in keep } }
        editPangolin { tokens -> tokens.filterKeys { it in keep } }
    }

    private suspend fun edit(transform: (Map<String, AccessToken>) -> Map<String, AccessToken>) = mutex.withLock {
        val tokens = load()
        val next = transform(tokens)
        if (next == tokens) return@withLock
        if (next.isEmpty()) store.remove(KEY) else store.put(KEY, HermesJson.encodeToString(SERIALIZER, next))
        cache = next
    }

    private suspend fun load(): Map<String, AccessToken> = cache
        ?: (store.get(KEY)?.let { runCatching { HermesJson.decodeFromString(SERIALIZER, it) }.getOrNull() } ?: emptyMap())
            .also { cache = it }

    private suspend fun editPangolin(transform: (Map<String, PangolinAccessToken>) -> Map<String, PangolinAccessToken>) = mutex.withLock {
        val tokens = loadPangolin()
        val next = transform(tokens)
        if (next == tokens) return@withLock
        if (next.isEmpty()) store.remove(PANGOLIN_KEY) else store.put(PANGOLIN_KEY, HermesJson.encodeToString(PANGOLIN_SERIALIZER, next))
        pangolinCache = next
    }

    private suspend fun loadPangolin(): Map<String, PangolinAccessToken> = pangolinCache
        ?: (store.get(PANGOLIN_KEY)?.let { runCatching { HermesJson.decodeFromString(PANGOLIN_SERIALIZER, it) }.getOrNull() } ?: emptyMap())
            .also { pangolinCache = it }

    private companion object {
        const val KEY = "cf_access_tokens.v1"
        const val PANGOLIN_KEY = "pangolin_access_tokens.v1"
        val SERIALIZER = MapSerializer(String.serializer(), AccessToken.serializer())
        val PANGOLIN_SERIALIZER = MapSerializer(String.serializer(), PangolinAccessToken.serializer())
    }
}

/** The host as Access tokens are keyed: lower case, without IPv6 brackets or a trailing dot. */
fun accessHostKey(host: String): String = host.lowercase().trim('[', ']').trimEnd('.')

/** Whether [value] is non-empty printable ASCII that HTTP clients can send as a header without throwing. */
internal fun isValidHeaderToken(value: String): Boolean =
    value.isNotEmpty() && value.all { it in '\u0021'..'\u007E' }

/**
 * Sends the host's Cloudflare Access service token and/or Pangolin resource access token on every gateway
 * request, the `/api/ws` upgrade included. Only over https/wss: access proxies are always TLS, and the secret
 * must never cross a network in plain text.
 */
fun cloudflareAccess(tokens: AccessTokens) = createClientPlugin("CloudflareAccess") {
    onRequest { request, _ ->
        if (!request.url.protocol.isSecure()) return@onRequest
        tokens.get(request.url.host)?.let { token ->
            request.headers[CF_ACCESS_CLIENT_ID] = token.clientId
            request.headers[CF_ACCESS_CLIENT_SECRET] = token.clientSecret
        }
        tokens.getPangolin(request.url.host)?.let { token ->
            request.headers[PANGOLIN_ACCESS_TOKEN_ID] = token.pangolinAccessTokenId
            request.headers[PANGOLIN_ACCESS_TOKEN] = token.pangolinAccessTokenSecret
        }
    }
}

const val CF_ACCESS_CLIENT_ID = "CF-Access-Client-Id"
const val CF_ACCESS_CLIENT_SECRET = "CF-Access-Client-Secret"
const val PANGOLIN_ACCESS_TOKEN_ID = "P-Access-Token-Id"
const val PANGOLIN_ACCESS_TOKEN = "P-Access-Token"

/** A redirect to the Cloudflare Access login page: Access stopped the request before it reached Hermes. */
fun isAccessLoginRedirect(status: Int, location: String?): Boolean {
    if (status !in 300..399 || location == null) return false
    val url = runCatching { Url(location) }.getOrNull()
    return url?.host?.lowercase()?.endsWith(".cloudflareaccess.com") == true || "/cdn-cgi/access/" in location
}

/** Cloudflare itself answering 403 with its own page (not JSON from Hermes): Access turned the request down. */
fun isCloudflareRefusal(status: Int, server: String?, isJson: Boolean): Boolean =
    status == 403 && !isJson && server.equals("cloudflare", ignoreCase = true)

/**
 * Pangolin rejecting a probe that carried a resource access token: Pangolin answers 401 or redirects (302)
 * to its login page before the request reaches Hermes.
 */
fun isPangolinRefusal(status: Int, pangolinTokenSent: Boolean): Boolean =
    pangolinTokenSent && (status == 401 || status == 302)

/**
 * Pangolin rejecting an authenticated API call that carried a resource access token: either a 302 redirect
 * to its login page or a non-JSON 401 (Hermes's own 401s are JSON).
 */
fun isPangolinApiRefusal(status: Int, isJson: Boolean, pangolinTokenSent: Boolean): Boolean =
    pangolinTokenSent && (status == 302 || (status == 401 && !isJson))
