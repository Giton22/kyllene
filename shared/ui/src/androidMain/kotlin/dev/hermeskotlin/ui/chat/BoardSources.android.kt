package dev.hermeskotlin.ui.chat

import java.net.URI
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** Only URLs declared in the original board data. The iframe can request a label, never a destination. */
internal fun boardSources(html: String): Map<String, URI> {
    val start = """<script id="hb-standalone-data" type="application/json">"""
    val at = html.indexOf(start)
    if (at < 0) return emptyMap()
    val end = html.indexOf("</script>", at + start.length)
    if (end < 0) return emptyMap()
    val board = runCatching { Json.parseToJsonElement(html.substring(at + start.length, end)) }.getOrNull()
    val sources = mutableMapOf<String, URI?>()
    fun JsonObject.string(key: String) = (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()
    fun add(item: JsonObject, key: String, limit: Int) {
        val label = item.string(key)?.take(limit)?.takeIf { it.isNotEmpty() } ?: return
        val url = item.string("url") ?: return
        val uri = url.takeIf { it.length <= 500 }?.let { runCatching { URI(it) }.getOrNull() }?.takeIf {
            it.scheme == "https" && it.userInfo == null && it.port in listOf(-1, 443) &&
                it.host?.matches(publicName) == true && !it.path.orEmpty().endsWith(".apk", ignoreCase = true)
        }
        // Two different destinations with the same caption cannot be resolved from a collapsed section.
        if (sources.size < 128 || label in sources) sources[label] = if (label in sources && sources[label] != uri) null else uri
    }
    fun visit(node: JsonElement?, depth: Int) {
        if (depth > 20) return
        when (node) {
            is JsonArray -> node.forEach { visit(it, depth + 1) }
            is JsonObject -> if (node.string("type") == "source") {
                add(node, "text", 500)
                (node["items"] as? JsonArray)?.take(32)?.forEach { if (it is JsonObject) add(it, "label", 80) }
            } else node.values.forEach { visit(it, depth + 1) }
            else -> Unit
        }
    }
    visit((board as? JsonObject)?.get("blocks"), 0)
    return sources.mapNotNull { (label, uri) -> uri?.let { label to it } }.toMap()
}

private val publicName = Regex("""(?i)(?!.*\.(?:localhost|local|internal|lan|home\.arpa)$)(?:[a-z0-9-]+\.)+[a-z]{2,63}""")
