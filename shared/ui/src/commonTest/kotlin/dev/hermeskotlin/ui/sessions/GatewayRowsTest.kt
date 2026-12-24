package dev.hermeskotlin.ui.sessions

import dev.hermeskotlin.core.gateway.SavedGateway
import dev.hermeskotlin.core.sessions.SessionSummary
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class GatewayRowsTest {

    @Test fun aChatOfAnotherGatewayIsKeyedApartFromTheBoundGatewaysOwn() {
        val gateway = SavedGateway("https://other.example.ts.net", name = "Other")
        val rows = listOf(SessionSummary("a", title = "Shared id"))

        val (listed, byKey) = foreignRows(listOf(GatewayChats(gateway, profile = null, sessions = rows, loading = false)))

        assertEquals(1, listed.size)
        val key = foreignKey(gateway.url, "a")
        assertEquals(key, listed.single().id)
        assertTrue(key != "a", "the row's key must not collide with the bound gateway's chat id")
        assertEquals(gateway, byKey.getValue(key).gateway)
        assertEquals("Shared id", byKey.getValue(key).session.title)
        assertEquals("a", byKey.getValue(key).session.id)
    }

    @Test fun aChatListedTwiceIsShownOnce() {
        val one = SavedGateway("https://one.example.ts.net")
        val other = SavedGateway("https://other.example.ts.net")
        val chat = SessionSummary("a", title = "Alpha")

        val (listed, _) = foreignRows(
            listOf(
                GatewayChats(one, null, listOf(chat), loading = false),
                GatewayChats(one, null, listOf(chat), loading = false),
                GatewayChats(other, null, listOf(chat), loading = false),
            ),
        )

        assertEquals(2, listed.size)
        assertEquals(setOf(foreignKey(one.url, "a"), foreignKey(other.url, "a")), listed.mapTo(HashSet()) { it.id })
    }
}
