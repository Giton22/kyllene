package dev.hermeskotlin.desktop

import dev.hermeskotlin.core.push.PushInbox
import dev.hermeskotlin.core.push.PushMessage
import dev.hermeskotlin.core.push.PushSubscription
import dev.hermeskotlin.core.storage.InMemoryKeyValueStore
import dev.hermeskotlin.core.storage.KeyValueStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json

/** Called serially by LinuxNotifications. Only a pinned Flatpak registration gets durable marks. */
internal class LinuxReplyOrder(
    private val inbox: PushInbox? = null,
    private val store: KeyValueStore? = null,
    private val now: () -> Long = { System.currentTimeMillis() / 1000 },
) {
    private val local = InMemoryKeyValueStore()

    suspend fun admit(
        gateway: String, route: String, row: Long?, source: PushSubscription?, current: () -> Boolean,
    ): String? {
        val pin = inbox?.let { withContext(Dispatchers.IO) { it.subscription(gateway) } }?.copy(sinceSeconds = null)
        if (!current() || (source != null && source.copy(sinceSeconds = null) != pin)) return null
        val storage = if (pin == null) local else checkNotNull(store)
        val key = if (pin == null) route else noticeDigest(route, pin.deviceId, pin.topic, pin.gateway.gatewayId,
            pin.gateway.encPub, pin.gateway.sigPub)
        val time = now()
        val saved = storage.get(KEY)
        val marks = saved?.let { Json.decodeFromString<Map<String, Pair<Long, Long>>>(it) }.orEmpty()
            .filterValues { time - it.second <= HORIZON }
        val previous = marks[key]?.first
        if (!current() || (previous != null && (row == null || row <= previous))) return null
        val caller = currentCoroutineContext().job
        // An owner may disappear while the encrypted file is being committed. Restore its previous
        // marks before the next queued reply can read them, so a surviving source can still notify.
        return withContext(NonCancellable) {
            if (row != null) {
                // Never evict a still-protected conversation to make room for another.
                check(row > 0 && (previous != null || marks.size < 2000))
                storage.put(KEY, Json.encodeToString(marks + (key to (row to time))))
            }
            var accepted = false
            try {
                val trusted = pin == null || withContext(Dispatchers.IO) { inbox.current(pin) }
                accepted = trusted && caller.isActive && current()
                key.takeIf { accepted }
            } finally {
                if (row != null && !accepted) {
                    if (saved == null) storage.remove(KEY) else storage.put(KEY, saved)
                }
            }
        }
    }

    private companion object {
        const val KEY = "linux.reply.order.v1"
        const val HORIZON = PushMessage.MAX_AGE_G2P_SECONDS + PushMessage.MAX_SKEW_SECONDS + 15 * 60
    }
}
