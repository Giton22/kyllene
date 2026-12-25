package dev.hermeskotlin.core.chat

import dev.hermeskotlin.core.connection.ConnectionState
import dev.hermeskotlin.core.media.GatewayFileKind
import dev.hermeskotlin.core.rpc.JsonRpcClient
import dev.hermeskotlin.core.rpc.RpcException
import dev.hermeskotlin.core.rpc.RpcTimeoutException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.flow.takeWhile
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.io.encoding.Base64

data class PluginResultRef(val tool: String, val id: String)

data class PluginResult(val owner: String, val revision: Long, val text: String, val media: List<ReplyMedia>, val final: Boolean)

private val handle = Regex("[A-Za-z0-9_-]{1,64}")
private val pluginName = Regex("[a-z0-9_-]{1,64}")
private val filename = Regex("[A-Za-z0-9][A-Za-z0-9_.-]{0,119}")

/** The longest result a handle is looked for in: docs/plugin-chat-results.md keeps such a result under 8 KiB. */
internal const val PLUGIN_RESULT_CHARS = 8192

internal fun pluginResultId(result: JsonElement?): String? {
    val obj = when (result) {
        is JsonObject -> result
        is JsonPrimitive -> {
            val text = result.content
            if (text.length > PLUGIN_RESULT_CHARS || "kyllene_result_v1" !in text) return null
            runCatching { Json.parseToJsonElement(text) }.getOrNull() as? JsonObject
        }
        else -> null
    }
    return obj.string("kyllene_result_v1")?.takeIf(handle::matches)
}

// Only inline bytes. A file name is a display/save name, never a path to fetch or a widget.
internal fun JsonObject.snapshot(owner: String, id: String): PluginResult? {
    if (string("id") != id) return null
    val revision = long("revision")?.takeIf { it > 0 } ?: return null
    val text = string("text").orEmpty().take(8192)
    var remaining = 4 * 1024 * 1024
    val media = (get("files") as? JsonArray).orEmpty().take(16).mapNotNull { element ->
        val file = element as? JsonObject ?: return@mapNotNull null
        val name = file.string("name")?.takeIf(filename::matches) ?: return@mapNotNull null
        val data = file.string("base64")?.takeIf { it.length in 1..remaining } ?: return@mapNotNull null
        if (runCatching { Base64.decode(data) }.isFailure) return@mapNotNull null
        remaining -= data.length
        val image = GatewayFileKind.of(name) == GatewayFileKind.Image
        // The native list keys by source. Retain distinct save names even when the bytes match.
        ReplyMedia("data:application/octet-stream;name=$name;base64,$data", name, image)
    }.distinctBy { it.source }
    val final = this["final"] == JsonPrimitive(true)
    if (!final && text.isBlank() && media.isEmpty()) return null
    return PluginResult(owner, revision, text, media, final)
}

private suspend fun JsonRpcClient.ownerOf(tool: String, profile: String?): String? {
    val info = request("runtime.describe") as? JsonObject
    val capabilities = info?.get("capabilities") as? JsonArray ?: return null
    if (JsonPrimitive("plugin-rpc-v1") !in capabilities) return null
    // plugins.list gives counts. plugins.manage list gives exact, unambiguous registered tool names.
    val inventory = request("plugins.manage", buildJsonObject {
        put("action", "list")
        profile?.let { put("profile", it) }
    }) as? JsonObject
    val plugins = inventory?.get("plugins") as? JsonArray ?: return null
    val row = plugins.filterIsInstance<JsonObject>().singleOrNull {
        it.string("status") == "enabled" && JsonPrimitive(tool) in (it["tools"] as? JsonArray).orEmpty()
    } ?: return null
    return row.string("name")?.takeIf { it == row.string("key") && pluginName.matches(it) }
}

private fun ChatSession.resultTarget(chat: ChatState, link: ConnectionState): Pair<JsonRpcClient, String>? {
    val client = (link as? ConnectionState.Connected)?.takeIf { it.gateway == gateway }?.client ?: return null
    if (!client.sessionAuthority || !isAttachedTo(client)) return null
    val attached = chat.attachment as? Attachment.Attached ?: return null
    val stored = chat.storedSessionId ?: return null
    val session = attached.runtimeSessionId
    if (session.isBlank() || (session != stored && attached.resumedFrom != stored)) return null
    return client to session
}

internal fun ChatSession.followPluginResult(
    tool: ToolActivity,
    connection: StateFlow<ConnectionState>,
    parsing: CoroutineDispatcher,
): Flow<PluginResult> = channelFlow {
    val (name, id) = tool.pluginResult ?: return@channelFlow
    if (!tool.completed || tool.failed || tool.earlier || tool.risk != null) return@channelFlow
    // A new attachment gets a new screen observer, never the previous client's retained result.
    val target = resultTarget(state.value, connection.value) ?: return@channelFlow
    val (client, session) = target
    fun current() = resultTarget(state.value, connection.value) == target
    combine(state, connection, ::resultTarget).distinctUntilChanged().collectLatest { active ->
        if (active != target || !current()) return@collectLatest
        var latest: PluginResult? = null
        try {
            val owner = client.ownerOf(name, profile) ?: return@collectLatest
            if (!current()) return@collectLatest
            val method = "plugin.$owner.chat_result.v1"
            val params = buildJsonObject {
                put("session_id", session)
                put("id", id)
                profile?.let { put("profile", it) }
            }
            // Subscribe before the first read. Events are hints only, including when replayed.
            channelFlow<Long> {
                // Conflation keeps the last hint. Never let a replay replace a newer pending revision.
                var newestHint = 0L
                client.events.onSubscription { send(Long.MAX_VALUE) }.collect { event ->
                    if (event.sessionId != session || event.type != method) return@collect
                    val body = event.payload as? JsonObject
                    if (body.string("id") != id) return@collect
                    val revision = body.long("revision") ?: return@collect
                    if (revision > newestHint) {
                        newestHint = revision
                        send(revision)
                    }
                }
            }.conflate().takeWhile { hint ->
                if (!current()) return@takeWhile false
                if (hint > (latest?.revision ?: 0)) {
                    // One failed read must not silence later updates. Only a new hint initiates another read.
                    val result = try {
                        val reply = client.request(method, params) as? JsonObject
                        withContext(parsing) { reply?.snapshot(owner, id) }
                    } catch (_: RpcException) {
                        null
                    } catch (_: RpcTimeoutException) {
                        null
                    }
                    if (result != null && result.revision > (latest?.revision ?: 0) && current()) {
                        latest = result
                        send(result)
                    }
                    if (latest?.final != true) delay(250)
                }
                latest?.final != true
            }.collect {}
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            // Keep the ordinary tool output and any last good snapshot. Reattach reads afresh.
        }
    }
}
