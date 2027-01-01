package dev.hermeskotlin.core.sessions

import dev.hermeskotlin.core.connection.ConnectionState
import dev.hermeskotlin.core.profiles.ProfilesApi
import dev.hermeskotlin.core.rpc.GatewayEvent
import dev.hermeskotlin.core.rpc.JsonRpcClient
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.produceIn
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * Chats that moved on the gateway: those of the profiles in [names], or of any profile when null. The supported
 * releases send `sessions.changed` empty; Hermes after them names the profiles (`SessionsChangedPayload`).
 */
data class ChatsChange(val names: Set<String>?) {

    /** This change and [other] as one. */
    operator fun plus(other: ChatsChange?): ChatsChange = when {
        other == null -> this
        names == null || other.names == null -> Unnamed
        else -> ChatsChange(names + other.names)
    }

    /**
     * Whether chats of [profile] may be among those that moved; null is the profile the gateway runs as, which it
     * calls [launch]. Yes when that isn't known: a home outside the profiles folder is `custom` to one call and
     * `default` to the event.
     */
    fun mayBeOf(profile: String?, launch: String?): Boolean {
        val named = names ?: return true
        val name = profile ?: launch?.takeIf { it != CUSTOM_HOME } ?: return true
        return name in named
    }

    companion object {
        val Unnamed = ChatsChange(null)
        private const val CUSTOM_HOME = "custom"

        fun of(event: GatewayEvent): ChatsChange {
            val listed = (event.payload as? JsonObject)?.get("profiles") as? JsonArray ?: return Unnamed
            val names = listed.mapNotNullTo(LinkedHashSet()) { (it as? JsonPrimitive)?.contentOrNull?.takeIf(String::isNotBlank) }
            return if (names.isEmpty()) Unnamed else ChatsChange(names)
        }
    }
}

/**
 * The name of the profile a gateway runs as (`GET /api/profiles/active`), asked for once per socket when something
 * needs it: started again, the gateway can run as another one.
 */
class LaunchProfile(private val profiles: ProfilesApi) {
    private val lock = Mutex()
    private var known: Pair<JsonRpcClient, String>? = null

    /** Null when the gateway didn't say; the next call asks again. */
    suspend fun on(socket: ConnectionState.Connected): String? = lock.withLock {
        known?.takeIf { it.first === socket.client }?.second
            ?: profiles.launchProfile(socket.gateway)?.also { known = socket.client to it }
    }
}

/**
 * The changes to read for: each once [settleMs] have passed without waiting for quiet, then, after its collector is
 * done, none until [rest] returns. A working agent reports a change every 2 s for as long as it works; this makes a
 * long run of them a steady few reads, and the last one is always passed on.
 */
fun <T> Flow<T>.paced(settleMs: Long, rest: suspend () -> Unit): Flow<T> = flow {
    coroutineScope {
        val changes = buffer(Channel.CONFLATED).produceIn(this)
        for (change in changes) {
            delay(settleMs)
            // Whatever came while it settled is covered by the same read.
            emit(changes.tryReceive().getOrNull() ?: change)
            rest()
        }
    }
}
