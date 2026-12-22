package dev.hermeskotlin.core.cache

import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import dev.hermeskotlin.core.chat.ReplyMedia
import dev.hermeskotlin.core.chat.SharedChatMedia
import dev.hermeskotlin.core.gateway.GatewayUrl
import dev.hermeskotlin.core.sessions.SessionListFilter
import dev.hermeskotlin.core.sessions.SessionSummary
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ChatFilesDatabaseTest {
    @get:Rule val dir = TemporaryFolder()
    private val gateway = GatewayUrl.parse("https://example.org")

    private suspend fun withCache(check: suspend OfflineCache.() -> Unit) {
        val db = offlineDatabase(dir.root)
        try {
            OfflineCache(db.dao(), PlainSealer) { 0L }.check()
        } finally {
            db.close()
        }
    }

    @Test
    fun upgradingThePreviousCachePreservesChatLists() = runBlocking {
        val filter = SessionListFilter.Recent
        val sessions = listOf(SessionSummary("old", title = "Existing chat"))
        withCache { saveList(gateway, null, filter, sessions) }
        // Version one has the same three original tables, without the attachment index.
        BundledSQLiteDriver().open(dir.root.resolve("offline-cache.db").absolutePath).use {
            it.execSQL("DROP TABLE saved_attachment")
            it.execSQL("PRAGMA user_version = 1")
        }
        withCache {
            assertEquals(sessions, savedList(gateway, null, filter)?.sessions)
            assertTrue(chatFiles(gateway, null, "old").read().isEmpty())
        }
    }

    @Test
    fun filesRemainAfterClosingAndReopeningTheDatabase() = runBlocking {
        val latest = SharedChatMedia(ReplyMedia("/report.pdf", "report.pdf", false), 4.0)
        withCache {
            val files = chatFiles(gateway, null, "id")
            files.record(listOf(latest.copy(timestamp = 1.0)))
            files.record(listOf(latest))
            files.record(listOf(latest.copy(timestamp = 2.0)))
        }
        withCache {
            val files = chatFiles(gateway, null, "id")
            assertEquals(listOf(latest), files.read())
            forgetGateway(gateway)
            assertTrue(files.read().isEmpty())
        }
    }
}
