package dev.hermeskotlin.core.wear

import dev.hermeskotlin.core.chat.ChatSession
import dev.hermeskotlin.core.gateway.GatewayUrl
import kotlinx.coroutines.flow.StateFlow

/** The watch's side of reading aloud the replies of a chat a request was spoken to on the watch ([WatchRelay]). */
interface WatchLater {
    /** The watch's chat, while one is open. */
    val session: StateFlow<ChatSession?>

    /** The watch's own ask or call is going on. */
    val busy: StateFlow<Boolean>

    /** The watch's own ask is being answered or read aloud. */
    val asking: StateFlow<Boolean>

    /**
     * Tells the watch [node] a reply that came later in its chat [chatId], while it's still [wanted]; false when it
     * couldn't be sent or wasn't wanted any more.
     */
    suspend fun tellLater(node: String, chatId: String?, text: String, gateway: GatewayUrl, profile: String?, wanted: () -> Boolean = { true }): Boolean

    /** Asks the watch [node] to open a live call in chat [chatId] ([title]) to tell such a reply; false when it didn't go. */
    suspend fun callForLater(node: String, chatId: String, title: String?, gateway: GatewayUrl, profile: String?): Boolean

    /**
     * Text was sent, or the chat stopped being read: on every watch told a reply or asked for a call so far, what came
     * later and hasn't begun to sound doesn't. From any thread; what's already sounding plays on.
     */
    fun hushLater()
}
