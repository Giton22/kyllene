package dev.hermeskotlin.ui.chat

import android.content.ContentResolver
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.MediaStore
import android.provider.OpenableColumns
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import com.composeunstyled.theme.ColorScheme
import dev.hermeskotlin.core.media.FileText
import dev.hermeskotlin.core.media.GatewayFile
import dev.hermeskotlin.core.media.GatewayFileKind
import dev.hermeskotlin.designsystem.HermesTheme
import dev.hermeskotlin.ui.resources.Res
import dev.hermeskotlin.ui.resources.chat_saved_on_this_phone
import dev.hermeskotlin.ui.resources.chat_saved_too_large
import dev.hermeskotlin.ui.resources.chat_saved_unreadable
import dev.hermeskotlin.ui.resources.chat_open_in_app
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.jetbrains.compose.resources.getString
import org.jetbrains.compose.resources.stringResource
import java.io.ByteArrayOutputStream
import java.io.FileNotFoundException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.CharBuffer

private const val TEXT_PREVIEW_BYTES = 512 * 1024
private const val BINARY_PREVIEW_BYTES = 32 * 1024 * 1024

/**
 * The copy a save left on this phone, shown in the app's own viewer: [FileViewerPage] for text and PDFs,
 * [ImageViewer] for pictures, and another app for a type there is no preview for (a zip, an APK, an Office file)
 * — the same screens the gateway's files open in, rather than a viewer of their own.
 *
 * Everything here reads the saved `content://` URI. Nothing can reach the gateway from this screen, which is the
 * point of opening a saved copy: it works in a tunnel, offline, or after the gateway has gone.
 */
class OpenSavedFileActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val uri = intent.data ?: return finish()
        enableEdgeToEdge()
        // The notice has done its job; the file is on screen.
        getSystemService(android.app.NotificationManager::class.java)?.cancel(uri.toString(), 0)
        val name = intent.getStringExtra(Intent.EXTRA_TITLE)?.takeIf { it.isNotBlank() }
            ?: uri.lastPathSegment?.substringAfterLast('/').orEmpty().ifBlank { uri.toString() }
        val file = GatewayFile("/Saved files/$name")
        if (!file.kind.previewable && file.kind != GatewayFileKind.Image) {
            openInAnotherApp(uri)
            return finish()
        }
        setContent {
            HermesTheme(if (isSystemInDarkTheme()) ColorScheme.Dark else ColorScheme.Light) {
                val context = LocalContext.current
                when (file.kind) {
                    GatewayFileKind.Image -> ImageViewer(
                        remember(uri) { ViewerImage(name, fetch = { readSavedBytes(context.contentResolver, uri) }) },
                        onDismiss = ::finish,
                    )
                    else -> FileViewerPage(
                        file = file,
                        onDismiss = ::finish,
                        load = { readSavedText(context.contentResolver, uri) },
                        download = { readSavedBytes(context.contentResolver, uri) },
                        // Never "Save" on a file that is already saved, and never a gateway path under its name.
                        subtitle = stringResource(Res.string.chat_saved_on_this_phone),
                        onOpenExternal = { openInAnotherApp(uri) },
                    )
                }
            }
        }
    }

    /** The saved copy handed to an app that reads it; the phone asks which one. */
    private fun openInAnotherApp(uri: Uri) {
        val name = intent.getStringExtra(Intent.EXTRA_TITLE).orEmpty()
        val mime = intent.type?.takeUnless { it == "application/octet-stream" } ?: mimeTypeOf(name)
        val view = Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, mime)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        try {
            startActivity(view)
        } catch (_: Exception) {
            // MediaStore's own folder is where the file went; that is a place the phone can show.
            runCatching { startActivity(Intent("android.provider.action.BROWSE").setData(
                MediaStore.Downloads.EXTERNAL_CONTENT_URI,
            )) }
        }
        finish()
    }
}

/** The saved text, or the first 512 KiB of it: previews read the phone's copy, never the gateway. */
internal suspend fun readSavedText(resolver: ContentResolver, uri: Uri): FileLoad = withContext(Dispatchers.IO) {
    val unreadable = FileLoad.Failed(getString(Res.string.chat_saved_unreadable))
    if (uri.scheme != ContentResolver.SCHEME_CONTENT) return@withContext unreadable
    try {
        val descriptor = resolver.openAssetFileDescriptor(uri, "r") ?: throw FileNotFoundException()
        descriptor.use {
            val size = descriptor.length.takeIf { it >= 0 } ?: savedFileSize(resolver, uri)
            val bytes = descriptor.createInputStream().use { it.readBounded(TEXT_PREVIEW_BYTES.toLong() + 1) }
            val truncated = bytes.size > TEXT_PREVIEW_BYTES
            val text = decodeSavedText(bytes, truncated)
            FileLoad.Ready(FileText(text.orEmpty(), size ?: bytes.size.toLong(), truncated, binary = text == null))
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        unreadable
    }
}

/** The saved bytes, for a picture, a PDF, or Share: bounded, so a huge file can't take the app's memory. */
internal suspend fun readSavedBytes(
    resolver: ContentResolver,
    uri: Uri,
    maxBytes: Int = BINARY_PREVIEW_BYTES,
): FileDownload = withContext(Dispatchers.IO) {
    val unreadable = FileDownload.Failed(getString(Res.string.chat_saved_unreadable))
    if (uri.scheme != ContentResolver.SCHEME_CONTENT || maxBytes < 0) return@withContext unreadable
    val tooLarge = FileDownload.Failed(getString(Res.string.chat_saved_too_large))
    try {
        val descriptor = resolver.openAssetFileDescriptor(uri, "r") ?: throw FileNotFoundException()
        descriptor.use {
            val size = descriptor.length.takeIf { it >= 0 } ?: savedFileSize(resolver, uri)
            if (size != null && size > maxBytes) return@withContext tooLarge
            val bytes = descriptor.createInputStream().use { it.readBounded(maxBytes.toLong() + 1) }
            if (bytes.size > maxBytes) tooLarge else FileDownload.Ready(bytes)
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        unreadable
    }
}

private fun savedFileSize(resolver: ContentResolver, uri: Uri): Long? = try {
    resolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { cursor ->
        val column = cursor.getColumnIndex(OpenableColumns.SIZE)
        if (column >= 0 && cursor.moveToFirst() && !cursor.isNull(column)) cursor.getLong(column).takeIf { it >= 0 } else null
    }
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (_: Exception) {
    null // Providers aren't required to know a file's size.
}

/** Stops at [limit], giving up the moment the screen closes instead of reading a file nobody is looking at. */
private suspend fun InputStream.readBounded(limit: Long): ByteArray {
    val output = ByteArrayOutputStream()
    val buffer = ByteArray(8192)
    var remaining = limit
    while (remaining > 0) {
        currentCoroutineContext().ensureActive()
        val count = read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
        if (count < 0) break
        if (count == 0) {
            val byte = read()
            if (byte < 0) break
            output.write(byte)
            remaining--
        } else {
            output.write(buffer, 0, count)
            remaining -= count
        }
    }
    currentCoroutineContext().ensureActive()
    return output.toByteArray()
}

/** Text or null for a binary file: a zip (also an .xlsx or .docx), an OLE document, or control bytes. */
private fun decodeSavedText(bytes: ByteArray, truncated: Boolean): String? {
    val length = minOf(bytes.size, TEXT_PREVIEW_BYTES)
    fun startsWith(vararg prefix: Int) = length >= prefix.size && prefix.indices.all { bytes[it].toInt() and 0xff == prefix[it] }
    if (startsWith(0x50, 0x4b, 3, 4) || startsWith(0x50, 0x4b, 5, 6) || startsWith(0x50, 0x4b, 7, 8) ||
        startsWith(0xd0, 0xcf, 0x11, 0xe0, 0xa1, 0xb1, 0x1a, 0xe1)
    ) return null
    val (charset, offset) = when {
        startsWith(0xef, 0xbb, 0xbf) -> Charsets.UTF_8 to 3
        startsWith(0xff, 0xfe) -> Charsets.UTF_16LE to 2
        startsWith(0xfe, 0xff) -> Charsets.UTF_16BE to 2
        else -> Charsets.UTF_8 to 0
    }
    val input = ByteBuffer.wrap(bytes, offset, length - offset)
    val output = CharBuffer.allocate(length)
    // A character cut in half by the preview's end is left out, not replaced or called binary.
    if (charset.newDecoder().decode(input, output, !truncated).isError) return null
    output.flip()
    val text = output.toString()
    return text.takeUnless { value -> value.any { it.isISOControl() && it !in "\t\r\n\u000c" } }
}
