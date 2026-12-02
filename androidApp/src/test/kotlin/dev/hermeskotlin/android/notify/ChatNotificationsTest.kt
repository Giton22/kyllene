package dev.hermeskotlin.android.notify

import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.os.Looper
import androidx.core.app.NotificationCompat
import dev.hermeskotlin.android.R
import dev.hermeskotlin.core.bots.Bot
import dev.hermeskotlin.core.chat.TurnOutcome
import dev.hermeskotlin.core.chat.WatchedTurnEnd
import dev.hermeskotlin.core.phone.CallOutcome
import dev.hermeskotlin.core.phone.CallReason
import dev.hermeskotlin.wearlink.WatchScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.TimeUnit
import kotlin.test.assertFailsWith

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], application = Application::class)
class ChatNotificationsTest {
    private val context = RuntimeEnvironment.getApplication()
    private val posted = context.getSystemService(NotificationManager::class.java)
    private val notifications = ChatNotifications(context)

    @Test
    fun noLiveUpdateChannelBeforeAndroid16() {
        assertEquals(null, posted.getNotificationChannel("live_update"))
        assertEquals(true, posted.getNotificationChannel("requests") != null)
    }

    @Test
    fun blankSilentAndMarkupOnlyCompletionsDoNotPost() {
        listOf("", "  ", "[SILENT]", "[](/document)").forEachIndexed { index, text ->
            notifications.postReply("chat-$index", "Bot chat", text, failed = false)
        }
        assertEquals(0, posted.activeNotifications.size)
    }

    @Test
    fun aReadableReplyPostsItsPreview() {
        notifications.postReply("chat", "Bot chat", "**Ready.**", failed = false)

        assertEquals("Ready.", preview())
    }

    @Test
    fun aReplyThatIsOnlyAPictureSaysItFinished() {
        notifications.postReply("chat", "Bot chat", "![](https://gateway.test/image.png)", failed = false)

        assertEquals(context.getString(R.string.notification_finished), preview())
    }

    @Test
    fun aBotMessageThatIsOnlyAPictureStillPosts() {
        notifications.postBotMessage(Bot("work"), picture = null, storedSessionId = "chat", text = "[](/document)")
        assertEquals(0, posted.activeNotifications.size)

        notifications.postBotMessage(Bot("work"), picture = null, storedSessionId = "chat", text = "![](https://gateway.test/image.png)")
        val messages = NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(posted.activeNotifications.single().notification)
        assertEquals(context.getString(R.string.notification_finished), messages?.messages?.last()?.text?.toString())
    }

    @Test
    fun twoPicturesFromTwoPathsAreTwoMessages() {
        notifications.postBotMessage(Bot("work"), picture = null, storedSessionId = "chat", text = "![](https://gateway.test/a.png)")
        notifications.postBotMessage(Bot("work"), picture = null, storedSessionId = "chat", text = "![](https://gateway.test/b.png)", viaPush = true)
        val messages = NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(posted.activeNotifications.single().notification)
        assertEquals(2, messages?.messages?.size)

        // The same picture over both paths is one message.
        notifications.postBotMessage(Bot("work"), picture = null, storedSessionId = "chat", text = "![](https://gateway.test/b.png)")
        val after = NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(posted.activeNotifications.single().notification)
        assertEquals(2, after?.messages?.size)
    }

    @Test
    fun aFailureWithoutDetailsStillPosts() {
        notifications.postReply("chat", "Bot chat", "", failed = true)

        assertEquals(context.getString(R.string.notification_turn_failed_text), preview())
    }

    @Test
    fun aWatchedTurnWhoseReplyWasntAtHandSaysItFinished() {
        val end = WatchedTurnEnd("chat", "Bot chat", text = null, outcome = TurnOutcome.Complete, error = null)
        notifications.postReply("chat", "Bot chat", end.replyText(notifications.finished), failed = false)

        assertEquals(context.getString(R.string.notification_finished), preview())
    }

    @Test
    fun aWatchedTurnThatEndedInSilenceStaysUntold() {
        val end = WatchedTurnEnd("chat", "Bot chat", text = "", outcome = TurnOutcome.Complete, error = null)
        notifications.postReply("chat", "Bot chat", end.replyText(notifications.finished), failed = false)

        assertEquals(0, posted.activeNotifications.size)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun aPickedUpCallCannotBeAnsweredAfterTheToolCancels() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val owner = WatchScope("https://fixture.test", "bot")
            val tool = launch { notifications.ringForAgent("chat", "Bot", CallReason("Question"), owner) }
            runCurrent()
            val ring = notifications.ringing.value.values.single()
            val agent = checkNotNull(notifications.pickUpScopedOnWatch(ring.id, "wrist", "chat", owner, mayClaim = true))
            tool.cancelAndJoin()

            assertFalse(agent.end(CallOutcome.Answered))
            assertFailsWith<CancellationException> { agent.outcome() }
        } finally {
            Dispatchers.resetMain()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun aWatchClaimSilencesTheRingAndOnlyItsWatchCanSettleIt() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val owner = WatchScope("https://fixture.test", "bot")
            val tool = async { notifications.ringForAgent("chat", "Bot", CallReason("Question"), owner) }
            runCurrent()
            val ring = notifications.ringing.value.values.single()
            assertEquals(1, posted.activeNotifications.size)

            notifications.claimScopedOnWatch(ring.id, "wrist")
            assertTrue(notifications.ringing.value.isEmpty())
            assertEquals(0, posted.activeNotifications.size)
            assertFalse(tool.isCompleted)
            assertNull(notifications.pickUpScopedOnWatch(ring.id, "other", "chat", owner, mayClaim = true))
            assertNull(notifications.pickUpScopedOnWatch(ring.id, "wrist", "chat", owner.copy(profile = "other"), mayClaim = false))
            assertFalse(notifications.declineWatchClaim(ring.id, "other"))

            assertTrue(notifications.declineWatchClaim(ring.id, "wrist"))
            assertEquals(CallOutcome.Declined, tool.await())
            assertNull(notifications.pickUpScopedOnWatch(ring.id, "wrist", "chat", owner, mayClaim = false))
        } finally {
            Dispatchers.resetMain()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun aWatchClaimKeepsTheOriginalRingDeadline() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val owner = WatchScope("https://fixture.test", "bot")
            val tool = async { notifications.ringForAgent("chat", "Bot", CallReason("Question"), owner) }
            runCurrent()
            val ring = notifications.ringing.value.values.single()
            val main = shadowOf(Looper.getMainLooper())
            main.idleFor(20, TimeUnit.SECONDS)

            notifications.claimScopedOnWatch(ring.id, "wrist")
            main.idleFor(25, TimeUnit.SECONDS)

            assertEquals(CallOutcome.NoAnswer, tool.await())
            assertNull(notifications.pickUpScopedOnWatch(ring.id, "wrist", "chat", owner, mayClaim = false))
        } finally {
            Dispatchers.resetMain()
        }
    }

    private fun preview(): String? =
        posted.activeNotifications.single().notification.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()
}
