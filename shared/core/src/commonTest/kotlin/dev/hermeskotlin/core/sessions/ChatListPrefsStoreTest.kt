package dev.hermeskotlin.core.sessions

import dev.hermeskotlin.core.gateway.GatewayUrl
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

    @Test fun theListOfAllProfilesIsOffForPrefsSavedBeforeThereWasOne() = runTest {
        val keys = InMemoryKeyValueStore()
        keys.put("chats.list.prefs.v1", """{"sort":"Title","byGateway":{"https://home.example.ts.net":{"source":"telegram"}}}""")
        val store = ChatListPrefsStore(keys)
        assertEquals(AllProfilesPrefs(), store.read().allProfiles)

        val here = AllProfilesGateway(on = true, profiles = listOf(KnownProfile("default", "Home"), KnownProfile("lab", hidden = true)), launch = "default")
        store.edit { it.copy(allProfiles = AllProfilesPrefs(groupBy = "Date", runs = setOf("ScheduledRuns"), byGateway = mapOf("https://home.example.ts.net" to here))) }
        val read = ChatListPrefsStore(keys).read()
        assertEquals(here, read.allProfiles.byGateway["https://home.example.ts.net"])
        assertEquals("Date", read.allProfiles.groupBy)
        assertEquals("Title", read.sort)
    }

    @Test fun signedOutOfAGatewayItsProfilesAreForgottenButNotThatAllWereShown() = runTest {
        val keys = InMemoryKeyValueStore()
        val store = ChatListPrefsStore(keys)
        val home = GatewayUrl.parse("https://home.example.ts.net")
        val here = AllProfilesGateway(
            on = true, profiles = listOf(KnownProfile("default"), KnownProfile("secret")), launch = "default", picked = setOf("secret"),
        )
        store.edit { it.copy(allProfiles = AllProfilesPrefs(groupBy = "Date", byGateway = mapOf(home.value to here, "https://other.example" to here))) }

        store.forgetProfiles(home)

        val read = ChatListPrefsStore(keys).read().allProfiles
        assertEquals(mapOf(home.value to AllProfilesGateway(on = true), "https://other.example" to here), read.byGateway)
        assertEquals("Date", read.groupBy)
    }

    @Test fun anotherAddressOfTheSameMachineTakesTheListOver() = runTest {
        val store = ChatListPrefsStore(InMemoryKeyValueStore())
        val home = GatewayUrl.parse("https://home.example.ts.net")
        val away = GatewayUrl.parse("https://away.example")
        val here = AllProfilesGateway(
            on = true, profiles = listOf(KnownProfile("default"), KnownProfile("work")), launch = "default", picked = setOf("work"),
        )
        store.edit { it.copy(allProfiles = AllProfilesPrefs(byGateway = mapOf(home.value to here))) }
        store.moveProfiles(home, away)
        assertEquals(mapOf(home.value to here, away.value to here), store.read().allProfiles.byGateway)

        // On one profile here, and so there.
        store.edit { it.copy(allProfiles = AllProfilesPrefs(byGateway = mapOf(away.value to here))) }
        store.moveProfiles(home, away)
        assertEquals(emptyMap(), store.read().allProfiles.byGateway)
    }

    @Test fun unreadableSavedPrefsFallBackToTheDefaults() = runTest {
        val keys = InMemoryKeyValueStore()
        keys.put("chats.list.prefs.v1", "{not json")
        val prefs = ChatListPrefsStore(keys).read()
        assertEquals(ChatListPrefs(), prefs)
        assertTrue(prefs.byGateway.isEmpty())
    }
}
