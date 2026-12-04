package dev.hermeskotlin.ui.backup

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import dev.hermeskotlin.core.backup.BACKUP_MAX_BYTES
import dev.hermeskotlin.ui.chat.fromDialog
import dev.hermeskotlin.ui.chat.openFiles
import dev.hermeskotlin.ui.chat.saveFile
import dev.hermeskotlin.ui.resources.Res
import dev.hermeskotlin.ui.resources.backup_open_dialog_title
import dev.hermeskotlin.ui.resources.backup_save_dialog_title
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.jetbrains.compose.resources.getString

@Composable
actual fun rememberBackupFileSaver(bytes: () -> ByteArray?, onEnded: (saved: Boolean, problem: BackupFileProblem?) -> Unit): (name: String) -> Unit {
    val contents = rememberUpdatedState(bytes)
    val ended = rememberUpdatedState(onEnded)
    val scope = rememberCoroutineScope()
    return remember {
        { name ->
            scope.launch {
                val title = getString(Res.string.backup_save_dialog_title)
                val file = fromDialog { saveFile(title, name) }
                    .getOrElse { return@launch ended.value(false, BackupFileProblem.DialogFailed) }
                val data = contents.value()
                if (file == null || data == null) return@launch ended.value(false, null)
                val written = withContext(Dispatchers.IO) { runCatching { file.writeBytes(data) }.isSuccess }
                ended.value(written, BackupFileProblem.WriteFailed.takeUnless { written })
            }
        }
    }
}

@Composable
actual fun rememberBackupFilePicker(onPicked: (ByteArray) -> Unit, onError: (BackupFileProblem) -> Unit): () -> Unit {
    val picked = rememberUpdatedState(onPicked)
    val failed = rememberUpdatedState(onError)
    val scope = rememberCoroutineScope()
    return remember {
        {
            scope.launch {
                val title = getString(Res.string.backup_open_dialog_title)
                val file = fromDialog { openFiles(title, multiple = false, BACKUP_EXTENSIONS) }
                    .getOrElse { return@launch failed.value(BackupFileProblem.DialogFailed) }
                    .firstOrNull() ?: return@launch
                // Its size first: a file that isn't a backup could be any size.
                val read = withContext(Dispatchers.IO) {
                    runCatching { if (file.length() > BACKUP_MAX_BYTES) null else file.readBytes() }
                }
                read.onSuccess { bytes -> if (bytes != null) picked.value(bytes) else failed.value(BackupFileProblem.TooLarge) }
                    .onFailure { failed.value(BackupFileProblem.ReadFailed) }
            }
        }
    }
}

/** A desktop has no notification permission to ask for. */
@Composable
actual fun rememberNotificationAccess(): NotificationAccess = remember { NotificationAccess(allowed = true, ask = {}, openSettings = {}) }

private val BACKUP_EXTENSIONS = setOf("json")
