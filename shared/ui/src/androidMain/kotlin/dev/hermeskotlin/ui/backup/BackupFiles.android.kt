package dev.hermeskotlin.ui.backup

import android.Manifest
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ContentResolver
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.core.app.NotificationManagerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import dev.hermeskotlin.core.backup.BACKUP_MAX_BYTES
import dev.hermeskotlin.ui.chat.readAtMost
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
actual fun rememberBackupFileSaver(bytes: () -> ByteArray?, onEnded: (saved: Boolean, problem: BackupFileProblem?) -> Unit): (name: String) -> Unit {
    val resolver = LocalContext.current.applicationContext.contentResolver
    val scope = rememberCoroutineScope()
    val contents by rememberUpdatedState(bytes)
    val ended by rememberUpdatedState(onEnded)
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        val data = contents()
        if (uri == null) return@rememberLauncherForActivityResult ended(false, null)
        if (data == null) {
            // The app was restarted under the picker and the backup is gone, but the picker already made the
            // document: an empty one left behind would look like a backup.
            scope.launch {
                withContext(Dispatchers.IO) { runCatching { DocumentsContract.deleteDocument(resolver, uri) } }
                ended(false, null)
            }
            return@rememberLauncherForActivityResult
        }
        scope.launch {
            val written = withContext(Dispatchers.IO) {
                runCatching { checkNotNull(resolver.openOutputStream(uri, "wt")).use { it.write(data) } }.isSuccess
                    // The picker already made the document; an empty one left behind would look like a backup.
                    .also { ok -> if (!ok) runCatching { DocumentsContract.deleteDocument(resolver, uri) } }
            }
            ended(written, BackupFileProblem.WriteFailed.takeUnless { written })
        }
    }
    return remember(launcher) {
        { name ->
            try {
                launcher.launch(name)
            } catch (_: ActivityNotFoundException) {
                ended(false, BackupFileProblem.DialogFailed)
            }
        }
    }
}

@Composable
actual fun rememberBackupFilePicker(onPicked: (ByteArray) -> Unit, onError: (BackupFileProblem) -> Unit): () -> Unit {
    val resolver = LocalContext.current.applicationContext.contentResolver
    val scope = rememberCoroutineScope()
    val picked by rememberUpdatedState(onPicked)
    val failed by rememberUpdatedState(onError)
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val read = withContext(Dispatchers.IO) { runCatching { resolver.readBackup(uri) } }
            read.onSuccess { bytes -> if (bytes != null) picked(bytes) else failed(BackupFileProblem.TooLarge) }
                .onFailure { failed(BackupFileProblem.ReadFailed) }
        }
    }
    return remember(launcher) {
        {
            try {
                // Any type: Drive doesn't always label a backup as JSON.
                launcher.launch(arrayOf("*/*"))
            } catch (_: ActivityNotFoundException) {
                failed(BackupFileProblem.DialogFailed)
            }
        }
    }
}

/** The file at [uri], or null when it's larger than a backup can be: by the size its provider says, else as it's read. */
private fun ContentResolver.readBackup(uri: Uri): ByteArray? {
    val size = query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { cursor ->
        if (cursor.moveToFirst() && !cursor.isNull(0)) cursor.getLong(0) else null
    }
    if (size != null && size > BACKUP_MAX_BYTES) return null
    return checkNotNull(openInputStream(uri)).use { it.readAtMost(BACKUP_MAX_BYTES) }
}

@Composable
actual fun rememberNotificationAccess(): NotificationAccess {
    val context = LocalContext.current
    // Bumped when the user may have changed it: back from Android's settings, or the prompt answered.
    var version by remember { mutableIntStateOf(0) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { version++ }
    val prompt = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { version++ }
    return remember(version) {
        NotificationAccess(
            allowed = NotificationManagerCompat.from(context).areNotificationsEnabled(),
            ask = {
                // Before Android 13 there's no prompt: notifications are on unless turned off in the settings.
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    runCatching { prompt.launch(Manifest.permission.POST_NOTIFICATIONS) }
                }
            },
            openSettings = {
                val intent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                if (context !is Activity) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                runCatching { context.startActivity(intent) }
            },
        )
    }
}
