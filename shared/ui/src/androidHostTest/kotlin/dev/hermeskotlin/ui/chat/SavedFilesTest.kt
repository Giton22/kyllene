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

/** A save is remembered by delivery, and a copy deleted from Files afterwards is no longer on the phone. */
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
        copy.writeText("unrelated replacement")
        assertFalse(runBlocking { SavedFiles.onPhone(context, "gone.txt") }, "a missing copy stays forgotten")
    }

    @Test
    fun aSavedDeliveryBelongsToOneProfileChatAndReply() = runBlocking {
        publish("notes.txt", "one")
        val owner = listOf("gateway", "profile", "chat", "reply")
        fun key(parts: List<String>) = deliveryKey(parts, "/reports/notes.txt")
        SavedFiles.remember(context, key(owner), Uri.parse("content://$authority/notes.txt"))
        for (index in owner.indices) {
            assertFalse(SavedFiles.onPhone(context, key(owner.toMutableList().apply { this[index] = "other" })))
        }
        assertTrue(SavedFiles.onPhone(context, key(owner)))
    }

    @Test
    fun aLiveReplyAndItsStoredRowIdentifyTheSameDelivery() {
        val live = dev.hermeskotlin.core.chat.ChatMessage.Assistant("live-1", reactionRowId = 42)
        val row = dev.hermeskotlin.core.sessions.SessionMessage(
            id = 42, role = "assistant", content = kotlinx.serialization.json.JsonPrimitive("MEDIA:/reports/notes.txt"),
        )
        val stored = dev.hermeskotlin.core.chat.historyToMessages(listOf(row)).single() as dev.hermeskotlin.core.chat.ChatMessage.Assistant
        val later = live.copy(reactionRowId = 43)
        fun key(reply: dev.hermeskotlin.core.chat.ChatMessage.Assistant) =
            deliveryKey(listOf(reply.deliveryId()), "/reports/notes.txt")
        kotlin.test.assertEquals(key(live), key(stored))
        kotlin.test.assertNotEquals(key(live), key(later))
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
