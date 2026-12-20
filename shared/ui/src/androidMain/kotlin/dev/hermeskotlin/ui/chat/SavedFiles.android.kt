package dev.hermeskotlin.ui.chat

import android.content.Context
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.security.MessageDigest

/** Keep the saved URI per delivery without persisting chat paths or gateway addresses as preference keys. */
internal object SavedFiles {
    private fun prefs(context: Context) = context.getSharedPreferences("saved-deliveries", Context.MODE_PRIVATE)

    private fun key(delivery: String) =
        MessageDigest.getInstance("SHA-256").digest(delivery.encodeToByteArray()).toHexString()

    fun remember(context: Context, delivery: String, uri: Uri) {
        prefs(context).edit().putString(key(delivery), uri.toString()).apply()
    }

    suspend fun onPhone(context: Context, delivery: String): Boolean = withContext(Dispatchers.IO) {
        val uri = prefs(context).getString(key(delivery), null) ?: return@withContext false
        // A gone file throws rather than answering null, and a file the app can't read is gone for this purpose.
        runCatching { context.contentResolver.openFileDescriptor(Uri.parse(uri), "r")?.use { true } }.getOrNull() ?: false
    }
}
