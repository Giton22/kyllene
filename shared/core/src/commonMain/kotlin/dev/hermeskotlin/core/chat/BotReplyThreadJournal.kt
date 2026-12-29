package dev.hermeskotlin.core.chat

import dev.hermeskotlin.core.gateway.GatewayUrl
import dev.hermeskotlin.core.network.HermesJson
import dev.hermeskotlin.core.storage.KeyValueStore
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer

/** Keeps an outgoing link until the corresponding turn has been saved in the bot's profile. */
class BotReplyThreadJournal(private val store: KeyValueStore) {
    private val mutex = Mutex()

    suspend fun pending(gateway: GatewayUrl, profile: String, session: String?): Map<String, Long> =
        mutex.withLock {
            // Submission IDs are UUIDs. A session ID can itself contain a colon.
            read(key(gateway, profile)).keepRecent()
                .filterKeys { it.substringBeforeLast(':', "") == session }
                .mapKeys { it.key.substringAfterLast(':') }
        }

    suspend fun change(gateway: GatewayUrl, profile: String, session: String?, submission: String, root: Long?) {
        val key = key(gateway, profile)
        mutex.withLock {
            val before = read(key)
            val id = "$session:$submission"
            val after = (if (root == null) before - id else before + (id to root)).keepRecent()
            if (before != after) {
                if (after.isEmpty()) store.remove(key) else store.put(key, HermesJson.encodeToString(serializer, after))
            }
        }
    }

    private suspend fun read(key: String): Map<String, Long> =
        store.get(key)?.let { runCatching { HermesJson.decodeFromString(serializer, it) }.getOrNull() }.orEmpty()

    // The saved object keeps insertion order. Older unresolved sends stay in the transcript, but age out of the recovery journal.
    private fun Map<String, Long>.keepRecent(): Map<String, Long> =
        if (size <= MAX_PENDING) this else entries.drop(size - MAX_PENDING).associate { it.key to it.value }

    private fun key(gateway: GatewayUrl, profile: String) = "bot.reply-threads.v1.$gateway#$profile"
    private val serializer = MapSerializer(String.serializer(), Long.serializer())

    private companion object {
        const val MAX_PENDING = 64
    }
}
