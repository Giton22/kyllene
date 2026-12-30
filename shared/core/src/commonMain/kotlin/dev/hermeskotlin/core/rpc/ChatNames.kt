package dev.hermeskotlin.core.rpc

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet

/**
 * What the app calls the live chats of a gateway's session authority: each by the gateway's id for it, but for one whose
 * id another profile's chat goes by already, which gets one of the app's own, the id with the profile's name to it.
 *
 * Kept over all the sockets of a signed-in session. A chat keeps the id it had on the last one until it is attached
 * again, so on the next that must not be the other's.
 */
class ChatNames internal constructor() {
    /** By the gateway's id, the profile whose chat goes by it in the app too: the first one opened. */
    private val owners = MutableStateFlow<Map<String, String?>>(emptyMap())

    /** By the gateway's id, the profiles a chat was opened in by it, as the requests named them: null for the launch profile. */
    private val profiles = MutableStateFlow<Map<String, Set<String?>>>(emptyMap())

    /** A chat is being opened, or was, by [sessionId] in [profile]. */
    internal fun asked(sessionId: String, profile: String?) =
        profiles.update { all -> if (profile in all[sessionId].orEmpty()) all else all + (sessionId to all[sessionId].orEmpty() + profile) }

    internal fun profiles(sessionId: String): Set<String?> = profiles.value[sessionId].orEmpty()

    /** The app's id for the chat [sessionId] of [owner]: a profile by its name, or null for the launch profile's while that isn't known. */
    internal fun of(sessionId: String, owner: String?): String {
        val first = owners.updateAndGet { if (sessionId in it) it else it + (sessionId to owner) }[sessionId]
        return if (first == owner) sessionId else "$sessionId$OWNER${owner.orEmpty()}"
    }

    internal companion object {
        private const val OWNER = '\u001f'

        /** The gateway's id for the chat the app calls [id]. */
        fun gatewayId(id: String): String = id.substringBefore(OWNER)

        /** The profile [id] names; null when it is the gateway's own id. */
        fun owner(id: String): String? = id.substringAfter(OWNER, "").ifEmpty { null }
    }
}
