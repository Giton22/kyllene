package dev.hermeskotlin.core.voice

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.addJsonObject

/** Translate Kyllene's own LiveCommands for ChatGPT sign-in. See Hermes Desktop voice-live-wire.ts. */
fun framelessEvents(command: String): List<String> {
    val event = runCatching { Json.parseToJsonElement(command).jsonObject }.getOrNull() ?: return listOf(command)
    fun field(key: String) = (event[key] as? JsonPrimitive)?.contentOrNull
    val id = field("event_id") ?: return listOf(command)
    val channel = when (val type = field("type")) {
        "session.input_audio.mute", "session.input_audio.unmute" -> return listOf(buildJsonObject {
            put("event_id", id)
            put("type", if (type == "session.input_audio.mute") "input_audio.pause" else "input_audio.resume")
        }.toString())
        "session.commentary.append" -> "speakable"
        "session.thinking.append", "session.instructions.append" -> "commentary"
        else -> return listOf(command)
    }
    val delegation = field("delegation_id")?.takeIf { it.isNotBlank() }
    val bytes = field("content").orEmpty().encodeToByteArray()
    return buildList {
        var start = 0
        while (start < bytes.size) {
            // Codex caps each context append at 500 bytes. Back up over UTF-8 continuation bytes.
            var end = minOf(start + 500, bytes.size)
            while (end < bytes.size && (bytes[end].toInt() and 0xc0) == 0x80) end--
            val piece = bytes.decodeToString(start, end)
            val index = size
            add(buildJsonObject {
                put("event_id", if (index == 0) id else "${id}_$index")
                put("type", if (delegation == null) "session.context.append" else "delegation.context.append")
                if (delegation != null) put("delegation_item_id", delegation)
                put("channel", channel)
                putJsonArray("content") {
                    addJsonObject {
                        put("type", "input_text")
                        put("text", piece)
                    }
                }
            }.toString())
            start = end
        }
    }
}
