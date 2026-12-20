package dev.hermeskotlin.ui.chat

import androidx.compose.runtime.Composable

internal const val KYLLENE_MEDIA_FOLDER = "Kyllene"

/** Saving and sharing a picture or file the chat shows. */
interface MediaActions {
    /** Saves to the device's shared storage; returns a sentence saying where, or what went wrong. */
    suspend fun save(bytes: ByteArray, name: String, delivery: String? = null): String

    /**
     * [save], and what came of it, so a caller doesn't read that from the sentence (which is in the user's
     * language): null when a Save dialog was cancelled and there's nothing to tell. Where saving has no dialog and
     * can't tell, the sentence counts as saved.
     */
    suspend fun saveOutcome(bytes: ByteArray, name: String): SaveOutcome? = SaveOutcome(save(bytes, name), saved = true)

    /** Whether this [delivery] was saved here before and is still on the device, so the chat can leave Save off the card. */
    suspend fun onPhone(delivery: String): Boolean = false

    /** Opens the system share sheet for the file. */
    fun share(bytes: ByteArray, name: String)

    /**
     * Hands a delivered file to another app; null when it went, or the words for why nothing could open it. On
     * the desktop, whose [share] already opens the file, this is [shareFailure].
     */
    suspend fun open(bytes: ByteArray, name: String): String? = shareFailure(bytes, name)

    /** Hands off a file and returns a localized failure, if the platform can report one. */
    suspend fun shareFailure(bytes: ByteArray, name: String): String? {
        share(bytes, name)
        return null
    }
}

/** What a save said, and whether the file was written. */
class SaveOutcome(val text: String, val saved: Boolean)

@Composable
expect fun rememberMediaActions(): MediaActions

/** A MIME type from a file name, for saving and sharing. */
internal fun mimeTypeOf(name: String): String = when (name.substringAfterLast('.', "").lowercase()) {
    "png" -> "image/png"
    "jpg", "jpeg" -> "image/jpeg"
    "gif" -> "image/gif"
    "webp" -> "image/webp"
    "bmp" -> "image/bmp"
    "heic" -> "image/heic"
    "heif" -> "image/heif"
    "avif" -> "image/avif"
    "ico" -> "image/x-icon"
    "tif", "tiff" -> "image/tiff"
    "svg" -> "image/svg+xml"
    "pdf" -> "application/pdf"
    "txt", "log", "md" -> "text/plain"
    "csv" -> "text/csv"
    "html", "htm" -> "text/html"
    "json" -> "application/json"
    "zip" -> "application/zip"
    "mp3" -> "audio/mpeg"
    "mp4" -> "video/mp4"
    // The package installer's own type: without it an .apk goes out as octet-stream, and the chooser
    // offers every app that takes bytes instead of the thing that installs them.
    "apk" -> "application/vnd.android.package-archive"
    "xlsx" -> "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
    "docx" -> "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
    else -> "application/octet-stream"
}
