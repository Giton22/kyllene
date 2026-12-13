package dev.hermeskotlin.ui.chat

import android.content.Context
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Which of the chat's files are already on this phone: the URI a save produced, by name. A save returns only a
 * sentence, and a card in a later chat has no other way to know; MediaStore is asked whether the URI still
 * reads, so a copy deleted from Files gets its Save button back.
 */
internal object SavedFiles {
    private const val PREFS = "saved-files"

    /** Name → saved URI, read once per process; a save rewrites it. */
    @Volatile
    private var known: Map<String, String>? = null

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun load(context: Context): Map<String, String> = known ?: synchronized(this) {
        known ?: prefs(context).all.mapNotNull { (name, uri) -> (uri as? String)?.let { name to it } }
            .toMap()
            .also { known = it }
    }

    /** Records that [name] was written to [uri]. */
    fun remember(context: Context, name: String, uri: Uri) {
        prefs(context).edit().putString(name, uri.toString()).apply()
        known = null
    }

    /** Whether [name] was saved before and the copy is still there. */
    suspend fun onPhone(context: Context, name: String): Boolean = withContext(Dispatchers.IO) {
        val uri = load(context)[name] ?: return@withContext false
        // A gone file throws rather than answering null, and a file the app can't read is gone for this purpose.
        runCatching { context.contentResolver.openFileDescriptor(Uri.parse(uri), "r")?.use { true } }.getOrNull() ?: false
    }
}
