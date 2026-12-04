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
 * A saved gateway as a backup carries it: where it is, how to sign in, and the name it was given. No sign-in and no
 * client certificate, which only exist on the device that made them.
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
 */
class GatewaysSection(private val repository: GatewayRepository) : UndoableSection {

    override val id: String = ID

    override suspend fun export(): JsonElement {
        val list = repository.all()
        val primary = list.primary?.url
        return HermesJson.encodeToJsonElement(
            ListSerializer(BackupGateway.serializer()),
            list.ordered.map { BackupGateway(it.url, it.provider, it.name, primary = it.url == primary) },
        )
    }

    override suspend fun preview(backup: JsonElement): SectionPreview {
        val added = read(backup).new().map { it.url.substringAfter("://") }
        return SectionPreview(changes = added.size, added = added)
    }

    override suspend fun restore(backup: JsonElement): SectionResult {
        val read = read(backup)
        val added = repository.merge(
            read.gateways.map { SavedGateway(it.url, it.provider, it.name?.trim()?.takeIf(String::isNotEmpty)) },
            read.gateways.firstOrNull { it.primary }?.url,
        )
        return SectionResult(applied = added.size, skipped = read.unreadable.map { SkippedItem(ID, it, SkipReason.Unreadable) })
    }

    /** The addresses this restore is about to add, which is all there is to take back. */
    override suspend fun snapshot(backup: JsonElement): JsonElement =
        HermesJson.encodeToJsonElement(ListSerializer(String.serializer()), runCatching { read(backup).new().map { it.url } }.getOrDefault(emptyList()))

    /** Forgets the gateways the restore added, except the one in use: it was signed in to since. */
    override suspend fun revert(snapshot: JsonElement) {
        val added = HermesJson.decodeFromJsonElement(ListSerializer(String.serializer()), snapshot)
        val current = repository.all().currentUrl
        for (url in added) if (url != current) repository.remove(url)
    }

    private class Read(val gateways: List<BackupGateway>, val unreadable: List<String>)

    /** The backup's gateways with their addresses as the app writes them; one that isn't an address is left out. */
    private fun read(backup: JsonElement): Read {
        val unreadable = mutableListOf<String>()
        val read = backup.jsonArray.mapNotNull { item ->
            val gateway = runCatching { HermesJson.decodeFromJsonElement(BackupGateway.serializer(), item) }.getOrNull()
            val url = gateway?.let { runCatching { GatewayUrl.parse(it.url).value }.getOrNull() }
            if (gateway == null || url == null) {
                unreadable += gateway?.url.orEmpty()
                null
            } else {
                gateway.copy(url = url)
            }
        }
        return Read(read.distinctBy { it.url }, unreadable)
    }

    private suspend fun Read.new(): List<BackupGateway> {
        val here = repository.all()
        return gateways.filter { here.find(it.url) == null }
    }

    companion object {
        const val ID = "gateways"
    }
}
