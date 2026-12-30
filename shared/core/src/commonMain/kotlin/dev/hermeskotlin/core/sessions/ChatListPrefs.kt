package dev.hermeskotlin.core.sessions

import dev.hermeskotlin.core.gateway.GatewayUrl
import dev.hermeskotlin.core.network.HermesJson
import dev.hermeskotlin.core.storage.KeyValueStore
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable

/**
 * The chat list's filters and order as the user left them, kept on this device for the next time the app opens.
 * [sort] and [filter] name the enum entries (null when nothing was picked yet); [byGateway] holds the source and
 * model picked on each gateway, by its saved URL, since they name that gateway's own chats and models. [allProfiles]
 * is the list of all profiles, which has an order and choices of its own.
 */
@Serializable
data class ChatListPrefs(
    val sort: String? = null,
    val filter: String? = null,
    val hideScheduled: Boolean? = null,
    val pinsFirst: Boolean? = null,
    val byGateway: Map<String, ChatListGatewayFilter> = emptyMap(),
    val allProfiles: AllProfilesPrefs = AllProfilesPrefs(),
)

/** The source and model picked on one gateway; null for either leaves it at any. */
@Serializable
data class ChatListGatewayFilter(val source: String? = null, val model: String? = null)

/**
 * The list of all profiles as the user left it. [groupBy] and [sort] name enum entries (null when nothing was picked
 * yet), and [runs] the [SessionListFilter]s of the runs it shows besides the chats. [byGateway] is by saved URL.
 */
@Serializable
data class AllProfilesPrefs(
    val groupBy: String? = null,
    val sort: String? = null,
    val runs: Set<String> = emptySet(),
    val byGateway: Map<String, AllProfilesGateway> = emptyMap(),
)

/**
 * Whether the sidebar lists all of one gateway's profiles ([on]), and the [profiles] it had when they were last read,
 * so the saved chats can show before the gateway answers, without the hidden ones. [launch] is the profile whose drafts,
 * read marks and saved copies this device keeps under no name: the gateway's launch profile, as it said when first asked.
 * It stays that one, or a gateway started again as another profile would hand that one the drafts of this. [picked] are the
 * profiles the list was narrowed to, by name; empty when it shows them all.
 */
@Serializable
data class AllProfilesGateway(
    val on: Boolean = false,
    val profiles: List<KnownProfile> = emptyList(),
    val launch: String? = null,
    val picked: Set<String> = emptySet(),
) {
    /** With one profile there is nothing to put together, nor a menu to switch it off in. */
    val showing: Boolean get() = on && profiles.size > 1

    /** What a new chat of the launch profile goes by in that list, as the others there do; null when it isn't on, or not known. */
    val launchName: String? get() = launch.takeIf { showing && profiles.any { profile -> profile.name == it } }
}

/** A profile as last read. [hidden]: the user keeps it out of sight, on the Bots tab and in Desktop too. */
@Serializable
data class KnownProfile(val name: String, val label: String = name, val hidden: Boolean = false)

/** Saves [ChatListPrefs] for the next launch; changed one after another, each over the one before. */
class ChatListPrefsStore(private val store: KeyValueStore) {

    private val mutex = Mutex()
    private val cached = MutableStateFlow<ChatListPrefs?>(null)

    /** The prefs as they are now; null until they were first read or changed. */
    val known: ChatListPrefs? get() = cached.value

    suspend fun read(): ChatListPrefs = mutex.withLock { cached.value ?: load().also { cached.value = it } }

    /** Changes the saved prefs with [change]; the change sees the ones saved before. */
    suspend fun edit(change: (ChatListPrefs) -> ChatListPrefs) = mutex.withLock {
        val before = cached.value ?: load()
        val next = change(before)
        cached.value = next
        if (next != before) store.put(KEY, HermesJson.encodeToString(ChatListPrefs.serializer(), next))
    }

    /** Drops what was read of [gateway]'s profiles, e.g. on signing out of it. The list stays on all of them if it was. */
    suspend fun forgetProfiles(gateway: GatewayUrl) = editProfiles { saved ->
        saved[gateway.value]?.let { saved + (gateway.value to AllProfilesGateway(on = it.on)) } ?: saved
    }

    /** The app moved from [from] to [to], another address of the same machine: the list there is as it was here. */
    suspend fun moveProfiles(from: GatewayUrl, to: GatewayUrl) = editProfiles { saved ->
        saved[from.value]?.let { saved + (to.value to it) } ?: (saved - to.value)
    }

    private suspend fun editProfiles(change: (Map<String, AllProfilesGateway>) -> Map<String, AllProfilesGateway>) =
        edit { it.copy(allProfiles = it.allProfiles.copy(byGateway = change(it.allProfiles.byGateway))) }

    private suspend fun load(): ChatListPrefs =
        store.get(KEY)?.let { runCatching { HermesJson.decodeFromString(ChatListPrefs.serializer(), it) }.getOrNull() } ?: ChatListPrefs()

    private companion object {
        const val KEY = "chats.list.prefs.v1"
    }
}
