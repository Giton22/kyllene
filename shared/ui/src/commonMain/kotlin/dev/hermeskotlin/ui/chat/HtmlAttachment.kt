package dev.hermeskotlin.ui.chat

import dev.hermeskotlin.core.chat.ReplyMedia
import dev.hermeskotlin.core.media.FileText
import dev.hermeskotlin.core.media.GatewayFile

internal const val HTML_PREVIEW_BYTES = 2L * 1024 * 1024

/** A raw delivery path is literal. Only a file URI has an authority and percent escapes. */
internal fun htmlAttachment(item: ReplyMedia): GatewayFile? {
    if (item.preview || item.isImage || !item.onGateway) return null
    val parsed = GatewayFile.fromLink(item.source) ?: return null
    val file = if (item.source.startsWith("file://")) parsed else GatewayFile(item.source)
    return file.takeIf { it.extension == "html" || it.extension == "htm" }
}

/** Never run a lossy decoding or a prefix of an oversized page. */
internal fun attachmentHtml(bytes: ByteArray): FileText? {
    if (bytes.size > HTML_PREVIEW_BYTES || 0.toByte() in bytes) return null
    val html = try {
        bytes.decodeToString(throwOnInvalidSequence = true)
    } catch (_: CharacterCodingException) {
        return null
    }
    if (html.isBlank()) return null
    return FileText(html, bytes.size.toLong(), truncated = false, binary = false, language = "html")
}
