package dev.hermeskotlin.android.notify

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LiveUpdateSelectionTest {
    @Test
    fun keepsBothKindsVisibleWhenTheStackIsFull() {
        val bots = setOf("rook", "mimi", "bruno")
        val selection = LiveUpdateSelection { it in bots }
        assertEquals(
            LiveUpdateState("rook", listOf("rook", "mimi", "chat"), 4, false),
            selection.update("rook", linkedSetOf("rook", "mimi", "bruno", "chat"), emptySet()),
        )
        selection.clear()
        assertEquals(
            LiveUpdateState("chat", listOf("chat", "chat2", "rook"), 4, false),
            selection.update("chat", linkedSetOf("chat", "chat2", "chat3", "rook"), emptySet()),
        )
    }

    @Test
    fun keepsTheOpenedChatThenHandsOffWithoutLosingTheTotal() {
        val selection = LiveUpdateSelection()
        val active = linkedSetOf("mimi", "bruno", "rook", "chat")
        assertEquals(
            LiveUpdateState("rook", listOf("rook", "mimi", "bruno"), 4, false),
            selection.update("rook", active, emptySet()),
        )
        assertEquals(
            LiveUpdateState("mimi", listOf("mimi", "bruno", "chat"), 3, false),
            selection.update("rook", active - "rook", emptySet()),
        )
        assertNull(selection.update("rook", emptySet(), emptySet()))
    }

    @Test
    fun showsOnlyTheFirstWaitingChatThenRestoresTheWorkingChat() {
        val selection = LiveUpdateSelection()
        val active = linkedSetOf("rook", "mimi", "bruno")
        selection.update("rook", active, emptySet())
        assertEquals(
            LiveUpdateState("mimi", listOf("mimi"), 3, true),
            selection.update("rook", active, setOf("mimi")),
        )
        assertEquals("mimi", selection.update("rook", active, setOf("bruno", "mimi"))?.chat)
        assertEquals("bruno", selection.update("rook", active, setOf("bruno"))?.chat)
        assertEquals("rook", selection.update("rook", active, emptySet())?.chat)
    }

    @Test
    fun aRunStartedInTheOpenedChatTakesOverFromOtherWork() {
        val selection = LiveUpdateSelection()
        assertEquals("mimi", selection.update("rook", setOf("mimi"), emptySet())?.chat)
        val active = linkedSetOf("mimi", "rook")
        assertEquals("mimi", selection.update("rook", active, emptySet())?.chat)
        assertEquals("rook", selection.update("rook", active, emptySet(), preferOpened = true)?.chat)
    }

    @Test
    fun picksUpTheNewlyOpenedChatAndClearsStateOnDisconnect() {
        val selection = LiveUpdateSelection()
        val active = linkedSetOf("rook", "mimi")
        assertEquals("rook", selection.update("rook", active, emptySet())?.chat)
        assertEquals("mimi", selection.update("mimi", active, emptySet())?.chat)
        selection.clear()
        assertEquals("rook", selection.update(null, active, emptySet())?.chat)
    }
}
