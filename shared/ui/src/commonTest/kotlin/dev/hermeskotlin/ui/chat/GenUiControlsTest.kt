package dev.hermeskotlin.ui.chat

import dev.hermeskotlin.core.chat.Attachment
import dev.hermeskotlin.core.chat.BotReplyThreads
import dev.hermeskotlin.core.chat.ChatMessage
import dev.hermeskotlin.core.chat.ChatState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class GenUiControlsTest {
    private val reply = ChatMessage.Assistant("reply", """::blocks{id="deadbeef"}""")
    private val state = ChatState(attachment = Attachment.Attached("runtime"), messages = listOf(reply))

    @Test
    fun missingReplacedAndDisconnectedOwnersCannotSubmit() {
        assertEquals(reply, state.boardReply("reply", true))
        assertNull(state.boardReply("other", true))
        assertNull(state.copy(attachment = Attachment.Detached).boardReply("reply", false))
        assertNull(state.copy(messages = listOf(reply.copy(streaming = true))).boardReply("reply", true))
        assertNull(state.copy(running = true).boardReply("reply", true))
    }

    @Test
    fun unknownOrRemoteSubmissionClosesPromptButNotOrdinaryLinks() {
        for (pending in listOf(true, false)) {
            val updated = state.copy(messages = listOf(reply, ChatMessage.User("next", "Status", pending = pending)))
            assertNull(updated.boardReply("reply", true))
            assertEquals(reply, updated.boardReply("reply", false))
        }
    }

    private val root = ChatMessage.Assistant(reply.key, reply.text, reactionRowId = 42)
    private val main = state.copy(messages = listOf(root), replyThreads = BotReplyThreads.fromMetadata(null))

    private fun deliveries(render: ChatState, before: ChatState, after: ChatState, pane: Long?, visible: Long? = pane): List<Long?> {
        val shown = render.messages.single() as ChatMessage.Assistant
        val key = GenUiPreviewKey(shown.key, "deadbeef", shown.text, shown.reactionRowId)
        var current = pane
        val destination = BoardPane(pane) { current == pane }
        if (!before.ownsBoard(key, destination, true)) return emptyList()
        current = visible
        if (!after.stillOwnsBoard(before, key, destination, true)) return emptyList()
        return listOf(destination.root)
    }

    @Test
    fun firstThreadReplyUsesTheOpenPane() {
        assertEquals(listOf<Long?>(null), deliveries(main, main, main, null))
        assertEquals(listOf<Long?>(42), deliveries(main, main, main, 42))
    }

    @Test
    fun switchingPaneDuringValidationCancelsDelivery() {
        assertEquals(emptyList(), deliveries(main, main, main, 42, null))
    }

    @Test
    fun reactionsDoNotReplaceBoards() {
        val reacted = main.copy(messages = listOf(root.copy(userReaction = "👍")))
        assertEquals(listOf<Long?>(42), deliveries(main, reacted, reacted, 42))
    }

    @Test
    fun historyCanRecoverBeforeTheTap() {
        assertEquals(listOf<Long?>(42), deliveries(main.copy(historyError = "offline"), main, main, 42))
    }

    @Test
    fun replacementOrLossOfOwnershipCancelsDelivery() {
        for (changed in listOf(
            main.copy(messages = listOf(root.copy(text = "Other"))),
            main.copy(messages = listOf(root.copy(reactionRowId = 43))),
            main.copy(messages = listOf(root.copy(streaming = true))),
            main.copy(messages = listOf(root.copy(replyThreadRoot = 77))),
            main.copy(attachment = Attachment.Detached),
            main.copy(attachment = Attachment.Attached("other")),
            main.copy(historyError = "offline"),
            main.copy(replyThreads = null),
        )) assertEquals(emptyList(), deliveries(main, main, changed, 42))
        assertEquals(emptyList(), deliveries(main, main, main, 77))
        assertEquals(emptyList(), deliveries(main, main, main, null, 42))
    }
}
