package dev.hermeskotlin.core.cache

import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import dev.hermeskotlin.core.chat.ReplyMedia
import dev.hermeskotlin.core.chat.SharedChatMedia
import dev.hermeskotlin.core.gateway.GatewayUrl
import dev.hermeskotlin.core.sessions.SessionListFilter
import dev.hermeskotlin.core.sessions.SessionSummary
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ChatFilesDatabaseTest {
    @Test
    fun upgradingThePreviousCachePreservesChatLists() = runBlocking {
        val dir = Files.createTempDirectory("chat-files-upgrade").toFile()
        val gateway = GatewayUrl.parse("https://example.org")
        val filter = SessionListFilter.Recent
        val sessions = listOf(SessionSummary("old", title = "Existing chat"))
        try {
            val first = offlineDatabase(dir)
            try {
                OfflineCache(first.dao(), PlainSealer) { 0L }.saveList(gateway, null, filter, sessions)
            } finally {
                first.close()
            }
            // Version one has the same three original tables, without the attachment index.
            BundledSQLiteDriver().open(dir.resolve("offline-cache.db").absolutePath).use {
                it.execSQL("DROP TABLE saved_attachment")
                it.execSQL("PRAGMA user_version = 1")
            }
            val upgraded = offlineDatabase(dir)
            try {
                val cache = OfflineCache(upgraded.dao(), PlainSealer) { 0L }
                assertEquals(sessions, cache.savedList(gateway, null, filter)?.sessions)
                assertTrue(cache.chatFiles(gateway, null, "old").read().isEmpty())
            } finally {
                upgraded.close()
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun filesRemainAfterClosingAndReopeningTheDatabase() = runBlocking {
        val dir = Files.createTempDirectory("chat-files").toFile()
        val gateway = GatewayUrl.parse("https://example.org")
        val latest = SharedChatMedia(ReplyMedia("/report.pdf", "report.pdf", false), 4.0)
        try {
            val first = offlineDatabase(dir)
            try {
                val files = OfflineCache(first.dao(), PlainSealer) { 0L }.chatFiles(gateway, null, "id")
                files.record(listOf(latest.copy(timestamp = 1.0)))
                files.record(listOf(latest))
                files.record(listOf(latest.copy(timestamp = 2.0)))
            } finally {
                first.close()
            }
            val second = offlineDatabase(dir)
            try {
                val cache = OfflineCache(second.dao(), PlainSealer) { 0L }
                val files = cache.chatFiles(gateway, null, "id")
                assertEquals(listOf(latest), files.read())
                cache.forgetGateway(gateway)
                assertTrue(files.read().isEmpty())
            } finally {
                second.close()
            }
        } finally {
            dir.deleteRecursively()
        }
    }
}
