package dev.hermeskotlin.ui.chat

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.koin.core.context.GlobalContext
import java.awt.Desktop
import java.io.File
import java.io.IOException
import java.nio.file.AccessDeniedException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.NotDirectoryException
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes

@Composable
internal actual fun rememberDeviceChatFiles(): suspend () -> List<DeviceChatFile> {
    val koin = GlobalContext.getOrNull()
    return remember(koin) {
        val opener = koin?.getOrNull<DesktopFileOpener>()
        suspend {
            withContext(Dispatchers.IO) {
                listDesktopChatFiles(Path.of(System.getProperty("user.home"))) { file ->
                    if (opener == null) {
                        Desktop.getDesktop().open(file)
                        true
                    } else {
                        when (opener.open(file)) {
                            FileOpenResult.Opened, FileOpenResult.Cancelled -> true
                            else -> false
                        }
                    }
                }
            }
        }
    }
}

internal fun listDesktopChatFiles(home: Path, openFile: suspend (File) -> Boolean): List<DeviceChatFile> {
    val root = accessible { home.toRealPath() } ?: return emptyList()
    return listOf("Pictures", "Downloads", "Documents").flatMap { directory ->
        val folder = root.resolve(directory).resolve(KYLLENE_MEDIA_FOLDER)
        accessible {
            if (!Files.isDirectory(folder, NOFOLLOW_LINKS) || folder.toRealPath() != folder) emptyList()
            else Files.newDirectoryStream(folder).use { entries -> entries.mapNotNull { it.deviceChatFile(openFile) } }
        }.orEmpty()
    }.sortedByDescending { it.modifiedAt }
}

private fun Path.deviceChatFile(openFile: suspend (File) -> Boolean): DeviceChatFile? {
    val attributes = regularSavedFile() ?: return null
    val name = fileName.toString()
    val mime = try {
        Files.probeContentType(this)
    } catch (_: IOException) {
        null
    } ?: mimeTypeOf(name)
    val image = mime.startsWith("image/")
    return DeviceChatFile(
        id = toString(),
        name = name,
        isImage = image,
        modifiedAt = attributes.lastModifiedTime().toMillis() / 1000.0,
        readImage = {
            withContext(Dispatchers.IO) {
                if (!image) null else runCatching {
                    val current = regularSavedFile()
                    if (current == null || current.size() > DEVICE_CHAT_IMAGE_LIMIT_BYTES) null
                    else Files.newInputStream(this@deviceChatFile, NOFOLLOW_LINKS).use {
                        it.readNBytes(DEVICE_CHAT_IMAGE_LIMIT_BYTES + 1)
                            .takeIf { bytes -> bytes.size <= DEVICE_CHAT_IMAGE_LIMIT_BYTES }
                    }
                }.getOrNull()
            }
        },
        open = {
            withContext(Dispatchers.IO) {
                try {
                    regularSavedFile() != null && openFile(toFile())
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    false
                }
            }
        },
    )
}

// Check again when used because a listed file or its parent can be replaced.
private fun Path.regularSavedFile(): BasicFileAttributes? = accessible {
    Files.readAttributes(this, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
        .takeIf { it.isRegularFile && Files.isReadable(this) && toRealPath() == this }
}

private inline fun <T> accessible(block: () -> T): T? = try {
    block()
} catch (_: NoSuchFileException) {
    null
} catch (_: NotDirectoryException) {
    null
} catch (_: AccessDeniedException) {
    null
} catch (_: SecurityException) {
    null
}
