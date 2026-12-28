package dev.hermeskotlin.ui.chat

import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.provider.MediaStore.MediaColumns
import android.util.Size
import android.webkit.MimeTypeMap
import androidx.annotation.RequiresApi
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
internal actual fun rememberDeviceChatFiles(): suspend () -> List<DeviceChatFile> {
    val context = LocalContext.current
    return remember(context) {
        suspend {
            withContext(Dispatchers.IO) {
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) emptyList() else listDeviceChatFiles(context)
            }
        }
    }
}

@RequiresApi(Build.VERSION_CODES.Q)
private fun listDeviceChatFiles(context: Context): List<DeviceChatFile> {
    // These are the two MediaStore destinations used by AndroidMediaActions.save.
    val volume = MediaStore.VOLUME_EXTERNAL_PRIMARY
    val pictures = context.savedMedia(MediaStore.Images.Media.getContentUri(volume), Environment.DIRECTORY_PICTURES)
    val downloads = context.savedMedia(MediaStore.Downloads.getContentUri(volume), Environment.DIRECTORY_DOWNLOADS)
    return (pictures + downloads).sortedByDescending { it.modifiedAt }
}

@RequiresApi(Build.VERSION_CODES.Q)
private fun Context.savedMedia(collection: Uri, directory: String): List<DeviceChatFile> = try {
    val folder = "$directory/$KYLLENE_MEDIA_FOLDER"
    val projection = arrayOf(MediaColumns._ID, MediaColumns.DISPLAY_NAME, MediaColumns.MIME_TYPE, MediaColumns.DATE_MODIFIED)
    val cursor = contentResolver.query(
        collection,
        projection,
        "${MediaColumns.RELATIVE_PATH} IN (?, ?) AND ${MediaColumns.IS_PENDING} = 0",
        arrayOf("$folder/", folder),
        null,
    )
    checkNotNull(cursor).use {
        buildList {
            while (it.moveToNext()) {
                val name = it.getString(1)?.takeIf(String::isNotBlank) ?: continue
                val uri = ContentUris.withAppendedId(collection, it.getLong(0))
                val mime = it.getString(2)?.takeUnless { type -> type.isBlank() || type == "application/octet-stream" }
                    ?: MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase())
                    ?: mimeTypeOf(name)
                val modifiedAt = it.getLong(3).takeIf { seconds -> seconds > 0 }?.toDouble()
                add(deviceChatFile(uri, name, mime, modifiedAt))
            }
        }
    }
} catch (_: SecurityException) {
    emptyList()
}

@RequiresApi(Build.VERSION_CODES.Q)
private fun Context.deviceChatFile(uri: Uri, name: String, mime: String, modifiedAt: Double?): DeviceChatFile {
    val image = mime.startsWith("image/")
    return DeviceChatFile(
        id = uri.toString(),
        name = name,
        isImage = image,
        modifiedAt = modifiedAt,
        thumbnail = {
            withContext(Dispatchers.IO) {
                if (image) contentResolver.loadThumbnail(uri, Size(THUMBNAIL_EDGE, THUMBNAIL_EDGE), null).asImageBitmap() else null
            }
        },
        open = {
            withContext(Dispatchers.Main) {
                runCatching {
                    startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime)
                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
                }.isSuccess
            }
        },
    )
}
