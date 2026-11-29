package dev.hermeskotlin.ui.chat

import dev.hermeskotlin.core.chat.AgentScreen
import dev.hermeskotlin.core.chat.ChatMessage
import dev.hermeskotlin.core.chat.SHOW_UI_TOOL
import dev.hermeskotlin.core.chat.ToolActivity
import dev.hermeskotlin.core.chat.TranscriptEvent
import kotlin.test.Test
import kotlin.test.assertEquals

/** Which screen no call waits on still takes a tap, sent as the user's next message. */
class ScreenViewsTest {

    private fun create(surface: String) = """{"version":"v0.9","createSurface":{"surfaceId":"$surface"}}"""

    private fun update(surface: String) =
        """{"version":"v0.9","updateDataModel":{"surfaceId":"$surface","path":"/pick","value":"b"}}"""

    private fun screen(id: String, vararg messages: String, earlier: Boolean = false) = ToolActivity(
        id, SHOW_UI_TOOL, agentScreen = AgentScreen(messages.toList(), setOf("pick", "other").filterTo(LinkedHashSet()) { s ->
            messages.any { "\"$s\"" in it }
        }, wait = false), earlier = earlier,
    )

    private fun reply(key: String, vararg tools: ToolActivity, streaming: Boolean = false, text: String = "") =
        ChatMessage.Assistant(key, text = text, tools = tools.toList(), streaming = streaming)

    private val prompt = ChatMessage.User("u1", "plan my day")
    private val card = reply("a1", screen("c1", create("pick")))

    private fun open(vararg messages: ChatMessage) = ScreenViews.of(messages.toList()).open

    @Test
    fun aScreenOnTheLastFinishedReplyIsOpen() {
        assertEquals(setOf("c1"), open(prompt, card))
        assertEquals(emptySet(), ScreenViews.of(listOf(prompt, card)).earlier)
    }

    @Test
    fun aScheduledJobsMessageLeavesItOpen() {
        val job = ChatMessage.Event("e1", TranscriptEvent.Routine("Morning brief", "It's sunny."))
        assertEquals(setOf("c1"), open(prompt, card, job))
        assertEquals(setOf("c1"), open(prompt, card, job, reply("a2", text = "Brief read.")))
        assertEquals(setOf("c1"), ScreenViews.of(listOf(prompt, card, job)).earlier)
    }

    @Test
    fun aSubagentOrBackgroundResultLeavesItOpen() {
        val report = ChatMessage.Notice("n1", "Background task finished", stored = true)
        val process = ChatMessage.Event("e1", TranscriptEvent.Process("build", "ok", failed = false))
        val bg = ChatMessage.Command("k1", "/bg check the logs", output = "Nothing odd.", running = false, taskId = "t1")
        assertEquals(setOf("c1"), open(prompt, card, report, reply("a2", text = "The subagent is done.")))
        assertEquals(setOf("c1"), open(prompt, card, process))
        assertEquals(setOf("c1"), open(prompt, card, bg))
    }

    @Test
    fun theAgentStillWorkingOrCarryingOnLeavesItOpen() {
        assertEquals(setOf("c1"), open(prompt, reply("a1", screen("c1", create("pick")), streaming = true)))
        assertEquals(setOf("c1"), open(prompt, card, reply("a2", streaming = true, text = "Meanwhile")))
        val resumed = ChatMessage.Event("e1", TranscriptEvent.Label("Resumed an interrupted turn"))
        assertEquals(setOf("c1"), open(prompt, card, resumed, reply("a2", text = "Carrying on.")))
    }

    @Test
    fun whatTheUserSendsAfterItClosesIt() {
        assertEquals(emptySet(), open(prompt, card, ChatMessage.User("u2", "never mind")))
        assertEquals(emptySet(), open(prompt, card, ChatMessage.User("u2", "never mind", pending = true)))
        assertEquals(emptySet(), open(prompt, card, ChatMessage.User("u2", "later", queued = true), reply("a2", text = "OK")))
    }

    @Test
    fun aNewerScreenReplacesIt() {
        val newer = reply("a2", screen("c2", create("other")))
        assertEquals(setOf("c2"), open(prompt, card, newer))
        // An update to the same surface keeps it the same card, open.
        val update = reply("a2", screen("c2", update("pick")))
        assertEquals(setOf("c1"), open(prompt, card, update))
        // Updated after the user spoke: the agent asks again on it.
        assertEquals(setOf("c1"), open(prompt, card, ChatMessage.User("u2", "change it"), update))
    }

    @Test
    fun anUpdateToAnOlderScreenAfterANewerOneOpensTheOlder() {
        val newer = reply("a2", screen("c2", create("other")))
        val askAgain = reply("a3", screen("c3", update("pick")))
        assertEquals(setOf("c1"), open(prompt, card, newer, askAgain))
        assertEquals(setOf("c1"), open(prompt, card, newer, ChatMessage.User("u2", "back to the first"), askAgain))
    }

    @Test
    fun anUpdateAfterACompressionOpensAScreenFromBeforeIt() {
        val old = reply("a1", screen("c1", create("pick"), earlier = true))
        assertEquals(setOf("c1"), open(old, reply("a2", screen("c2", update("pick")))))
    }

    @Test
    fun oldHistoryTakesNoTaps() {
        assertEquals(emptySet(), open(reply("a1", screen("c1", create("pick"), earlier = true))))
        val compaction = ChatMessage.Event("e1", TranscriptEvent.Compaction("Earlier: a plan was asked for."))
        assertEquals(emptySet(), open(prompt, card, compaction))
        // Folded with other system lines in the history.
        val grouped = ChatMessage.Event("e2", TranscriptEvent.SystemMessages(
            listOf(TranscriptEvent.Label("Resumed an interrupted turn"), compaction.event), firstKey = "e1",
        ))
        assertEquals(emptySet(), open(prompt, card, grouped))
    }
}
