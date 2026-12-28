package dev.hermeskotlin.core.chat

private const val CACHE_MARKER = ".hermes"
private val IMAGE_EXTENSIONS = setOf("png", "jpg", "jpeg", "gif", "webp", "bmp", "svg", "avif")
private val ECHO_SCAFFOLD = Regex("""(?m)^(?:[ \t]*(?:>|[-*+]|\d{1,9}[.)])[ \t]*)+""")
private val WHITESPACE = Regex("""[ \t\u00A0\u3000]+""")
private val MARKDOWN_LINK = Regex("!?\\[([^]]*)]\\([^)]*\\)")
private val QUOTE_PREFIX = Regex("""^(?: {0,3}> ?)++""")
private val LIST_PREFIX = Regex("""^(?:[-*+]|\d{1,9}[.)])[ \t]+""")
private val LIST_LINE = Regex("""^(?:[-*+]|\d{1,9}[.)])(?:[ \t]+.*)?$""")
private val HEADING_LINE = Regex("""^#{1,6}(?:[ \t]+.*)?$""")
private val LINK_DEF = Regex("""^\[[^\]\n]+\]:[ \t]*\S.*$""")
private val CODE_INDENT = Regex("""^(?: {4}| {0,3}\t)""")
private val CODE_SPAN = Regex("""(`++)[^\n]*?\1""")
private val POSSIBLE_PATH = Regex("""(?<!\d)/|/(?!\d)|\\""")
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
 * Strips metadata-free generated-image cache path echoes (POSIX, Windows, or `file:///` URIs)
 * from [text] in linear time, leaving paired wrappers, code spans, adjacent non-space prose,
 * and non-image paths intact.
 */
fun stripGeneratedImageCacheEchoes(text: String): String {
    var searchFrom = text.indexOf(CACHE_MARKER)
    if (searchFrom < 0) return text
    val out = StringBuilder(text.length)
    var copied = 0
    while (searchFrom >= 0) {
        val afterMarker = searchFrom + CACHE_MARKER.length
        val hasLeadingSlash = searchFrom > copied && (text[searchFrom - 1] == '/' || text[searchFrom - 1] == '\\')
        val afterSubpath = if (hasLeadingSlash) matchCacheSubpath(text, afterMarker) else -1
        if (afterSubpath < 0) {
            searchFrom = text.indexOf(CACHE_MARKER, afterMarker)
            continue
        }
        val pathEnd = scanImageFilenameEnd(text, afterSubpath)
        if (pathEnd < 0) {
            searchFrom = text.indexOf(CACHE_MARKER, afterSubpath)
            continue
        }
        val pathStart = scanPathRootStart(text, searchFrom - 1, copied)
        val openStart = scanOpenWrapperStart(text, pathStart, copied)
        val open = text.substring(openStart, pathStart)
        var spaceStart = openStart
        while (spaceStart > copied && isHorizontalSpace(text[spaceStart - 1])) spaceStart--
        val closeEnd = scanCloseWrapperEnd(text, pathEnd, open)
        val close = text.substring(pathEnd, closeEnd)
        val dropWhole = (open.isEmpty() && close.isEmpty()) || matchingWrapper(open, close)
        val commaEnd = if (dropWhole && closeEnd < text.length && text[closeEnd] == ',') closeEnd + 1 else closeEnd

        out.append(text, copied, spaceStart)
        when {
            dropWhole -> Unit
            open.isEmpty() -> out.append(close)
            close.isEmpty() -> out.append(text, spaceStart, pathStart)
            else -> {
                out.append(text, spaceStart, pathStart)
                out.append(close)
            }
        }
        copied = commaEnd
        searchFrom = text.indexOf(CACHE_MARKER, copied)
    }
    if (copied == 0) return text
    return out.append(text, copied, text.length).toString()
}

/** True when removing media or a cache echo left only empty list or quote markers with no readable words. */
fun isBlankAfterEchoRemoval(cleaned: String): Boolean = cleaned
    .replace(ECHO_SCAFFOLD, "")
    .trim()
    .none { it.isLetterOrDigit() || it.category == CharCategory.OTHER_SYMBOL || it.isSurrogate() }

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
            val closing = if (fenceQuoteDepth == 0) raw.trim() else if (quoteDepth == fenceQuoteDepth) line else ""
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
                if (!hasProseWord(prose)) continue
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

private fun hasProseWord(prose: String): Boolean = prose.split(WHITESPACE).any { word ->
    if (!POSSIBLE_PATH.containsMatchIn(word)) {
        word.any { it.isLetterOrDigit() }
    } else {
        // Non-ASCII letters glued to an ASCII path (e.g. CJK prose without spaces) still count as prose.
        word.any { it.code > 0x7F && it.isLetterOrDigit() }
    }
}

private fun matchCacheSubpath(text: String, start: Int): Int {
    if (start + 24 > text.length) return -1
    fun slash(at: Int) = text[at] == '/' || text[at] == '\\'
    return if (
        slash(start) &&
        text.regionMatches(start + 1, "cache", 0, 5) &&
        slash(start + 6) &&
        text.regionMatches(start + 7, "generated", 0, 9) &&
        slash(start + 16) &&
        text.regionMatches(start + 17, "images", 0, 6) &&
        slash(start + 23)
    ) start + 24 else -1
}

private fun scanImageFilenameEnd(text: String, start: Int): Int {
    var end = start
    while (end < text.length && isImagePathChar(text[end])) end++
    if (end == start) return -1
    var candidate = end
    while (candidate > start) {
        if (hasImageExtension(text, start, candidate)) return candidate
        val tail = text[candidate - 1]
        if (tail == '_' || tail == '.' || tail == '!' || tail == '?' || tail == ':') {
            candidate--
        } else {
            return -1
        }
    }
    return -1
}

private fun hasImageExtension(text: String, start: Int, end: Int): Boolean {
    val dot = text.lastIndexOf('.', end - 1)
    if (dot <= start || dot >= end - 1) return false
    return text.substring(dot + 1, end).lowercase() in IMAGE_EXTENSIONS
}

private fun scanPathRootStart(text: String, slashIndex: Int, floor: Int): Int {
    var i = slashIndex
    while (i > floor && isPathRootChar(text[i - 1])) i--
    // Leave leading Markdown emphasis underscores right before a root slash for wrapper matching.
    var underscores = i
    while (underscores < slashIndex && text[underscores] == '_') underscores++
    if (underscores > i && underscores <= slashIndex && (text[underscores] == '/' || text[underscores] == '\\')) {
        i = underscores
    }
    // Windows drive letter (e.g. D:\work\... or file:///D:/work/...).
    if (i >= floor + 2 && text[i - 1] == ':' && text[i - 2].isAsciiLetter() &&
        (i == floor + 2 || !text[i - 3].isAsciiWordChar())
    ) {
        i -= 2
        if (i >= floor + 8 && text.regionMatches(i - 8, "file:///", 0, 8, ignoreCase = true)) {
            i -= 8
        }
    } else if (i >= floor + 5 && text.regionMatches(i - 5, "file:", 0, 5, ignoreCase = true) &&
        text.startsWith("//", i)
    ) {
        i -= 5
    }
    return i
}

private fun scanOpenWrapperStart(text: String, pathStart: Int, floor: Int): Int {
    if (pathStart >= floor + 2) {
        val two = text.substring(pathStart - 2, pathStart)
        if (two == "**" || two == "__") return pathStart - 2
    }
    if (pathStart > floor && text[pathStart - 1] in "([<\"'`*_") return pathStart - 1
    return pathStart
}

private fun scanCloseWrapperEnd(text: String, pathEnd: Int, open: String): Int {
    if ((open == "**" || open == "__") && text.startsWith(open, pathEnd)) return pathEnd + 2
    if (pathEnd < text.length && text[pathEnd] in ")]>\"'`*_") return pathEnd + 1
    return pathEnd
}

private fun isHorizontalSpace(c: Char): Boolean = c == ' ' || c == '\t' || c == '\u00A0' || c == '\u3000'

private fun isImagePathChar(c: Char): Boolean =
    !c.isWhitespace() && c !in "\u00A0\u3000()[]<>\"'`,;*"

private fun isPathRootChar(c: Char): Boolean =
    c.isAsciiWordChar() || c in ".~@+/\\-"

private fun Char.isAsciiLetter(): Boolean = this in 'A'..'Z' || this in 'a'..'z'

private fun Char.isAsciiWordChar(): Boolean = isAsciiLetter() || this in '0'..'9' || this == '_'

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
    "*" -> close == "*"
    "**" -> close == "**"
    "_" -> close == "_"
    "__" -> close == "__"
    else -> false
}
