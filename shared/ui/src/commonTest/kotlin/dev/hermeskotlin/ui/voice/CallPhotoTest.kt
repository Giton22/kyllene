package dev.hermeskotlin.ui.voice

import dev.hermeskotlin.core.chat.Attachment
import dev.hermeskotlin.core.chat.ChatState
import dev.hermeskotlin.core.chat.InputRequest
import dev.hermeskotlin.core.chat.OutgoingAttachment
import dev.hermeskotlin.core.chat.SendOutcome
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class CallPhotoTest {
    private val photo = OutgoingAttachment("1", "photo.jpg", "image/jpeg", byteArrayOf(1))
    private val chat = ChatState(storedSessionId = "original", attachment = Attachment.Attached("runtime"))

    @Test
    fun onlyConfirmationSendsAndUncertainDeliveryNeverRepeats() = runTest {
        val sent = mutableListOf<OutgoingAttachment>()
        val result = CompletableDeferred<SendOutcome>()
        val call = CallPhoto(this, { chat }) {
            sent += it
            result.await()
        }
        assertTrue(call.begin())
        call.picked(listOf(photo))
        assertSame(photo, call.pending)
        assertTrue(sent.isEmpty())
        call.confirm()
        call.confirm()
        assertTrue(call.sending)
        assertFalse(call.begin())
        testScheduler.runCurrent()
        assertEquals(listOf(photo), sent)
        result.complete(SendOutcome.Unsettled)
        testScheduler.runCurrent()
        assertEquals(SendOutcome.Unsettled, call.outcome)
        assertFalse(call.sending)
        call.confirm()
        testScheduler.runCurrent()
        assertEquals(listOf(photo), sent)
    }

    @Test
    fun cancelAndPickerFailureDoNotSend() = runTest {
        val call = CallPhoto(this, { chat }) { error("unexpected send") }
        assertTrue(call.begin())
        call.picked(listOf(photo))
        call.dismiss()
        call.confirm()
        assertTrue(call.begin())
        call.failed("Camera unavailable")
        assertEquals("Camera unavailable", call.error)
        assertNull(call.pending)
        call.confirm()
    }

    @Test
    fun recheckCallAndChatAtReturnAndConfirmation() = runTest {
        for (changed in listOf(
            null, chat.copy(storedSessionId = "other"), chat.copy(attachment = Attachment.Attached("new")),
            chat.copy(running = true), chat.copy(inputRequests = listOf(InputRequest.Clarify("q", emptyList()))),
            chat.copy(inputRequests = listOf(InputRequest.Approval("a", "cmd", "why", null, emptyList()))),
        )) {
            var current: ChatState? = chat
            val call = CallPhoto(this, { current }) { error("unexpected send") }
            assertTrue(call.begin())
            current = changed
            call.picked(listOf(photo))
            assertNull(call.pending)
            current = chat
            assertTrue(call.begin())
            call.picked(listOf(photo))
            current = changed
            call.confirm()
            testScheduler.runCurrent()
            assertNull(call.pending)
            assertEquals(SendOutcome.NotSent, call.outcome)
        }
    }

    @Test
    fun aFailedSendNeedsFreshCaptureAndConfirmation() = runTest {
        var attempts = 0
        val call = CallPhoto(this, { chat }) {
            if (++attempts == 1) SendOutcome.NotSent else SendOutcome.Sent
        }
        for (expected in listOf(SendOutcome.NotSent, SendOutcome.Sent)) {
            assertTrue(call.begin())
            call.picked(listOf(photo))
            call.confirm()
            testScheduler.runCurrent()
            assertEquals(expected, call.outcome)
            call.confirm()
        }
        assertEquals(2, attempts)
    }
}
