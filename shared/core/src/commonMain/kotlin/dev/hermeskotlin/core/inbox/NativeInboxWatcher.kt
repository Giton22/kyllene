package dev.hermeskotlin.core.inbox

import dev.hermeskotlin.core.connection.ConnectionState
import dev.hermeskotlin.core.connection.GatewayConnection
import dev.hermeskotlin.core.gateway.GatewayRepository
import dev.hermeskotlin.core.gateway.GatewayUrl
import dev.hermeskotlin.core.settings.SettingsStore
import dev.hermeskotlin.core.storage.KeyValueStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Tells of a new gateway Inbox report: post one notification for [item], take [sessionId]'s down, or say how many more came at once. */
interface NativeInboxNotifier {
    val available: Boolean
    fun post(gateway: GatewayUrl, item: NativeInboxItem)
    fun postSummary(gateway: GatewayUrl, count: Int)
    fun cancel(gateway: GatewayUrl, sessionId: String)
    /** Takes the "more new reports" summary for [gateway] down; it has nothing left to say once all is read. */
    fun cancelSummary(gateway: GatewayUrl) {}
    /** Takes every native Inbox notification (singles and summaries, all gateways) down, e.g. when turned off. */
    fun cancelAll() {}
}

object NoNativeInboxNotifier : NativeInboxNotifier {
    override val available = false
    override fun post(gateway: GatewayUrl, item: NativeInboxItem) = Unit
    override fun postSummary(gateway: GatewayUrl, count: Int) = Unit
    override fun cancel(gateway: GatewayUrl, sessionId: String) = Unit
}

internal data class NativeSeen(val baselined: Boolean = false, val keys: LinkedHashSet<String> = linkedSetOf())

/**
 * Watches the gateway's own Inbox while this process and the gateway link are up: every new unread, finished
 * report notifies once, with no Notifications anywhere and apart from chat notifications. No gateway push is
 * invented: a look is asked for on the link coming up, on the same sessions.changed/cron.changed nudges the
 * Inbox page takes, and every [POLL_MS] as a safety net. Nothing is asked for while the setting is off.
 *
 * The first look at a gateway after the setting is turned on takes what is there as the baseline, silently.
 * Turning the setting off clears the baseline, so turning it on again starts there. What has been seen is kept
 * per gateway in [store] (not in the backed-up settings: a restored copy must not suppress a new device's reports),
 * newest last, capped at [MAX_SEEN]; a report read anywhere stops showing, so its notification is taken down.
 * A run still going is never told, and tells nothing until it finishes, when its delivery time (and so its key) is new.
 */
@OptIn(FlowPreview::class)
class NativeInboxWatcher(
    private val api: NativeInboxApi,
    private val connection: GatewayConnection,
    private val settings: SettingsStore,
    private val gateways: GatewayRepository,
    private val store: KeyValueStore,
    private val notifier: NativeInboxNotifier,
    private val scope: CoroutineScope,
    private val pollMs: Long = POLL_MS,
) {
    private val lock = Mutex()
    private var missing = false
    private var tick: Job? = null
    private var pass: Job? = null

    fun start() {
        if (!notifier.available) return
        scope.launch {
            combine(settings.settings.map { it?.notifyGatewayInbox == true }.distinctUntilChanged(), gateways.list, connection.state.map { it is ConnectionState.Connected }.distinctUntilChanged()) { on, saved, connected -> Triple(on, saved.current?.gatewayUrl, connected) }
                .collectLatest { (on, gateway, connected) ->
                    tick?.cancel(); tick = null
                    if (!on) { clearAllSeen(); notifier.cancelAll(); return@collectLatest }
                    if (!connected || gateway == null) return@collectLatest
                    missing = false
                    look(gateway)
                    tick = scope.launch { while (true) { delay(pollMs); if (settings.settings.value?.notifyGatewayInbox == true) look(gateway) } }
                }
        }
        scope.launch {
            connection.events.filter { it.type == "sessions.changed" || it.type == "cron.changed" }.debounce(1000).collect {
                val on = settings.settings.value?.notifyGatewayInbox == true
                val gateway = gateways.list.value.current?.gatewayUrl
                if (on && gateway != null && connection.state.value is ConnectionState.Connected) look(gateway)
            }
        }
    }

    private fun look(gateway: GatewayUrl) {
        if (missing) return
        pass?.cancel()
        pass = scope.launch { runPass(gateway) }
    }

    internal suspend fun runPass(gateway: GatewayUrl) {
        if (missing) return
        if (connection.state.value !is ConnectionState.Connected) return
        val inbox = runCatching { api.list() }.getOrElse { e ->
            if (e is CancellationException) throw e
            if (NativeInboxApi.unsupported(e)) missing = true
            return
        }
        lock.withLock {
            if (!connection.isConnectedTo(gateway.value)) return
            if (settings.settings.value?.notifyGatewayInbox != true) return
            val seen = readSeen(gateway)
            val fresh = inbox.items.filter { !it.running }
            if (!seen.baselined) {
                val keys = LinkedHashSet(seen.keys).apply { fresh.forEach { add(keyOf(it)) } }
                writeSeen(gateway, NativeSeen(true, trim(keys)))
                return
            }
            val newItems = fresh.filter { it.unread && keyOf(it) !in seen.keys }
            val keys = LinkedHashSet(seen.keys).apply { fresh.forEach { add(keyOf(it)) } }.let(::trim)
            writeSeen(gateway, NativeSeen(true, keys))
            newItems.take(MAX_POSTED).forEach { notifier.post(gateway, it) }
            if (newItems.size > MAX_POSTED) notifier.postSummary(gateway, newItems.size - MAX_POSTED)
            inbox.items.filter { !it.unread && !it.running }.forEach { notifier.cancel(gateway, it.sessionId) }
            if (fresh.none { it.unread }) notifier.cancelSummary(gateway)
        }
    }

    internal fun keyOf(item: NativeInboxItem): String = item.sessionId + "@" + (item.deliveredAt?.toLong()?.toString() ?: "live")

    private fun trim(keys: LinkedHashSet<String>): LinkedHashSet<String> {
        while (keys.size > MAX_SEEN) keys.remove(keys.first())
        return keys
    }

    private suspend fun readSeen(gateway: GatewayUrl): NativeSeen {
        val raw = store.get(KEY + gateway.value) ?: return NativeSeen()
        val lines = raw.split("\n")
        return NativeSeen(lines.firstOrNull() == "1", lines.drop(1).filter { it.isNotBlank() }.toCollection(LinkedHashSet()))
    }

    private suspend fun writeSeen(gateway: GatewayUrl, seen: NativeSeen) {
        val text = buildString { append(if (seen.baselined) "1" else "0"); seen.keys.forEach { append("\n").append(it) } }
        store.put(KEY + gateway.value, text)
    }

    private suspend fun clearAllSeen() = lock.withLock {
        gateways.list.value.gateways.forEach { runCatching { store.put(KEY + it.gatewayUrl.value, "0") } }
    }

    companion object {
        const val POLL_MS = 300000L
        const val MAX_POSTED = 5
        const val MAX_SEEN = 500
        const val KEY = "native-inbox-seen."
    }
}
