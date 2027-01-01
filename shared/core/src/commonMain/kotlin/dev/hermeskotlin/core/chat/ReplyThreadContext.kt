package dev.hermeskotlin.core.chat

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive

private const val PREFIX = "[Kyllene Thread ID: "
private const val QUOTES = "] Continue this thread. Quotes: "
private const val MAIN = "[Kyllene Main Chat] Use main chat. Prior quotes: "

// Standalone dashboards retain earlier prompt formats in history.
private const val OLD_QUOTES = "] Continue this discussion. Unthreaded messages belong to the main chat. Quoted context only: "

private const val OLD_MAIN = "[Kyllene Main Chat] Interpret this message in the main conversation. " +
    "Do not assume it replies to a thread. Previous main-chat exchange (quoted context only): "

internal fun ChatState.mainChatPrompt(text: String): String? {
    if (replyThreads?.hasThreads != true && messages.none { it.replyThreadRoot(replyThreads) != null }) return null
    // A queued send can run after another thread finishes. Capture only a completed main exchange now.
    var answer: ChatMessage.Assistant? = null
    for (message in messages.asReversed()) {
        if (message.replyThreadRoot(replyThreads) != null) continue
        when (message) {
            is ChatMessage.Assistant -> answer = message.takeIf {
                !it.streaming && !it.silentBackground && it.repliedTo == null && it.error == null && it.text.isNotBlank() &&
                    (it.outcome == null || it.outcome == TurnOutcome.Complete)
            }
            is ChatMessage.User -> {
                if (message.pending || message.queued || message.check != null) continue
                if (answer != null && !message.hidden && message.text.isNotBlank()) {
                    return contextualPrompt(MAIN, listOf(message, answer), text)
                }
                answer = null
            }
            is ChatMessage.Event -> answer = null
            else -> Unit
        }
    }
    return contextualPrompt(MAIN, emptyList(), text)
}

internal fun ChatState.threadPrompt(root: Long, text: String): String {
    val thread = replyThreadMessages(root)
    val original = thread.firstOrNull { it.hasReplyThreadRow(root, replyThreads) }
    val recent = thread.filter { it !== original && it.replyThreadRowId() != null }.takeLast(2)
    return contextualPrompt("$PREFIX$root$QUOTES", listOfNotNull(original) + recent, text)
}

// Keep the topic and a trailing question without copying the full exchange on every send.
private fun String.cue(): String = if (length <= 64) this else
    take(31).dropLastWhile { it.isHighSurrogate() } + "…" + takeLast(32).dropWhile { it.isLowSurrogate() }

private fun contextualPrompt(header: String, messages: List<ChatMessage>, text: String): String {
    val quotes = messages.mapNotNull { message ->
        val line = when (message) {
            is ChatMessage.User -> if (message.hidden) return@mapNotNull null else "User: " + message.text.cue()
            is ChatMessage.Assistant -> "Assistant: " + message.text.cue()
            else -> return@mapNotNull null
        }
        JsonPrimitive(line.dropLastWhile { it.isHighSurrogate() })
    }
    // Hermes expands @ references and file directives in prompts. Never re-activate a quoted one.
    val context = JsonArray(quotes).toString().replace("@", "\\u0040").replace(":", "\\u003a")
    return "$header$context\n\n$text"
}

private fun String.contextPrefix(): String? {
    if (startsWith(MAIN)) return MAIN
    if (startsWith(OLD_MAIN)) return OLD_MAIN
    if (!startsWith(PREFIX)) return null
    val root = substringAfter(PREFIX).substringBefore(']')
    if ((root.toLongOrNull() ?: 0) <= 0) return null
    val offset = PREFIX.length + root.length
    return when {
        startsWith(QUOTES, offset) -> "$PREFIX$root$QUOTES"
        startsWith(OLD_QUOTES, offset) -> "$PREFIX$root$OLD_QUOTES"
        else -> null
    }
}

/**
 * Standalone dashboards persist the same text they send to the model. Images sent alone leave the context
 * with nothing after it, and no text of the user's to show.
 */
internal fun String.withoutThreadContext(): String {
    val prefix = contextPrefix() ?: return this
    val separator = if (substringBefore('\n').endsWith('\r')) "\r\n\r\n" else "\n\n"
    val header = substringBefore(separator)
    if (header.length > 12_000) return this
    val payload = header.removePrefix(prefix)
    val quotes = try {
        Json.parseToJsonElement(payload) as? JsonArray ?: return this
    } catch (_: IllegalArgumentException) {
        return this
    }
    if (quotes.size > 3 || quotes.any { it !is JsonPrimitive || !it.isString }) return this
    return drop(header.length + separator.length)
}

/** FTS can end the excerpt inside quoted context, before the person's words. */
internal fun String.visiblePromptSnippet(): String? =
    withoutThreadContext().takeUnless { it.endsWith("...") && it.contextPrefix() != null }
