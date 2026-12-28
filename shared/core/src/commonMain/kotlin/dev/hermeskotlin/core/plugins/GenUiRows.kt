package dev.hermeskotlin.core.plugins

import dev.hermeskotlin.core.gateway.GatewayUrl
import dev.hermeskotlin.core.media.webUrl
import dev.hermeskotlin.core.network.ApiResult
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

data class GenUiRow(val label: String, val url: String? = null, val prompt: String? = null, val sandbox: String? = null)

suspend fun GenUiApi.rows(url: GatewayUrl, profile: String?, board: String, page: GenUiPage.Ready): List<GenUiRow>? {
    val response = boardResource<JsonObject>(url, profile, board, "") as? ApiResult.Success ?: return null
    return genUiRows(response.value, page)
}

internal fun genUiRows(response: JsonObject, page: GenUiPage.Ready): List<GenUiRow>? {
    // The JSON endpoint can search other profiles. Only accept its stored snapshot when the
    // profile-scoped v1 page agrees. No destination or prompt comes from the renderer.
    val stored = response["stored"] ?: return null
    val prefix = """<script id="hb-standalone-data" type="application/json">"""
    val payload = page.html.substringAfter(prefix, "")
        .substringBefore("</script>", "")
    if (payload.isEmpty() || runCatching { Json.parseToJsonElement(payload) }.getOrNull() != stored) return null
    val blocks = (if (stored is JsonObject) stored["blocks"] else stored) as? JsonArray ?: return null
    if (response["blocks"] != blocks || response["version"]?.let { it != JsonPrimitive(1) } == true) return null
    val rows = mutableListOf<GenUiRow>()
    // Leave consecutive non-native blocks in their original isolated renderer.
    var start = 0
    fun sandbox(end: Int) {
        if (start == end) return
        val group = JsonArray(blocks.subList(start, end))
        val data = if (stored is JsonObject) JsonObject(stored + ("blocks" to group)) else group
        val offset = page.html.indexOf(prefix) + prefix.length
        val safe = data.toString().replace("<", "\\u003c")
        rows.add(GenUiRow("", sandbox = page.html.replaceRange(offset, offset + payload.length, safe)))
    }
    for ((index, element) in blocks.withIndex()) {
        val block = element as? JsonObject ?: continue
        val native = when (val type = block.raw("type")) {
            "heading", "text" -> listOfNotNull(block.words("text")?.let { GenUiRow(it) })
            "divider" -> listOf(GenUiRow("─"))
            "link", "button" -> listOfNotNull(block.row(type))
            "list", "actions" -> {
                val list = type == "list"
                val items = block["items"] as? JsonArray ?: block[if (list) "rows" else "buttons"] as? JsonArray ?: continue
                val entries = items.mapNotNull { item ->
                    when {
                        item is JsonObject -> item.row(type)
                        list && item is JsonPrimitive && item.isString -> GenUiRow(item.content)
                        else -> null
                    }
                }.take(if (list) 12 else 3)
                if (entries.none { it.url != null || it.prompt != null }) continue
                listOfNotNull(block.words("title")?.let { GenUiRow(it) }) + entries
            }
            else -> continue
        }
        if (native.isEmpty()) continue
        sandbox(index)
        rows.addAll(native)
        start = index + 1
    }
    if (start == 0) return null
    sandbox(blocks.size)
    // A subset starts at index zero. Only split when the page confirms there is no saved state to reassign.
    if (rows.any { it.sandbox != null }) {
        val snapshot = page.html.substringAfter("""<script id="hb-standalone-state" type="application/json">""", "")
            .substringBefore("</script>", "")
        val metadata = runCatching { Json.parseToJsonElement(snapshot) }.getOrNull() as? JsonObject
        if (metadata?.get("state") != JsonObject(emptyMap())) return null
    }
    return rows.takeIf { it.any { row -> row.url != null || row.prompt != null } }
}

private fun JsonObject.raw(name: String) = (get(name) as? JsonPrimitive)?.takeIf { it.isString }?.content

private fun JsonObject.words(vararg names: String) = names.firstNotNullOfOrNull { name ->
    raw(name)?.trim()?.takeIf { it.isNotEmpty() }
}

private fun JsonObject.row(type: String): GenUiRow? {
    val url = raw("url")?.takeIf { it.startsWith("https://") }
    val target = when (type) {
        "actions" -> null
        "link" -> url ?: raw("href")
        else -> url
    }
    val name = when (type) {
        "list" -> words("title", "name", "label", "text")
        "link" -> words("text", "label", "title") ?: target
        else -> words("label", "text")
    } ?: return null
    val label = listOfNotNull(name, words("subtitle", "description", "detail", "note"), words("value")).joinToString("\n")
    val run = when (type) {
        "link" -> null
        "list" -> words("run")
        else -> words("run", "ask", "message")
    }
    if (run != null) return GenUiRow(label, prompt = run.takeIf {
        it.length <= 300 && it.first() !in "/!" && '@' !in it && it.none { c -> c.isISOControl() || c.category == CharCategory.FORMAT }
    })
    return GenUiRow(label, url = target?.takeIf {
        it.startsWith("https://") && '\\' !in it && it.all { c -> c in '!'..'~' } && webUrl(it) != null
    })
}
