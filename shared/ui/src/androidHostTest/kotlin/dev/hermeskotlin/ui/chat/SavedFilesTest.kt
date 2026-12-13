package dev.hermeskotlin.ui.chat

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import androidx.test.core.app.ApplicationProvider
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** A save is remembered by name, and a copy deleted from Files afterwards is no longer on the phone. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SavedFilesTest {

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val authority = "test.savedfiles"

    @Test
    fun aSavedNameIsOnThePhoneWhileItsCopyReads() {
        publish("notes.txt", "hello")
        SavedFiles.remember(context, "notes.txt", Uri.parse("content://$authority/notes.txt"))

        assertTrue(runBlocking { SavedFiles.onPhone(context, "notes.txt") }, "the saved copy is there to read")
        assertFalse(runBlocking { SavedFiles.onPhone(context, "other.txt") }, "only what was saved is known")
    }

    @Test
    fun aCopyDeletedFromFilesIsNoLongerOnThePhone() {
        val copy = publish("gone.txt", "x")
        SavedFiles.remember(context, "gone.txt", Uri.parse("content://$authority/gone.txt"))
        copy.delete()

        assertFalse(runBlocking { SavedFiles.onPhone(context, "gone.txt") }, "no copy, so Save comes back")
    }

    private fun publish(name: String, text: String): File {
        val copy = File(context.cacheDir, "saved/$name").apply {
            parentFile?.mkdirs()
            writeText(text)
        }
        SavedCopyProvider.published = copy
        Robolectric.setupContentProvider(SavedCopyProvider::class.java, authority)
        return copy
    }

    /** Serves one file, as MediaStore's downloads collection does for a saved copy. */
    private class SavedCopyProvider : ContentProvider() {
        override fun onCreate() = true

        override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor =
            ParcelFileDescriptor.open(requireNotNull(published), ParcelFileDescriptor.MODE_READ_ONLY)

        override fun query(
            uri: Uri,
            projection: Array<out String>?,
            selection: String?,
            selectionArgs: Array<out String>?,
            sortOrder: String?,
        ): Cursor? = null

        override fun getType(uri: Uri): String? = "text/plain"

        override fun insert(uri: Uri, values: ContentValues?): Uri? = null

        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0

        override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0

        companion object {
            var published: File? = null
        }
    }
}
