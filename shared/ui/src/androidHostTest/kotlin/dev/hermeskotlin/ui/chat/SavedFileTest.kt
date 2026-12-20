package dev.hermeskotlin.ui.chat

import android.app.Notification
import android.app.NotificationManager
import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import androidx.test.core.app.ApplicationProvider
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.Robolectric
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * A saved file says so once, on its own URI: the notification opens that copy, and the copy's readers stop at the
 * phone instead of going back to the gateway for it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SavedFileTest {

    private val context = ApplicationProvider.getApplicationContext<android.content.Context>()
    private val manager = context.getSystemService(NotificationManager::class.java)
    private val authority = SavedCopyProvider.authority
    private val uri: Uri get() = Uri.parse("content://$authority/Downloads/Kyllene/notes.txt")

    @Before
    fun publishTheSavedCopy() {
        SavedCopyProvider.published = File(context.cacheDir, "saved/notes.txt").apply {
            parentFile?.mkdirs()
            writeText("hello from the saved copy")
        }
        Robolectric.setupContentProvider(SavedCopyProvider::class.java, authority)
        Shadows.shadowOf(context as android.app.Application)
            .grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
    }

    @Test
    fun saveAlertsStartOffUntilEnabled() {
        runBlocking { notifySavedFile(context, uri, "notes.txt", "text/plain") }
        assertEquals(NotificationManager.IMPORTANCE_NONE, manager.getNotificationChannel(SAVED_FILES_CHANNEL).importance)
        assertTrue(shadowOf(manager).allNotifications.isEmpty())
    }

    @Test
    fun deniedPermissionLeavesTheCopyReadable() {
        shadowOf(context as android.app.Application).denyPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        runBlocking { notifySavedFile(context, uri, "notes.txt", "text/plain") }
        assertTrue(shadowOf(manager).allNotifications.isEmpty())
        assertTrue(runBlocking { readSavedBytes(context.contentResolver, uri) } is FileDownload.Ready)
    }

    @Test
    fun theNoticeOpensTheCopyThatWasSaved() {
        manager.createNotificationChannel(android.app.NotificationChannel(
            SAVED_FILES_CHANNEL, "Saved files", NotificationManager.IMPORTANCE_DEFAULT,
        ))
        runBlocking { notifySavedFile(context, uri, "notes.txt", "text/plain") }

        val posted = shadowOf(manager).allNotifications.single()
        assertEquals("notes.txt", posted.extras.getCharSequence(Notification.EXTRA_TITLE).toString())
        val action = posted.actions.single()
        assertEquals("Open", action.title.toString())
        val opened = shadowOf(action.actionIntent).savedIntent
        assertNotNull(opened)
        assertEquals(OpenSavedFileActivity::class.java.name, opened.component?.className)
        assertEquals(uri, opened.data)
        assertEquals("text/plain", opened.type)
    }

    @Test
    fun withNotificationsOffTheSaveStillHappens() {
        shadowOf(manager).setNotificationsEnabled(false)

        runBlocking { notifySavedFile(context, uri, "notes.txt", "text/plain") }

        assertTrue(shadowOf(manager).allNotifications.isEmpty(), "nothing is posted while notices are off")
        // The copy the notice would have opened is untouched by its absence.
        val text = runBlocking { readSavedText(context.contentResolver, uri) } as FileLoad.Ready
        assertEquals("hello from the saved copy", text.text.text)
    }

    @Test
    fun theViewerReadsTheSavedCopy() {
        val load = runBlocking { readSavedText(context.contentResolver, uri) }

        val ready = assertNotNull(load as? FileLoad.Ready, "the saved text is shown")
        assertEquals("hello from the saved copy", ready.text.text)
        assertEquals(25L, ready.text.byteSize)
        assertTrue(!ready.text.binary)
    }

    @Test
    fun aCopyThatIsGoneSaysSoRatherThanFetchingAnother() {
        val missing = Uri.parse("content://$authority/Downloads/Kyllene/nothing-here.txt")

        val load = runBlocking { readSavedText(context.contentResolver, missing) }

        val failed = assertNotNull(load as? FileLoad.Failed, "a missing copy is a failure, not a download")
        val said = assertNotNull(failed.problem as? FileProblem.Said, "the reader says what went wrong")
        assertTrue(said.text.isNotBlank())
    }

    @Test
    fun aPictureIsReadWhole() {
        val download = runBlocking { readSavedBytes(context.contentResolver, uri) }

        assertNotNull(download as? FileDownload.Ready)
    }

    /** Serves one file, as MediaStore's downloads collection does for a saved copy. */
    private class SavedCopyProvider : ContentProvider() {
        private val source: File get() = requireNotNull(published) { "no saved copy published" }

        override fun onCreate() = true

        override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
            // Only the path that was published exists, as a real collection would answer.
            if (!uri.lastPathSegment.orEmpty().endsWith("notes.txt")) throw java.io.FileNotFoundException(uri.toString())
            return ParcelFileDescriptor.open(source, ParcelFileDescriptor.MODE_READ_ONLY)
        }

        override fun query(
            uri: Uri,
            projection: Array<out String>?,
            selection: String?,
            selectionArgs: Array<out String>?,
            sortOrder: String?,
        ): Cursor = MatrixCursor(arrayOf(OpenableColumns.SIZE)).apply {
            addRow(arrayOf<Any>(source.length()))
        }

        override fun getType(uri: Uri): String? = "text/plain"

        override fun insert(uri: Uri, values: ContentValues?): Uri? = null

        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0

        override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0

        companion object {
            const val authority = "test.saved"
            var published: File? = null
        }
    }
}
