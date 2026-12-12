package dev.hermeskotlin.ui.assistant

import dev.hermeskotlin.core.chat.ChatMessage
import dev.hermeskotlin.core.chat.ChatState
import dev.hermeskotlin.core.chat.InputRequest
import dev.hermeskotlin.core.chat.TurnOutcome
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SpokenAnswerTest {
    private val asked = ChatMessage.User("u1", "What's on today?")
    private val before = listOf(ChatMessage.User("u0", "Earlier"), ChatMessage.Assistant("a0", "An earlier answer", outcome = TurnOutcome.Complete))

    @Test
    fun theFinishedTurnsWordsAreSpokenNotAnEarlierOnes() = runTest {
        val state = MutableStateFlow(ChatState(messages = before))
        val answer = async { spokenAnswer(state, usersBefore = 1) }
        runCurrent()
        state.value = ChatState(running = true, messages = before + asked)
        runCurrent()
        state.value = ChatState(running = true, messages = before + asked + ChatMessage.Assistant("a1", "Two meetings", streaming = true))
        runCurrent()
        assertFalse(answer.isCompleted, "spoken only once the turn is done")
        state.value = ChatState(
            messages = before + asked + ChatMessage.Assistant("a1", "Two meetings", outcome = TurnOutcome.Complete) +
                ChatMessage.Assistant("a2", "and a call at four.", outcome = TurnOutcome.Complete),
        )
        assertEquals(SpokenAnswer("a2", "Two meetings\n\nand a call at four."), answer.await())
    }

    /** The turn came and went before the first look: its reply still says it's done. */
    @Test
    fun aTurnFinishedBeforeTheFirstLookIsStillSpoken() = runTest {
        val state = MutableStateFlow(ChatState(messages = before + asked + ChatMessage.Assistant("a1", "Done.", outcome = TurnOutcome.Complete)))
        assertEquals(SpokenAnswer("a1", "Done."), spokenAnswer(state, usersBefore = 1))
    }

    /** A send that settled by reading the transcript (the socket dropped in the car): its reply has no outcome. */
    @Test
    fun aReplyReadBackFromTheTranscriptIsSpoken() = runTest {
        val state = MutableStateFlow(ChatState(messages = before + asked + ChatMessage.Assistant("a1", "From the transcript.")))
        assertEquals(SpokenAnswer("a1", "From the transcript."), spokenAnswer(state, usersBefore = 1))
    }

    /** A transcript read again mid-turn, with a notice before the question gone: the reply is still found by the prompt. */
    @Test
    fun aTranscriptReadAgainWithFewerRowsStillFindsTheReply() = runTest {
        val notice = ChatMessage.Assistant("n0", "", outcome = TurnOutcome.Complete)
        val state = MutableStateFlow(ChatState(messages = before + notice))
        val answer = async { spokenAnswer(state, usersBefore = 1) }
        runCurrent()
        state.value = ChatState(running = true, messages = before + notice + asked)
        runCurrent()
        state.value = ChatState(messages = before + asked + ChatMessage.Assistant("a1", "Still yours."))
        assertEquals(SpokenAnswer("a1", "Still yours."), answer.await())
    }

    /** A transcript read again after a typed question followed the spoken one: only the spoken question's answer is read. */
    @Test
    fun aLaterTypedAnswerInTheTranscriptIsntReadWithThisOne() = runTest {
        val typed = ChatMessage.User("u2", "Typed later")
        val state = MutableStateFlow(
            ChatState(
                messages = before + asked + ChatMessage.Assistant("a1", "Two meetings.") +
                    typed + ChatMessage.Assistant("a2", "The typed answer."),
            ),
        )
        assertEquals(SpokenAnswer("a1", "Two meetings."), spokenAnswer(state, usersBefore = 1))
    }

    /** A transcript where the spoken question got no reply but a later prompt did: nothing to say, and no wait for it. */
    @Test
    fun aQuestionLeftWithoutAReplyBeforeALaterPromptIsntWaitedOn() = runTest {
        val typed = ChatMessage.User("u2", "Typed later")
        val state = MutableStateFlow(ChatState(messages = before + asked + typed + ChatMessage.Assistant("a2", "The typed answer.")))
        assertNull(spokenAnswer(state, usersBefore = 1))
        assertEquals(0, currentTime)
    }

    /** The turn ended without closing its reply (refused, or lost on the way): a sentence cut short isn't read. */
    @Test
    fun aReplyLeftStreamingIsntSpoken() = runTest {
        val state = MutableStateFlow(ChatState(running = true, messages = before + asked + ChatMessage.Assistant("a1", "Two meet", streaming = true)))
        val answer = async { spokenAnswer(state, usersBefore = 1) }
        runCurrent()
        state.value = ChatState(messages = before + asked + ChatMessage.Assistant("a1", "Two meet", streaming = true))
        assertNull(answer.await())
    }

    /** The question never shows and the turn never starts (it went nowhere): not waited on for good. */
    @Test
    fun aTurnThatNeverStartsIsGivenUpOn() = runTest {
        val state = MutableStateFlow(ChatState(messages = before))
        val answer = async { spokenAnswer(state, usersBefore = 1) }
        advanceTimeBy(TURN_START_MS - 1)
        runCurrent()
        assertFalse(answer.isCompleted)
        advanceTimeBy(2)
        runCurrent()
        assertTrue(answer.isCompleted)
        assertNull(answer.await())
    }

    /** An earlier answer doesn't stand in for this one while the question isn't there yet. */
    @Test
    fun anEarlierAnswerIsNeverTakenForThisOne() = runTest {
        val state = MutableStateFlow(ChatState(messages = before))
        val answer = async { spokenAnswer(state, usersBefore = 1) }
        runCurrent()
        assertFalse(answer.isCompleted)
        answer.cancel()
    }

    @Test
    fun aTurnThatStopsToAskIsntSpoken() = runTest {
        val state = MutableStateFlow(ChatState(messages = before))
        val answer = async { spokenAnswer(state, usersBefore = 1) }
        runCurrent()
        state.value = ChatState(running = true, messages = before + asked)
        runCurrent()
        state.value = ChatState(running = true, messages = before + asked, inputRequests = listOf(InputRequest.Clarify("r1", emptyList())))
        assertNull(answer.await())
    }

    @Test
    fun aStoppedOrFailedTurnIsntSpoken() = runTest {
        for (outcome in listOf(TurnOutcome.Interrupted, TurnOutcome.Error)) {
            val state = MutableStateFlow(ChatState(messages = before + asked + ChatMessage.Assistant("a1", "Half an", outcome = outcome)))
            assertNull(spokenAnswer(state, usersBefore = 1), "$outcome")
        }
    }

    /** A silent turn (nothing said, its empty reply dropped) that ended before the first look isn't waited on for good. */
    @Test
    fun aSilentTurnIsntSpokenOrWaitedOnForGood() = runTest {
        val state = MutableStateFlow(ChatState(messages = before + asked))
        val answer = async { spokenAnswer(state, usersBefore = 1) }
        advanceTimeBy(TURN_START_MS + 1)
        runCurrent()
        assertNull(answer.await())
    }
}
