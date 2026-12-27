package dev.hermeskotlin.core.chat

/** The two media slots in a reply, above and below its text. */
data class ExtractedReplyMedia(
    val text: String,
    val delivered: List<ReplyMedia>,
    val generated: List<ReplyMedia>,
)

fun ChatMessage.Assistant.replyMedia(unservable: List<GeneratedImage>): ExtractedReplyMedia {
    val images = tools.mapNotNull { it.generatedImage }.distinctBy { it.source }
    val (cleaned, delivered) = extractReplyMedia(text, images + unservable)
    return ExtractedReplyMedia(cleaned, delivered, images.map { it.asMedia() })
}

@kotlinx.serialization.Serializable
data class SharedChatMedia(val media: ReplyMedia, val timestamp: Double?)

/** The latest delivery of each source, in transcript order from newest reply to oldest. */
fun sharedChatMedia(messages: List<ChatMessage>, echoes: List<GeneratedImage> = unservableEchoes(messages)): List<SharedChatMedia> {
    return messages.asReversed().asSequence()
        .filterIsInstance<ChatMessage.Assistant>()
        .filterNot { it.streaming }
        .flatMap { reply ->
            val media = reply.replyMedia(echoes)
            (media.generated + media.delivered).map { SharedChatMedia(it, reply.timestamp) }
        }
        .distinctBy { it.media.source }
        .toList()
}
