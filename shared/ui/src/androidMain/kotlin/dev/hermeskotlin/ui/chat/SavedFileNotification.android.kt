package dev.hermeskotlin.ui.chat

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import dev.hermeskotlin.ui.resources.Res
import dev.hermeskotlin.ui.resources.chat_saved_channel
import dev.hermeskotlin.ui.resources.chat_saved_channel_description
import dev.hermeskotlin.ui.resources.chat_saved_complete
import dev.hermeskotlin.ui.resources.chat_saved_open
import org.jetbrains.compose.resources.getString

/** A saved file's own channel, so a save can pop up without the chat's replies doing so too. */
internal const val SAVED_FILES_CHANNEL = "saved-files"

/** Says a save finished, on the URI of the copy on this phone: tapping it opens that copy, never the gateway. */
internal suspend fun notifySavedFile(context: Context, uri: Uri, name: String, mime: String) {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
        ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
    ) return
    val manager = context.getSystemService(NotificationManager::class.java) ?: return
    if (!manager.areNotificationsEnabled()) return
    if (manager.getNotificationChannel(SAVED_FILES_CHANNEL) == null) manager.createNotificationChannel(
        NotificationChannel(
            SAVED_FILES_CHANNEL,
            getString(Res.string.chat_saved_channel),
            // New alerts are opt-in. Android keeps the user's channel setting on subsequent saves.
            NotificationManager.IMPORTANCE_NONE,
        ).apply { description = getString(Res.string.chat_saved_channel_description) },
    )
    if (manager.getNotificationChannel(SAVED_FILES_CHANNEL)?.importance == NotificationManager.IMPORTANCE_NONE) return
    val open = Intent(context, OpenSavedFileActivity::class.java)
        .setDataAndType(uri, mime)
        .putExtra(Intent.EXTRA_TITLE, name)
    val tap = PendingIntent.getActivity(context, 0, open, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    val notification = NotificationCompat.Builder(context, SAVED_FILES_CHANNEL)
        .setSmallIcon(android.R.drawable.stat_sys_download_done)
        .setContentTitle(name)
        .setContentText(getString(Res.string.chat_saved_complete))
        .setContentIntent(tap)
        .addAction(android.R.drawable.ic_menu_view, getString(Res.string.chat_saved_open), tap)
        .setAutoCancel(true)
        .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
        .build()
    // Keyed by the URI, so two files that share a name stay separately tappable.
    manager.notify(uri.toString(), 0, notification)
}
