package dev.hermeskotlin.core.chat

private val GENERATED_IMAGE_ECHO = Regex(
    """([ \t\u00A0\u3000]*)([(\[<"'`]?)((?:file://)?(?:(?<![A-Za-z0-9_])[A-Za-z]:)?[A-Za-z0-9_.~@+/\\-]*[\\/]\.hermes[\\/]cache[\\/]generated[\\/]images[\\/][^\s\u00A0\u3000()\[\]<>"'`,;]+?\.(?:[Pp][Nn][Gg]|[Jj][Pp][Ee]?[Gg]|[Gg][Ii][Ff]|[Ww][Ee][Bb][Pp]|[Bb][Mm][Pp]|[Ss][Vv][Gg]|[Aa][Vv][Ii][Ff])(?![A-Za-z0-9_/\\-]|\.[A-Za-z0-9]))([)\]>'"`]?)(,?)""",
)
private val ECHO_SCAFFOLD = Regex("""(?m)^[ \t]*(?:>|[-*+]|\d{1,9}[.)])[ \t]*""")
private val MARKDOWN_LINK = Regex("!?\\[([^]]*)]\\([^)]*\\)")
private val QUOTE_PREFIX = Regex("""^(?: {0,3}> ?)++""")
private val LIST_PREFIX = Regex("""^(?:[-*+]|\d{1,9}[.)])[ \t]+""")
private val LIST_LINE = Regex("""^(?:[-*+]|\d{1,9}[.)])(?:[ \t]+.*)?$""")
private val HEADING_LINE = Regex("""^#{1,6}(?:[ \t]+.*)?$""")
private val LINK_DEF = Regex("""^\[[^\]\n]+\]:[ \t]*\S.*$""")
private val CODE_INDENT = Regex("""^(?: {4}| {0,3}\t)""")
private val CODE_SPAN = Regex("""(`++)[^\n]*?\1""")
private val PATH_OR_URL = Regex("""(?:[A-Za-z][A-Za-z0-9+.-]*:)?[A-Za-z0-9_.~@+-]*(?:(?<!\d)/|/(?!\d)|\\)[A-Za-z0-9_.~@+/\\?=&%#-]*""")
private val THEMATIC_BREAK = Regex("""([-*_])(?:[ \t]*\1){2,}+""")
private val SIMPLE_MARKDOWN = Regex("""(\*\*|__|~~|\*|_)(.+?)\1""")
private val SIGN_OFF = Regex("""(?i)(?:thanks|thank you|cheers|best|regards|best regards)[!.,]?|[\u2014\u2013]\s+.+|sent from .+""")
private val CLOSING_OFFER = Regex(
    """(?i)(?:please\s+)?let\s+me\s+know\s+(?:if|whether|what|how|when)\b.*""" +
        """|feel\s+free\s+to\b.*""" +
        """|(?:i['\u2019]m\s+)?happy\s+to\b.*""" +
        """|(?:would\s+you\s+like|do\s+you\s+want|want)\s+me\s+to\b.*""" +
        """|if\s+you(?:\s+would|['\u2019]d)?\s+like\b.*""" +
        """|if\s+you\s+(?:want|need)\b.*""",
)

/**
 * Strips metadata-free generated-image cache path echoes (POSIX or Windows) from [text],
 * leaving paired wrappers, code spans, adjacent non-space prose, and non-image paths intact.
 */
fun stripGeneratedImageCacheEchoes(text: String): String {
    if (".hermes" !in text) return text
    return GENERATED_IMAGE_ECHO.replace(text) { match ->
        val space = match.groupValues[1]
        val open = match.groupValues[2]
        val close = match.groupValues[4]
        val comma = match.groupValues[5]
        when {
            open.isEmpty() && close.isEmpty() -> ""
            matchingWrapper(open, close) -> ""
            open.isEmpty() -> close + comma
            close.isEmpty() -> space + open + comma
            else -> space + open + close + comma
        }
    }
}

/** True when removing a cache echo left only empty list or quote markers with no readable words. */
fun isBlankAfterEchoRemoval(cleaned: String): Boolean = cleaned
    .replace(ECHO_SCAFFOLD, "")
    .trim()
    .none { it.isLetterOrDigit() || it.category == CharCategory.OTHER_SYMBOL }

/**
 * Selects the last eligible prose paragraph of a long reply so notifications lead with the result.
 * Returns null when nothing after the opening qualifies, when a fence is unclosed, or when the
 * reply looks truncated at the end (such as a clipped push payload ending in an ellipsis).
 */
fun findReplyLead(text: String, limit: Int, format: (String) -> String = { it }): String? {
    if (text.endsWith('\u2026')) return null
    var fence: String? = null
    var fenceQuoteDepth = 0
    var inHtmlComment = false
    var atStart = false
    var result: String? = null
    for (raw in text.lineSequence()) {
        val quoteMatch = QUOTE_PREFIX.find(raw)
        val quoteDepth = quoteMatch?.value?.count { it == '>' } ?: 0
        val content = if (quoteMatch != null) raw.substring(quoteMatch.range.last + 1) else raw
        val line = content.trim()
        if (fence != null) {
            val closing = if (fenceQuoteDepth == 0) raw.trim() else if (quoteDepth >= fenceQuoteDepth) line else ""
            if (closing.startsWith(fence) && closing.all { it == closing.first() }) {
                fence = null
                fenceQuoteDepth = 0
            }
            continue
        }
        if (inHtmlComment) {
            if ("-->" in raw) inHtmlComment = false
            continue
        }
        val opened = openingFence(line)
            ?: if (!CODE_INDENT.containsMatchIn(content)) openingFence(line.replaceFirst(LIST_PREFIX, "").trimStart()) else null
        when {
            opened != null -> {
                fence = opened
                fenceQuoteDepth = quoteDepth
                atStart = true
            }
            line.isNotEmpty() && CODE_INDENT.containsMatchIn(content) -> atStart = false
            THEMATIC_BREAK.matches(line) -> break
            line.startsWith("<!--") -> {
                if ("-->" !in line) inHtmlComment = true
                atStart = false
            }
            LINK_DEF.matches(line) -> atStart = false
            line.isEmpty() -> atStart = true
            HEADING_LINE.matches(line) -> atStart = true
            line.startsWith('|') || LIST_LINE.matches(line) -> atStart = false
            atStart -> {
                atStart = false
                // Require words outside code, links, and file references. A split span has no safe first line.
                val prose = line.replace(CODE_SPAN, " ").replace(MARKDOWN_LINK, " ").trim()
                if ('`' in prose || prose.startsWith('/') || prose.startsWith('\\')) continue
                if (prose.replace(PATH_OR_URL, " ").none { it.isLetterOrDigit() }) continue
                val words = format(line.filterNot { it.isISOControl() }).replyTextOrNull() ?: continue
                val plain = stripSimpleMarkdown(words)
                if (plain.any { it.isLetterOrDigit() } && !SIGN_OFF.matches(plain) && !CLOSING_OFFER.matches(plain)) {
                    result = words.take(limit).dropLastWhile { it.isHighSurrogate() }
                }
            }
        }
    }
    return if (fence == null) result else null
}

private fun openingFence(line: String): String? {
    if (!line.startsWith("```") && !line.startsWith("~~~")) return null
    val marks = line.takeWhile { it == line.first() }
    if (marks[0] == '`' && '`' in line.substring(marks.length)) return null
    return marks
}

private fun stripSimpleMarkdown(line: String): String = line
    .replace(SIMPLE_MARKDOWN, "$2")
    .trim('*', '_', '~', ' ', '\t')

private fun matchingWrapper(open: String, close: String): Boolean = when (open) {
    "(" -> close == ")"
    "[" -> close == "]"
    "<" -> close == ">"
    "\"" -> close == "\""
    "'" -> close == "'"
    "`" -> close == "`"
    else -> false
}
