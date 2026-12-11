package dev.hermeskotlin.core.rpc

import kotlinx.serialization.json.JsonObject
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
        put("name", name)
        version?.let { put("version", it) }
        kind?.let { put("kind", it) }
    }

    companion object {
        const val CLIENT_NAME = "kyllene"
    }
}

/** hermes-agent's client kinds: `mobile` on Android, `desktop` for the JVM app. */
internal expect val platformClientKind: String?
