package dev.hermeskotlin.core.rpc

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * The `client` label sent on `client.capabilities` and `session.create` (hermes-agent's
 * `gateway/session_client.py`).
 *
 * Naming ourselves is what lets the gateway show which client owns a session and lets plugins
 * answer for that client. It is attribution only: the gateway keeps known kinds, never grants a
 * permission on the label, and a client that sends none stays a legitimate client. The version is
 * optional and supplied by the platform when it exposes one.
 */
data class ClientLabel(
    val name: String = CLIENT_NAME,
    val version: String? = null,
    val kind: String? = platformClientKind,
) {
    fun toJson(): JsonObject = buildJsonObject {
        // Hermes rejects the entire declaration, including server_requests, for a bad label.
        val label = if (NAME.matches(name) && (version == null || VERSION.matches(version)) &&
            (kind == null || kind.length in 1..32)
        ) this@ClientLabel else ClientLabel()
        put("name", label.name)
        label.version?.let { put("version", it) }
        label.kind?.let { put("kind", it) }
    }

    companion object {
        private val NAME = Regex("[a-z0-9][a-z0-9._-]{0,63}")
        private val VERSION = Regex("[!-~]{1,64}")
        const val CLIENT_NAME = "kyllene"
    }
}

/** hermes-agent's client kinds: `mobile` on Android, `desktop` for the JVM app. */
internal expect val platformClientKind: String?

/** Only unknown label fields refused before dispatch. A timeout can mean the chat already exists. */
internal fun RpcException.rejectsClientLabel(method: String): Boolean {
    if (method != "client.capabilities" && method != "session.create") return false
    return when (code) {
        4000 -> message.startsWith("invalid params for $method: client:") ||
            message.startsWith("invalid params for $method: client.kind:")
        4001 -> reason == "invalid_params" && (data?.get("fields") as? JsonArray)?.singleOrNull().let {
            it == JsonPrimitive("client") || it == JsonPrimitive("client.kind")
        }
        else -> false
    }
}
