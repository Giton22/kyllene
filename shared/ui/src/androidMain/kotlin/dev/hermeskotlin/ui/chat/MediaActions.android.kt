package dev.hermeskotlin.ui.chat

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.net.Uri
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
import java.security.MessageDigest

@Composable
actual fun rememberMediaActions(): MediaActions {
    val context = LocalContext.current
    return remember(context) { AndroidMediaActions(context) }
}

private class AndroidMediaActions(private val context: Context) : MediaActions {

    override suspend fun save(bytes: ByteArray, name: String, delivery: String?): String = withContext(Dispatchers.IO) {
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
        val folder = (if (image) Environment.DIRECTORY_PICTURES else Environment.DIRECTORY_DOWNLOADS) + "/$KYLLENE_MEDIA_FOLDER"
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
        if (!saved) return@withContext getString(Res.string.android_save_failed, name)
        if (delivery != null) SavedFiles.remember(context, delivery, uri)
        // After the file is published, and never a reason for it to fail: a blocked notification still leaves
        // the file on the phone.
        runCatching { notifySavedFile(context, uri, name, mime) }
        getString(Res.string.android_saved_to, folder)
    }

    override suspend fun onPhone(delivery: String): Boolean = SavedFiles.onPhone(context, delivery)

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

    override suspend fun open(bytes: ByteArray, name: String): String? = withContext(Dispatchers.IO) {
        // Keep existing read grants valid. Only publish complete copies, including on concurrent opens.
        val file = try {
            val digest = MessageDigest.getInstance("SHA-256").digest(bytes).toHexString()
            val dir = File(context.cacheDir, "$OPEN_DIR/$digest").apply { mkdirs() }
            val copy = File(dir, name.replace('/', '_'))
            if (!copy.isFile) {
                val pending = File.createTempFile("opening", null, context.cacheDir)
                try {
                    pending.writeBytes(bytes)
                    check(pending.renameTo(copy) || copy.isFile)
                } finally {
                    pending.delete()
                }
            }
            copy
        } catch (_: Exception) {
            return@withContext getString(Res.string.chat_file_open_failed, name)
        }
        openFile(context, file, name)
    }

    private companion object {
        const val SHARE_DIR = "shared"
        const val OPEN_DIR = "opened"
    }
}

/**
 * [file] opened by another app: a chooser over `ACTION_VIEW` with a read grant, or the words for "nothing can
 * open this" when no app takes the type (a chooser over nothing reads as a broken button). [uriFor] is the
 * FileProvider hand-off, given so a host test needs no app manifest.
 */
internal suspend fun openFile(
    context: Context,
    file: File,
    name: String,
    uriFor: (File) -> Uri = { FileProvider.getUriForFile(context, "${context.packageName}.attachments", it) },
): String? = try {
    val view = Intent(Intent.ACTION_VIEW)
        .setDataAndType(uriFor(file), mimeTypeOf(name))
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    if (view.resolveActivity(context.packageManager) == null) {
        getString(Res.string.chat_open_failed, name)
    } else {
        context.startActivity(Intent.createChooser(view, null).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        null
    }
} catch (cancelled: kotlinx.coroutines.CancellationException) {
    throw cancelled
} catch (_: Exception) {
    getString(Res.string.chat_file_open_failed, name)
}
