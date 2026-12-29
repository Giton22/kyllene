package dev.hermeskotlin.desktop

import dev.hermeskotlin.core.chat.AppLink
import dev.hermeskotlin.core.chat.ChatOrigin
import dev.hermeskotlin.core.chat.StoredChat
import dev.hermeskotlin.core.gateway.GatewayUrl
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull

class WindowsToastsTest {

    @Test
    fun aClickSaysWhoseChatItOpens() {
        val url = GatewayUrl.parse("https://fixture.test")
        // One id can be two profiles' chats.
        val origins = listOf(ChatOrigin(StoredChat(url, "work", "a chat")), ChatOrigin(StoredChat(url, "default", "a chat"), launch = true))
        val links = origins.map { WindowsToasts.openLink("a chat", it) }

        assertEquals(origins, links.map(WindowsToasts::origin))
        assertEquals(listOf<AppLink?>(AppLink.Session("a chat")), links.map(AppLink::parse).distinct())
        assertNotEquals(links[0], links[1])
        assertEquals(links[0], WindowsToasts.openLink("a chat", origins[0]))

        // One that nothing is known of, that an earlier run posted, or that is no notification's opens in the profile in use.
        val plain = WindowsToasts.openLink("a chat", origin = null)
        assertEquals("herald://session/a%20chat", plain)
        assertNull(WindowsToasts.origin(plain))
        assertNull(WindowsToasts.origin("$plain?notice=0123"))
        assertEquals("herald://show", WindowsToasts.openLink(null, origin = null))
    }
}
