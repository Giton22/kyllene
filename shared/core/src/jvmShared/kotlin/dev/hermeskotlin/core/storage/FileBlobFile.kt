package dev.hermeskotlin.core.storage

import dev.hermeskotlin.core.settings.BlobFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** A [BlobFile] in the app's private files. Writes land in a temporary file first, so a crash never leaves half an image. */
class FileBlobFile(private val file: File) : BlobFile {

    override suspend fun read(): ByteArray? = withContext(Dispatchers.IO) {
        file.takeIf { it.isFile }?.readBytes()
    }

    override suspend fun write(bytes: ByteArray): Unit = withContext(Dispatchers.IO) {
        file.parentFile?.mkdirs()
        val partial = File(file.parentFile, "${file.name}.part")
        partial.writeBytes(bytes)
        try {
            try {
                Files.move(partial.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(partial.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        } catch (e: Exception) {
            partial.delete()
            throw IllegalStateException("Couldn't save ${file.name}.", e)
        }
        Unit
    }

    override suspend fun delete() = withContext(Dispatchers.IO) {
        file.delete()
        Unit
    }
}
