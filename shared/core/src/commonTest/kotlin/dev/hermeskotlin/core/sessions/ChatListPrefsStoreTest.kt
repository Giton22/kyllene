package dev.hermeskotlin.core.sessions

import dev.hermeskotlin.core.storage.InMemoryKeyValueStore
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ChatListPrefsStoreTest {

    @Test fun nothingSavedYetIsEveryFilterAndTheGatewayOrder() = runTest {
        val prefs = ChatListPrefsStore(InMemoryKeyValueStore()).read()
        assertEquals(ChatListPrefs(), prefs)
        assertEquals(null, prefs.sort)
        assertEquals(null, prefs.filter)
    }

    @Test fun editsOverTheOnesSavedBeforeAndOutliveTheStore() = runTest {
        val keys = InMemoryKeyValueStore()
        val store = ChatListPrefsStore(keys)
        store.edit { it.copy(sort = "Title", filter = "Pinned") }
        store.edit { it.copy(pinsFirst = false, byGateway = it.byGateway + ("https://home.example.ts.net" to ChatListGatewayFilter(source = "telegram"))) }

        // A fresh store reading the same keys, as the next launch does.
        val read = ChatListPrefsStore(keys).read()
        assertEquals("Title", read.sort)
        assertEquals("Pinned", read.filter)
        assertEquals(false, read.pinsFirst)
        assertEquals(ChatListGatewayFilter("telegram", null), read.byGateway["https://home.example.ts.net"])
    }

    @Test fun unreadableSavedPrefsFallBackToTheDefaults() = runTest {
        val keys = InMemoryKeyValueStore()
        keys.put("chats.list.prefs.v1", "{not json")
        val prefs = ChatListPrefsStore(keys).read()
        assertEquals(ChatListPrefs(), prefs)
        assertTrue(prefs.byGateway.isEmpty())
    }
}
