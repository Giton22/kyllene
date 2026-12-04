package dev.hermeskotlin.core.backup

import dev.hermeskotlin.core.gateway.GatewayRepository
import dev.hermeskotlin.core.gateway.GatewayUrl
import dev.hermeskotlin.core.gateway.SavedGateway
import dev.hermeskotlin.core.network.HermesJson
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.jsonArray

/**
 * A saved gateway as a backup carries it: where it is, how to sign in, and the name it was given. No sign-in, no
 * `user:password@` in the address and no client certificate, which only exist on the device that made them.
 */
@Serializable
internal data class BackupGateway(
    val url: String = "",
    val provider: String = "basic",
    val name: String? = null,
    val primary: Boolean = false,
)

/**
 * The saved gateways in a backup. A restore merges by address: a gateway already here keeps its own name and
 * sign-in, new ones are added signed out, and the backup's primary becomes primary only when there was none.
 *
 * An address is written without any `user:password@`, which are credentials, and read without it too, so neither a
 * backup nor its preview ever carries one. A gateway saved here with one counts as the same gateway.
 * [holdsSignIn] says whether this device is signed in to a gateway, which an undo then leaves alone.
 */
class GatewaysSection(
    private val repository: GatewayRepository,
    private val holdsSignIn: suspend (GatewayUrl) -> Boolean,
) : UndoableSection {

    override val id: String = ID

    override suspend fun export(): JsonElement {
        val list = repository.all()
        val primary = list.primary?.url
        return HermesJson.encodeToJsonElement(
            ListSerializer(BackupGateway.serializer()),
            list.ordered.map { BackupGateway(bare(it.url), it.provider, it.name, primary = it.url == primary) }.distinctBy { it.url },
        )
    }

    override suspend fun preview(backup: JsonElement, from: BackupHeader): SectionPreview {
        val added = read(backup).new().map { it.url.substringAfter("://") }
        return SectionPreview(changes = added.size, added = added)
    }

    override suspend fun restore(backup: JsonElement, from: BackupHeader): SectionResult {
        val read = read(backup)
        // The backup's primary only counts when there's none here, and then it's one of the new ones.
        val added = repository.merge(
            read.new().map { SavedGateway(it.url, it.provider, it.name?.trim()?.takeIf(String::isNotEmpty)) },
            read.gateways.firstOrNull { it.primary }?.url,
        )
        return SectionResult(applied = added.size, skipped = read.unreadable.map { SkippedItem(ID, it, SkipReason.Unreadable) })
    }

    /** The addresses this restore is about to add, which is all there is to take back. */
    override suspend fun snapshot(backup: JsonElement): JsonElement =
        HermesJson.encodeToJsonElement(ListSerializer(String.serializer()), runCatching { read(backup).new().map { it.url } }.getOrDefault(emptyList()))

    /**
     * Forgets the gateways the restore added and that still wait to be signed in to. One that's in use or holds a
     * sign-in stays: forgetting it here would leave its sign-in and its chats behind, which only removing it in
     * Gateways clears away.
     */
    override suspend fun revert(snapshot: JsonElement) {
        val added = HermesJson.decodeFromJsonElement(ListSerializer(String.serializer()), snapshot)
        for (url in added) {
            val gateway = GatewayUrl.parseOrNull(url) ?: continue
            if (url != repository.all().currentUrl && !holdsSignIn(gateway)) repository.remove(url)
        }
    }

    private class Read(val gateways: List<BackupGateway>, val unreadable: List<String>)

    /**
     * The backup's gateways with their addresses as the app writes them, less any `user:password@`; one that isn't
     * an address is left out.
     */
    private fun read(backup: JsonElement): Read {
        val unreadable = mutableListOf<String>()
        val read = backup.jsonArray.mapNotNull { item ->
            val gateway = runCatching { HermesJson.decodeFromJsonElement(BackupGateway.serializer(), item) }.getOrNull()
            val url = gateway?.let { GatewayUrl.parseOrNull(it.url)?.withoutUserInfo()?.value }
            if (gateway == null || url == null) {
                // Named by what's left of it without the credentials: the summary shows this.
                unreadable += gateway?.url.orEmpty().replace(USER_INFO, "$1")
                null
            } else {
                gateway.copy(url = url)
            }
        }
        return Read(read.distinctBy { it.url }, unreadable)
    }

    /** The backup's gateways that aren't saved here, whether or not the saved one has a `user:password@`. */
    private suspend fun Read.new(): List<BackupGateway> {
        val here = repository.all().gateways.mapTo(HashSet()) { bare(it.url) }
        return gateways.filter { it.url !in here }
    }

    private fun bare(url: String): String = GatewayUrl.parseOrNull(url)?.withoutUserInfo()?.value ?: url

    companion object {
        const val ID = "gateways"

        /** A `user:password@` before the host of something that may not be an address at all, with its scheme kept. */
        private val USER_INFO = Regex("""^(\w[\w+.-]*://)?[^/?#]*@""")
    }
}
