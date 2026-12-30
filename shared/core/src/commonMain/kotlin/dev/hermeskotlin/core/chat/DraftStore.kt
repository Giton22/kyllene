package dev.hermeskotlin.core.chat

import dev.hermeskotlin.core.gateway.GatewayUrl
import dev.hermeskotlin.core.network.HermesJson
import dev.hermeskotlin.core.storage.KeyValueStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer

/**
 * Unsent composer text, one draft per chat on each gateway and profile (null: the launch profile), kept
 * across chat switches and app restarts. A new chat that has no stored session yet uses [NEW_CHAT].
 * Each gateway and profile is one stored map, read once and then served from memory.
 *
 * The same new chat can be open in several windows. What each of them saves stays a [Part] of its own while the app runs, so
 * that none of them changes another's words.
 */
class DraftStore(private val store: KeyValueStore) {

    /** What a composer saved. Each save is another object, so a part is known by itself and never by its words. */
    class Part(val text: String)

    /** Whose draft it is: that of [chat] (null: a new chat) in [profile] on [gateway]. */
    data class Place(val gateway: GatewayUrl, val profile: String?, val chat: String?)

    /** Drafts by scope key, then by chat; a scope is absent until it's read. */
    private val loaded = MutableStateFlow<Map<String, Map<String, List<Part>>>>(emptyMap())
    private val mutex = Mutex()

    /** The parts of the draft [at] a place. Waits for a save or a move under way, and reads them as that leaves them. */
    suspend fun read(at: Place): List<Part> = mutex.withLock { partsLocked(at) }

    suspend fun get(gateway: GatewayUrl, chat: String?, profile: String? = null): String? =
        read(Place(gateway, profile, chat)).takeIf { it.isNotEmpty() }?.let(::joined)

    /** Saves [text] as the draft of [chat] (null: a new chat); blank text removes it. */
    suspend fun set(gateway: GatewayUrl, chat: String?, text: String, profile: String? = null) =
        mutex.withLock { putLocked(Place(gateway, profile, chat), listOf(Part(text))) }

    /** Recover a refused send ahead of any draft still being saved as the user switched chats. */
    suspend fun prepend(gateway: GatewayUrl, chat: String?, text: String, profile: String?) = mutex.withLock {
        val at = Place(gateway, profile, chat)
        val later = partsLocked(at)
        putLocked(at, listOf(Part(if (later.isEmpty()) text else "$text\n")) + later)
    }

    /**
     * Saves [part], what a composer holds, at [to]. It takes the place of [own], the parts that composer last read or saved at
     * [from]: the same place, or the one its draft moves away from. Any other part there is what another window saved since, and
     * stays. With [own] null the composer hasn't read its draft yet: [part] goes after that, and all of it moves.
     */
    suspend fun edit(from: Place, own: List<Part>?, to: Place, part: Part) = mutex.withLock {
        val there = partsLocked(from)
        val (mine, others) = there.partition { own == null || it in own }
        val now = if (own == null) mine + part else listOf(part)
        if (from == to) {
            // Where the first of them was; after the rest when none is left.
            val before = if (mine.isEmpty()) others.size else there.indexOf(mine.first())
            return@withLock putLocked(to, others.take(before) + now + others.drop(before))
        }
        putLocked(to, partsLocked(to) + now)
        // Last, so that it is in both rather than in neither if the app goes in between.
        putLocked(from, others)
    }

    private suspend fun partsLocked(at: Place): List<Part> = scopeLocked(key(at.gateway, at.profile))[at.chat ?: NEW_CHAT].orEmpty()

    private suspend fun putLocked(at: Place, parts: List<Part>) {
        val key = key(at.gateway, at.profile)
        val current = scopeLocked(key)
        val id = at.chat ?: NEW_CHAT
        val kept = parts.filter { it.text.isNotBlank() }
        val next = if (kept.isEmpty()) current - id else current + (id to kept)
        if (joined(kept) != joined(current[id].orEmpty())) {
            if (next.isEmpty()) store.remove(key) else store.put(key, HermesJson.encodeToString(SERIALIZER, next.mapValues { joined(it.value) }))
        }
        loaded.update { it + (key to next) }
    }

    /** The chats on [gateway] and [profile] that have a draft, updated as drafts change. */
    fun chatsWithDrafts(gateway: GatewayUrl, profile: String? = null): Flow<Set<String>> {
        val key = key(gateway, profile)
        return loaded
            .onStart { scope(key) }
            .map { it[key]?.keys.orEmpty() - NEW_CHAT }
            .distinctUntilChanged()
    }

    private suspend fun scope(key: String): Map<String, List<Part>> = loaded.value[key] ?: mutex.withLock { scopeLocked(key) }

    private suspend fun scopeLocked(key: String): Map<String, List<Part>> {
        loaded.value[key]?.let { return it }
        val stored = store.get(key)?.let { runCatching { HermesJson.decodeFromString(SERIALIZER, it) }.getOrNull() }.orEmpty()
            .mapValues { listOf(Part(it.value)) }
        loaded.update { it + (key to stored) }
        return stored
    }

    private fun key(gateway: GatewayUrl, profile: String?) =
        "chat.drafts.v1.$gateway" + (profile?.let { "#$it" } ?: "")

    companion object {
        /** The draft of a chat that has no stored session yet. */
        const val NEW_CHAT = ""

        /** Two unsent texts as one, on lines of their own. */
        fun joined(first: String?, second: String?): String = listOfNotNull(first, second).filter { it.isNotBlank() }.joinToString("\n")

        /** The one text that [parts] are. */
        fun joined(parts: List<Part>): String = parts.joinToString("\n") { it.text }

        private val SERIALIZER = MapSerializer(String.serializer(), String.serializer())
    }
}
