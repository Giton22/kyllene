package dev.hermeskotlin.core.gateway

import dev.hermeskotlin.core.network.HermesJson
import dev.hermeskotlin.core.storage.KeyValueStore
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlin.random.Random

/** A gateway the user has chosen, plus the auth provider to sign in with and the [name] they gave it. */
@Serializable
data class SavedGateway(
    val url: String,
    val provider: String = "basic",
    val name: String? = null,
    /**
     * The system-store alias of the client certificate to present to this gateway, or null for none.
     * Only the alias is kept: the key itself never leaves the system store. Missing from older stored gateways.
     */
    val clientCertAlias: String? = null,
    /**
     * An address for the gateway on its own network (a LAN or Tailnet name), opened while the device is on that
     * network; null reaches it at [url] always. Its session, chats and profiles stay those of [url]. Missing from
     * gateways stored before this existed.
     */
    val localUrl: String? = null,
    /**
     * Saved gateways with the same [group] are addresses for one machine (a Tailscale name and a LAN address, say),
     * which the app moves between when the one in use stops answering. Null for none, as in older stored gateways.
     */
    val group: String? = null,
) {
    val gatewayUrl: GatewayUrl get() = GatewayUrl.parse(url)

    /** [localUrl] when it parses, so a typo in the setting reaches the public address rather than failing. */
    val localGatewayUrl: GatewayUrl? get() = localUrl?.let(GatewayUrl::parseOrNull)

    /** What lists show: the given name, else the address without its scheme. */
    val label: String get() = name?.trim()?.takeIf { it.isNotEmpty() } ?: url.substringAfter("://")
}

/**
 * The gateways the user signed in to. [currentUrl] is the one in use and opens on launch; [primaryUrl] is
 * listed first and takes over when the current one is removed.
 */
@Serializable
data class GatewayList(
    val gateways: List<SavedGateway> = emptyList(),
    val currentUrl: String? = null,
    val primaryUrl: String? = null,
) {
    val current: SavedGateway? get() = find(currentUrl)

    val primary: SavedGateway? get() = find(primaryUrl) ?: gateways.firstOrNull()

    /** The primary first, then the rest in the order they were added. */
    val ordered: List<SavedGateway> get() = primary?.let { p -> listOf(p) + gateways.filter { it.url != p.url } }.orEmpty()

    fun find(url: String?): SavedGateway? = url?.let { u -> gateways.find { it.url == u } }

    /** The other gateways saved as the same machine as [url], in [ordered] order; none when it's in no group. */
    fun sameMachine(url: String): List<SavedGateway> {
        val group = find(url)?.group ?: return emptyList()
        return ordered.filter { it.group == group && it.url != url }
    }
}

/** Remembers the saved gateways and which one is in use. */
class GatewayRepository(private val store: KeyValueStore) {

    private val _list = MutableStateFlow(GatewayList())

    /** Empty until the first read or change. */
    val list: StateFlow<GatewayList> = _list.asStateFlow()

    private val mutex = Mutex()
    private var loaded = false

    suspend fun all(): GatewayList = mutex.withLock { load() }

    suspend fun current(): SavedGateway? = all().current

    /**
     * Adds [gateway] (or updates the saved one with its address) and makes it current; the first one saved is
     * primary. A saved gateway keeps its name, client certificate and machine: only [rename] changes the name, only
     * [setClientCert] the certificate and only [setGroup] the machine, so a copy taken earlier can't undo any of them.
     */
    suspend fun save(gateway: SavedGateway): SavedGateway = edit { list ->
        val existing = list.find(gateway.url)
        val kept = existing?.let {
            gateway.copy(
                name = it.name,
                clientCertAlias = gateway.clientCertAlias ?: it.clientCertAlias,
                localUrl = gateway.localUrl ?: it.localUrl,
                group = it.group,
            )
        } ?: gateway
        list.copy(
            gateways = if (existing == null) list.gateways + kept else list.gateways.map { if (it.url == kept.url) kept else it },
            currentUrl = kept.url,
            primaryUrl = list.primaryUrl ?: kept.url,
        )
    }.find(gateway.url)!!

    suspend fun select(url: String) {
        edit { list -> if (list.find(url) == null) list else list.copy(currentUrl = url) }
    }

    suspend fun setPrimary(url: String) {
        edit { list -> if (list.find(url) == null) list else list.copy(primaryUrl = url) }
    }

    /** A blank [name] goes back to showing the address. */
    suspend fun rename(url: String, name: String?) {
        val trimmed = name?.trim()?.takeIf { it.isNotEmpty() }
        edit { list -> list.copy(gateways = list.gateways.map { if (it.url == url) it.copy(name = trimmed) else it }) }
    }

    /** Picks the client certificate to present to [url]; a null [alias] goes back to presenting none. */
    suspend fun setClientCert(url: String, alias: String?) {
        edit { list -> list.copy(gateways = list.gateways.map { if (it.url == url) it.copy(clientCertAlias = alias) else it }) }
    }

    /** Picks the address [url] is reached at on its own network; blank (or the public address) goes back to none. */
    suspend fun setLocalUrl(url: String, localUrl: String?) {
        val trimmed = localUrl?.trim()?.takeIf { it.isNotEmpty() }
        edit { list ->
            val gateway = list.find(url) ?: return@edit list
            val value = trimmed?.takeIf { GatewayUrl.parseOrNull(it) != null && it != gateway.url }
            list.copy(gateways = list.gateways.map { if (it.url == url) it.copy(localUrl = value) else it })
        }
    }

    /**
     * Saves [url] as the same machine as [withUrl]: it joins [withUrl]'s group, or [withUrl] joins its, or both get a
     * new one. A null [withUrl] takes [url] out of its group.
     */
    suspend fun setGroup(url: String, withUrl: String?) {
        edit { list ->
            val gateway = list.find(url)
            val other = list.find(withUrl)
            if (gateway == null || withUrl == url || withUrl != null && other == null) return@edit list
            val group = other?.let { it.group ?: gateway.group ?: newGroup(list) }
            list.copy(
                gateways = list.gateways.map {
                    when (it.url) {
                        url -> it.copy(group = group)
                        withUrl -> it.copy(group = group)
                        else -> it
                    }
                },
            )
        }
    }

    /** Forgets [url]. Removing the current gateway leaves none current; removing the primary hands it to the next one. */
    suspend fun remove(url: String) {
        edit { list ->
            val rest = list.gateways.filter { it.url != url }
            GatewayList(
                gateways = rest,
                currentUrl = list.currentUrl?.takeIf { it != url },
                primaryUrl = list.primaryUrl?.takeIf { it != url } ?: rest.firstOrNull()?.url,
            )
        }
    }

    /**
     * Adds the [gateways] that aren't saved yet, by address, as a restored backup does. One already here stays as it
     * is, name and certificate too, and the one in use doesn't change: the new ones wait to be signed in to.
     * [primaryUrl] becomes primary only when there was none. Returns the ones added.
     */
    suspend fun merge(gateways: List<SavedGateway>, primaryUrl: String?): List<SavedGateway> {
        var added = emptyList<SavedGateway>()
        edit { list ->
            added = gateways.distinctBy { it.url }.filter { list.find(it.url) == null }
            val all = list.gateways + added
            val primary = if (list.primary != null) list.primaryUrl else primaryUrl?.takeIf { url -> all.any { it.url == url } } ?: all.firstOrNull()?.url
            list.copy(gateways = all, primaryUrl = primary)
        }
        return added
    }

    private suspend fun edit(transform: (GatewayList) -> GatewayList): GatewayList = mutex.withLock {
        val next = transform(load()).withoutLoneGroups()
        store.put(KEY, HermesJson.encodeToString(GatewayList.serializer(), next))
        _list.value = next
        next
    }

    private suspend fun load(): GatewayList {
        if (loaded) return _list.value
        val list = store.get(KEY)?.let { runCatching { HermesJson.decodeFromString(GatewayList.serializer(), it) }.getOrNull() }
            ?: migrate()
        loaded = true
        _list.value = list
        return list
    }

    /** Builds were storing one gateway; it becomes the first saved one. */
    private suspend fun migrate(): GatewayList {
        val single = store.get(LEGACY_KEY)?.let { runCatching { HermesJson.decodeFromString(SavedGateway.serializer(), it) }.getOrNull() }
            ?: return GatewayList()
        val list = GatewayList(listOf(single), currentUrl = single.url, primaryUrl = single.url)
        store.put(KEY, HermesJson.encodeToString(GatewayList.serializer(), list))
        store.remove(LEGACY_KEY)
        return list
    }

    private fun newGroup(list: GatewayList): String =
        generateSequence { Random.nextLong().toULong().toString(16) }.first { id -> list.gateways.none { it.group == id } }

    /** A group left with one gateway (its partner removed or moved) is no group: the survivor has nowhere to move. */
    private fun GatewayList.withoutLoneGroups(): GatewayList {
        val sizes = gateways.groupingBy { it.group }.eachCount()
        if (sizes.none { (group, size) -> group != null && size < 2 }) return this
        return copy(gateways = gateways.map { if (it.group != null && (sizes[it.group] ?: 0) < 2) it.copy(group = null) else it })
    }

    private companion object {
        const val KEY = "gateways.v1"
        const val LEGACY_KEY = "gateway.current.v1"
    }
}
