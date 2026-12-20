package dev.hermeskotlin.ui.chat

import android.content.Context
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.FileNotFoundException
import java.security.MessageDigest

/** Keep the saved URI per delivery without persisting chat paths or gateway addresses as preference keys. */
internal object SavedFiles {
    private fun prefs(context: Context) = context.getSharedPreferences("saved-deliveries", Context.MODE_PRIVATE)

    private fun key(delivery: String) =
        MessageDigest.getInstance("SHA-256").digest(delivery.encodeToByteArray()).toHexString()

    @Synchronized
    fun remember(context: Context, delivery: String, uri: Uri) {
        prefs(context).edit().putString(key(delivery), uri.toString()).apply()
    }

    suspend fun onPhone(context: Context, delivery: String): Boolean = withContext(Dispatchers.IO) {
        val prefs = prefs(context)
        val key = key(delivery)
        val uri = prefs.getString(key, null) ?: return@withContext false
        try {
            context.contentResolver.openFileDescriptor(Uri.parse(uri), "r")?.use { true } ?: false
        } catch (_: FileNotFoundException) {
            // Do not forget a newer save that completed while checking the old URI.
            synchronized(SavedFiles) {
                if (prefs.getString(key, null) == uri) prefs.edit().remove(key).apply()
            }
            false
        } catch (_: Exception) {
            false
        }
    }
}
