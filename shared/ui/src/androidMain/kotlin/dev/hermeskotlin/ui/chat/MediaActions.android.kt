package dev.hermeskotlin.ui.chat

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import kotlinx.coroutines.CancellationException
import java.util.UUID
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import dev.hermeskotlin.ui.resources.*
import org.jetbrains.compose.resources.getString
import java.io.File

@Composable
actual fun rememberMediaActions(): MediaActions {
    val context = LocalContext.current
    return remember(context) { AndroidMediaActions(context) }
}

private class AndroidMediaActions(private val context: Context) : MediaActions {
    override val openFile: suspend (ByteArray, String) -> String? = { bytes, name ->
        var staged: File? = null
        try {
            val uri = withContext(Dispatchers.IO) {
                val file = stageForOpen(context.cacheDir, name, bytes)
                staged = file
                FileProvider.getUriForFile(context, "${context.packageName}.attachments", file)
            }
            context.startActivity(viewFileIntent(uri, name))
            // The receiving app can read the cache file after startActivity returns.
            staged = null
            null
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            getString(Res.string.chat_file_open_failed, name)
        } finally {
            staged?.parentFile?.deleteRecursively()
        }
    }


    override suspend fun save(bytes: ByteArray, name: String): String = withContext(Dispatchers.IO) {
        // MediaStore renames a file whose extension doesn't match its type (todo.md as text/plain became
        // todo.md.txt), so take the type from Android's own table; unknown types keep the name as is.
        val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase())
            ?: "application/octet-stream"
        val image = mime.startsWith("image/")
        // Before Android 10 this needs a storage permission; sharing to Files covers those phones.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return@withContext getString(Res.string.android_save_needs_android_10)
        val collection = if (image) {
            MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        } else {
            MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        }
        val folder = (if (image) Environment.DIRECTORY_PICTURES else Environment.DIRECTORY_DOWNLOADS) + "/Kyllene"
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, folder)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val resolver = context.contentResolver
        val uri = resolver.insert(collection, values) ?: return@withContext getString(Res.string.android_save_failed, name)
        val saved = try {
            resolver.openOutputStream(uri)?.use { it.write(bytes) } ?: error("no stream")
            resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
            true
        } catch (e: Exception) {
            resolver.delete(uri, null, null)
            false
        }
        if (saved) getString(Res.string.android_saved_to, folder) else getString(Res.string.android_save_failed, name)
    }

    override fun share(bytes: ByteArray, name: String) {
        // A fresh folder per share keeps the original file name, which the receiving app shows.
        val dir = File(context.cacheDir, "$SHARE_DIR/${System.currentTimeMillis()}").apply { mkdirs() }
        val file = File(dir, name.replace('/', '_')).apply { writeBytes(bytes) }
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.attachments", file)
        val send = Intent(Intent.ACTION_SEND)
            .setType(mimeTypeOf(name))
            .putExtra(Intent.EXTRA_STREAM, uri)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        context.startActivity(Intent.createChooser(send, null).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    private companion object {
        const val SHARE_DIR = "shared"
    }
}

// Never reuse a URI that a different viewer may still have permission to read.
internal fun stageForOpen(cache: File, name: String, bytes: ByteArray): File {
    // Give the viewer time to read, then retire old opens without touching Share's folders.
    val shared = File(cache, "shared")
    val cutoff = System.currentTimeMillis() - java.util.concurrent.TimeUnit.DAYS.toMillis(1)
    shared.listFiles()?.forEach { old ->
        if (old.name.startsWith("open-") && old.isDirectory && old.lastModified() < cutoff) old.deleteRecursively()
    }
    val dir = File(shared, "open-${UUID.randomUUID()}")
    check(dir.mkdirs())
    try {
        val leaf = name.substringAfterLast('/').substringAfterLast('\\')
        require(leaf.isNotBlank() && leaf != "." && leaf != "..")
        return File(dir, leaf).apply { writeBytes(bytes) }
    } catch (e: Exception) {
        dir.deleteRecursively()
        throw e
    }
}

internal fun viewFileIntent(uri: Uri, name: String): Intent {
    val type = MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase())
        ?: mimeTypeOf(name)
    return Intent(Intent.ACTION_VIEW).setDataAndType(uri, type)
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
}
