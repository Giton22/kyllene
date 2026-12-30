package dev.hermeskotlin.core.sessions

import dev.hermeskotlin.core.network.HermesJson
import dev.hermeskotlin.core.storage.KeyValueStore
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable

/**
 * The chat list's filters and order as the user left them, kept on this device for the next time the app opens.
 * [sort] and [filter] name the enum entries (null when nothing was picked yet); [byGateway] holds the source and
 * model picked on each gateway, by its saved URL, since they name that gateway's own chats and models.
 */
@Serializable
data class ChatListPrefs(
    val sort: String? = null,
    val filter: String? = null,
    val hideScheduled: Boolean? = null,
    val pinsFirst: Boolean? = null,
    val byGateway: Map<String, ChatListGatewayFilter> = emptyMap(),
)

/** The source and model picked on one gateway; null for either leaves it at any. */
@Serializable
data class ChatListGatewayFilter(val source: String? = null, val model: String? = null)

/** Saves [ChatListPrefs] for the next launch; changed one after another, each over the one before. */
class ChatListPrefsStore(private val store: KeyValueStore) {

    private val mutex = Mutex()
    private var cached: ChatListPrefs? = null

    suspend fun read(): ChatListPrefs = mutex.withLock { cached ?: load().also { cached = it } }

    /** Changes the saved prefs with [change]; the change sees the ones saved before. */
    suspend fun edit(change: (ChatListPrefs) -> ChatListPrefs) = mutex.withLock {
        val next = change(cached ?: load())
        cached = next
        store.put(KEY, HermesJson.encodeToString(ChatListPrefs.serializer(), next))
    }

    private suspend fun load(): ChatListPrefs =
        store.get(KEY)?.let { runCatching { HermesJson.decodeFromString(ChatListPrefs.serializer(), it) }.getOrNull() } ?: ChatListPrefs()

    private companion object {
        const val KEY = "chats.list.prefs.v1"
    }
}
