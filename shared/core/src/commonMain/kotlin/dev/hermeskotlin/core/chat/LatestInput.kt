package dev.hermeskotlin.core.chat

import dev.hermeskotlin.core.gateway.GatewayUrl

/**
 * What the person sends from this phone and its watch, in the order it goes, for what reads the replies of the chat
 * the latest spoken request went to. Only sending counts: a draft, opening or reading a chat isn't input.
 */
interface LatestInput {
    /** A spoken request is about to go: its place among the inputs, for [voiceSent] once it has gone. */
    fun voiceInput(): Long

    /**
     * The spoken request [order] went to [chat] on [gateway] and [profile]. [watch]: it came from that watch (its node),
     * which then reads; null for the phone.
     */
    fun voiceSent(order: Long, chat: ChatSession, gateway: GatewayUrl, profile: String?, watch: String? = null)

    /**
     * Text is being sent, from the phone or the watch: nothing earlier is read on its own any more. Its place among the
     * inputs, for [textRefused].
     */
    fun textInput(): Long

    /**
     * The gateway turned down the text [order] ([textInput]): it doesn't count, and the chat it let go is armed again,
     * unless something was sent since.
     */
    fun textRefused(order: Long)

    companion object {
        /**
         * The app's own, set once where the phone app starts: told by a voice, a watch relay or a call that wasn't handed
         * one, so every spoken request sent on the phone or its watch counts. Null (desktop, tests): nothing is told.
         */
        @kotlin.concurrent.Volatile
        var app: LatestInput? = null
    }
}
