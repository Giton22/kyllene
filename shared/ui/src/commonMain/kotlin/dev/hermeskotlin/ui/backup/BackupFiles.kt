package dev.hermeskotlin.ui.backup

import androidx.compose.runtime.Composable

/**
 * Opens the system's Save dialog for a backup, starting at the name it's called with: Android's document picker
 * (which lists Google Drive), the desktop's own dialog. [bytes] is asked for the file's contents once a place is
 * picked, so a dialog that outlives a rotation still writes the backup it was opened for. [onEnded] says whether it
 * was saved; neither saved nor a problem means the user cancelled.
 */
@Composable
expect fun rememberBackupFileSaver(bytes: () -> ByteArray?, onEnded: (saved: Boolean, problem: BackupFileProblem?) -> Unit): (name: String) -> Unit

/**
 * Opens the system's Open dialog for a backup file. A file over the size a backup can be is refused before it's
 * read into memory.
 */
@Composable
expect fun rememberBackupFilePicker(onPicked: (ByteArray) -> Unit, onError: (BackupFileProblem) -> Unit): () -> Unit

/** Whether the app may post notifications, with the system's prompt for it and the system's page where it's set. */
class NotificationAccess(val allowed: Boolean, val ask: () -> Unit, val openSettings: () -> Unit)

/** Read again when the user comes back to the app, so a grant made in the system settings shows at once. */
@Composable
expect fun rememberNotificationAccess(): NotificationAccess
