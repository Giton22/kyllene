package dev.hermeskotlin.core.chat

import dev.hermeskotlin.core.rpc.FakeGateway
import dev.hermeskotlin.core.storage.InMemoryKeyValueStore
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

class BotReplyThreadJournalBoundTest {
    @Test
    fun reopeningKeepsTheNewestUnconfirmedSendsPerProfile() = runTest {
        val storage = InMemoryKeyValueStore()
        val journal = BotReplyThreadJournal(storage)
        val gateway = FakeGateway.URL
        (1..66).forEach { attempt -> journal.change(gateway, "default", "bot:chat", "attempt-$attempt", root = attempt.toLong()) }
        journal.change(gateway, "other", "bot-chat", "attempt-1", root = 9L)

        val reopened = BotReplyThreadJournal(storage)
        assertEquals(emptyMap(), reopened.pending(gateway, "default", "bot"))
        assertEquals((3..66).map { "attempt-$it" }, reopened.pending(gateway, "default", "bot:chat").keys.toList())
        assertEquals(mapOf("attempt-1" to 9L), reopened.pending(gateway, "other", "bot-chat"))
        reopened.change(gateway, "default", "bot:chat", "attempt-66", root = null)
        assertEquals((3..65).map { "attempt-$it" }, reopened.pending(gateway, "default", "bot:chat").keys.toList())
    }

    @Test
    fun aLargePreexistingJournalUsesTheSameBoundOnRead() = runTest {
        val storage = InMemoryKeyValueStore()
        val gateway = FakeGateway.URL
        val pending = (1..66).joinToString(",") { """"bot:chat:attempt-$it":$it""" }
        storage.put("bot.reply-threads.v1.$gateway#default", "{$pending}")

        assertEquals((3..66).map { "attempt-$it" },
            BotReplyThreadJournal(storage).pending(gateway, "default", "bot:chat").keys.toList())
    }
}
