package dev.hermeskotlin.core.backup

import dev.hermeskotlin.core.settings.BlobFile
import dev.hermeskotlin.core.settings.WallpaperStore
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonPrimitive
import kotlin.io.encoding.Base64

/**
 * The chat background in a backup: the image, base64. A restore's undo keeps the image it replaced in [undoFile],
 * a file of its own on the device, as it's too big for the key/value store.
 */
class WallpaperSection(private val store: WallpaperStore, private val undoFile: BlobFile) : UndoableSection {

    override val id: String = ID

    override suspend fun export(): JsonElement? = current()?.let { JsonPrimitive(Base64.encode(it)) }

    override suspend fun preview(backup: JsonElement, from: BackupHeader): SectionPreview =
        SectionPreview(changes = if (read(backup).contentEquals(current())) 0 else 1)

    override suspend fun restore(backup: JsonElement, from: BackupHeader): SectionResult {
        val image = read(backup)
        if (image.contentEquals(current())) return SectionResult(applied = 0)
        store.set(image)
        return SectionResult(applied = 1)
    }

    /** Whether there was a background; the image itself waits in [undoFile]. */
    override suspend fun snapshot(backup: JsonElement): JsonElement {
        read(backup)
        val image = current()
        if (image == null) undoFile.delete() else undoFile.write(image)
        return JsonPrimitive(image != null)
    }

    override suspend fun revert(snapshot: JsonElement) {
        val image = if (snapshot.jsonPrimitive.boolean) undoFile.read() ?: return else null
        current()
        if (image == null) store.clear() else store.set(image)
        undoFile.delete()
    }

    /** The image an earlier restore replaced isn't its undo's any more. */
    override suspend fun discardSnapshot() = undoFile.delete()

    private fun read(backup: JsonElement): ByteArray =
        Base64.decode(backup.jsonPrimitive.content).also { require(it.isNotEmpty()) { "an empty image" } }

    /** The image once the stored copy is read; null for none. */
    private suspend fun current(): ByteArray? = store.wallpaper.filterNotNull().first().image

    companion object {
        const val ID = "wallpaper"
    }
}
