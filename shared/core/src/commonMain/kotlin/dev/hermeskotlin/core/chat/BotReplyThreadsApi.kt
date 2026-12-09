package dev.hermeskotlin.core.chat

import dev.hermeskotlin.core.bots.Bot
import dev.hermeskotlin.core.bots.parseBotRoster
import dev.hermeskotlin.core.connection.ConnectionState
import dev.hermeskotlin.core.connection.GatewayConnection
import dev.hermeskotlin.core.gateway.GatewayUrl
import dev.hermeskotlin.core.profiles.UI_META_ATTEMPTS
import dev.hermeskotlin.core.profiles.writeUiMeta
import dev.hermeskotlin.core.rpc.JsonRpcClient
import dev.hermeskotlin.core.rpc.RpcException
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put

internal class BotReplyThreadsAtCapacity(val existing: BotReplyThreads) : IllegalStateException("The bot profile has no room for another reply thread link.")

/** Profile metadata shared by Kyllene clients, independent of the prompt sent to Hermes. */
class BotReplyThreadsApi(private val connection: GatewayConnection) {
    suspend fun read(gateway: GatewayUrl, profile: String): BotReplyThreads? =
        client(gateway).read(profile)?.threads

    suspend fun link(gateway: GatewayUrl, profile: String, root: Long, user: Long, answer: Long?): BotReplyThreads {
        val client = client(gateway)
        repeat(UI_META_ATTEMPTS) {
            val stored = client.read(profile) ?: throw RpcException(0, "This gateway can't sync message threads.")
            val updated = stored.threads.withTurn(root, user, answer)
            if (updated === stored.threads) return updated
            val metadata = updated.toMetadata()
            // Hermes uses Python's json.dumps with a space after each colon and comma. The index contains only ASCII row IDs.
            val compact = buildJsonObject { put(KEY, metadata) }.toString()
            if (compact.length + compact.count { it == ':' || it == ',' } > HERMES_UI_META_LIMIT) {
                throw BotReplyThreadsAtCapacity(stored.threads)
            }
            if (client !== client(gateway)) throw RpcException(0, "The gateway connection changed.")
            if (client.writeUiMeta(profile, KEY, metadata, stored.revision, refused = "Couldn't sync the message thread.")) {
                return updated
            }
        }
        throw RpcException(0, "The message threads changed on another device. Try syncing again.")
    }

    private suspend fun JsonRpcClient.read(profile: String): Stored? {
        val roster = parseBotRoster(request("profiles.list", buildJsonObject { put("include_sessions", false) }))
        val bot = roster.bots.firstOrNull { it.name == profile } ?: return null
        val threads = fromProfile(bot) ?: return null
        val revision = (bot.uiMetaRevisions?.get(KEY) as? JsonPrimitive)?.intOrNull ?: 0
        return Stored(threads, revision)
    }

    private fun client(gateway: GatewayUrl): JsonRpcClient =
        (connection.state.value as? ConnectionState.Connected)?.takeIf { it.gateway == gateway }?.client
            ?: throw RpcException(0, "Not connected to this gateway.")

    private data class Stored(val threads: BotReplyThreads, val revision: Int)

    companion object {
        private const val KEY = "herald-bot-reply-threads"
        private const val HERMES_UI_META_LIMIT = 65_536

        internal fun fromProfile(bot: Bot): BotReplyThreads? =
            bot.uiMetaRevisions?.let { BotReplyThreads.fromMetadata(bot.uiMeta?.get(KEY)) }
    }
}
