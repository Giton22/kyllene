package dev.hermeskotlin.core.chat

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull

/** What a tool call was given and what it gave back, readable on a phone. */
internal object ToolDetails {

    private val pretty = Json { prettyPrint = true }

    /** The call's arguments: a lone text argument (a command, a query, a path) as itself, else indented JSON. */
    fun input(args: JsonElement?, argsText: String? = null): String? {
        argsText?.trim()?.takeIf { it.isNotEmpty() }?.let { return clip(it) }
        val obj = args as? JsonObject ?: return (args as? JsonPrimitive)?.contentOrNull?.let { fromJsonText(it) { parsed -> input(parsed) } }?.let(::clip)
        if (obj.isEmpty()) return null
        val single = obj.values.singleOrNull() as? JsonPrimitive
        if (single != null && single.isString) return clip(single.content)
        return clip(pretty.encodeToString(JsonElement.serializer(), obj))
    }

    /**
     * The whole result: the terminal's output or a result's main text when there is one, followed by what else it
     * holds, else indented JSON. A stored tool row is JSON text, so text is parsed first.
     */
    fun output(result: JsonElement?, resultText: String? = null): String? {
        resultText?.trimEnd()?.takeIf { it.isNotEmpty() }?.let { return unwrapUntrusted(it) }
        return when (result) {
            null, JsonNull -> null
            is JsonPrimitive -> result.contentOrNull?.let { fromJsonText(unwrapUntrusted(it)) { parsed -> output(parsed) } }
            is JsonObject -> MAIN_TEXT.firstOrNull { result.text(it) != null }?.let { withTheRest(result, it) }
                ?: pretty.encodeToString(JsonElement.serializer(), result)
            else -> pretty.encodeToString(JsonElement.serializer(), result)
        }
    }

    /**
     * The text under [main], then every other member by name (the errors beside an output, say), also one that says the
     * same, and a failing exit code. Text keeps its indentation.
     */
    private fun withTheRest(result: JsonObject, main: String): String {
        val failed = failed(result)
        val (blocks, lines) = result.filterNot { (key, value) -> key == main || saysStatus(key, value, failed) }.mapNotNull { (key, value) ->
            val text = if (value is JsonPrimitive) value.contentOrNull?.trimEnd() else pretty.encodeToString(JsonElement.serializer(), value)
            text?.takeIf { it.isNotEmpty() }?.let { key to it }
        }.partition { (_, text) -> '\n' in text }
        val code = (result["exit_code"] as? JsonPrimitive)?.intOrNull?.takeIf { it != 0 }
        return buildList {
            add(result.text(main).orEmpty())
            blocks.forEach { (key, text) -> add("$key:\n$text") }
            if (lines.isNotEmpty()) add(lines.joinToString("\n") { (key, text) -> "$key: $text" })
            if (code != null) add("Exit code $code")
        }.joinToString("\n\n")
    }

    /** Whether the call showing as [failed] or not says this member already; a failing exit code also ends the text. */
    private fun saysStatus(key: String, value: JsonElement, failed: Boolean): Boolean = when (key) {
        "success" -> (value as? JsonPrimitive)?.booleanOrNull == !failed
        "exit_code" -> (value as? JsonPrimitive)?.intOrNull?.let { it != 0 || !failed } == true
        else -> false
    }

    private fun JsonObject.text(key: String): String? =
        (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trimEnd()?.takeIf { it.isNotEmpty() }

    /** The beginning of a result the gateway cut. How much more there is isn't known here, so nothing is said of it. */
    fun beginning(cut: JsonElement?): String? = output(cut.unframed())

    /** A result that reports a failure: an error, `success: false` or a non-zero exit code. */
    fun failed(result: JsonElement?): Boolean {
        val obj = when (result) {
            is JsonObject -> result
            is JsonPrimitive -> result.contentOrNull?.let { runCatching { Json.parseToJsonElement(unwrapUntrusted(it)) }.getOrNull() } as? JsonObject
            else -> null
        } ?: return false
        val error = obj["error"]
        if (error != null && error != JsonNull && (error as? JsonPrimitive)?.contentOrNull?.isNotBlank() != false) return true
        if ((obj["success"] as? JsonPrimitive)?.booleanOrNull == false) return true
        return ((obj["exit_code"] as? JsonPrimitive)?.intOrNull ?: 0) != 0
    }

    /**
     * [failed] for a result the gateway cut; null when it can't be told. The gateway keeps a command's or a file read's
     * error and exit code when it cuts the text beside them. Any other result is cut mid-JSON: what stands before the
     * cut may tell, and what a tool says last is lost.
     */
    fun failedBeforeCut(cut: JsonElement?): Boolean? {
        val text = cut.unframed()
        val json = (text as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.startsWith('{') } ?: return failed(text)
        parsed(json)?.let { return failed(it) }
        val lastWhole = json.lastTopLevelComma()
        val before = if (lastWhole > 0) parsed(json.take(lastWhole) + "}") else null
        return when {
            failed(before) || CUT_ERROR.matchesAt(json, if (lastWhole > 0) lastWhole + 1 else 1) -> true
            (before?.get("success") as? JsonPrimitive)?.booleanOrNull == true -> false
            else -> null
        }
    }

    private fun parsed(json: String): JsonObject? = runCatching { Json.parseToJsonElement(json) }.getOrNull() as? JsonObject

    /** Where the last member of the JSON object before the cut ends; -1 when even the first one is cut. */
    private fun String.lastTopLevelComma(): Int {
        var depth = 0
        var quoted = false
        var last = -1
        var at = 0
        while (at < length) {
            val c = this[at]
            when {
                quoted -> if (c == '\\') at++ else if (c == '"') quoted = false
                c == '"' -> quoted = true
                c == '{' || c == '[' -> depth++
                c == '}' || c == ']' -> depth--
                c == ',' && depth == 1 -> last = at
            }
            at++
        }
        return last
    }

    /** JSON text through [format]; anything else as it is, but for the space after it. */
    private fun fromJsonText(text: String, format: (JsonElement) -> String?): String? {
        val trimmed = text.trim().takeIf { it.isNotEmpty() } ?: return null
        if (trimmed.first() == '{' || trimmed.first() == '[') {
            runCatching { Json.parseToJsonElement(trimmed) }.getOrNull()?.let { parsed ->
                if (parsed !is JsonPrimitive) return format(parsed)
            }
        }
        return text.trimEnd()
    }

    /**
     * agent/tool_dispatch_helpers.py fences what web, browser and MCP tools bring back (flagged or not)
     * with a note telling the model it's data. The note is for the model; the result is what's inside.
     */
    fun unwrapUntrusted(text: String): String = UNTRUSTED_FRAME.find(text.trim())?.groupValues?.get(1) ?: text

    /** [unwrapUntrusted] for a cut result, whose fence lost its end. */
    private fun JsonElement?.unframed(): JsonElement? {
        val text = (this as? JsonPrimitive)?.contentOrNull ?: return this
        return JsonPrimitive(UNTRUSTED_START.replaceFirst(text, ""))
    }

    private val UNTRUSTED_START = Regex("""^\s*<untrusted_tool_result source="[^"]*">\n[^\n]*\n\n""")

    /** An error that begins before the cut: some text, or an object. */
    private val CUT_ERROR = Regex("""\s*"error"\s*:\s*(?:"\s*[^"\s]|[{\[])""")

    private val UNTRUSTED_FRAME = Regex("""^<untrusted_tool_result source="[^"]*">\n[^\n]*\n\n([\s\S]*)\n</untrusted_tool_result>$""")

    /** Huge arguments would stall the list; the agent has the rest. */
    private fun clip(text: String): String =
        if (text.length <= MAX_CHARS) text else text.take(MAX_CHARS).trimEnd() + "\n… (${text.length - MAX_CHARS} more characters)"

    private val MAIN_TEXT = listOf("output", "content", "result", "text", "stdout", "message", "error")

    private const val MAX_CHARS = 8_000
}
