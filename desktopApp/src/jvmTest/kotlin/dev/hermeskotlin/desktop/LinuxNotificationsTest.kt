package dev.hermeskotlin.desktop

import dev.hermeskotlin.core.chat.ApprovalChoice
import dev.hermeskotlin.core.chat.ChatMessage
import dev.hermeskotlin.core.chat.ChatState
import dev.hermeskotlin.core.chat.InputRequest
import dev.hermeskotlin.core.chat.TurnOutcome
import dev.hermeskotlin.core.push.NtfyEvent
import dev.hermeskotlin.core.push.PushGateway
import dev.hermeskotlin.core.push.PushInbox
import dev.hermeskotlin.core.push.PushInboxException
import dev.hermeskotlin.core.push.PushMessage
import dev.hermeskotlin.core.push.PushSubscription
import dev.hermeskotlin.core.storage.InMemoryKeyValueStore
import dev.hermeskotlin.core.storage.KeyValueStore
import dev.hermeskotlin.core.settings.AppSettings
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class LinuxNotificationsTest {
    private class Delivery : NotificationDelivery {
        val shown = linkedMapOf<String, PortalNotice>()
        val removed = mutableListOf<String>()
        var added = 0
            private set
        override fun add(id: String, notice: PortalNotice) { added++; shown[id] = notice }
        override fun remove(id: String) { removed += id; shown.remove(id) }
        override fun close() = Unit
    }

    private val delivery = Delivery()
    private var valid = true
    private var prefs = AppSettings()
    private var opened = 0
    private val answers = mutableListOf<ApprovalChoice>()
    private val owner = LinuxNoticeOwner("https://example.invalid", "work", { valid }, { opened++ }) { answers += it }
    private var labels = "Approve" to "Deny"
    private val notifications = LinuxNotifications(delivery, actionLabels = { labels }) { prefs }
    private val reply = DesktopNotice("Release", "```\r\nplain <b>text</b>", "s1", "Release")

    @Test
    fun numberedRepliesWinInEitherOrderEvenWhenTheWordsMatch() = runTest {
        for (age in listOf(14L, 16L)) for (pushFirst in listOf(true, false)) {
            var time = 0L
            val sink = Delivery()
            val notices = LinuxNotifications(sink, { labels }, nowNanos = { time }) { prefs }
            val start = ChatState(storedSessionId = "s1", running = true)
            val done = start.copy(running = false, messages = listOf(ChatMessage.Assistant("a", "Current",
                outcome = TurnOutcome.Complete, reactionRowId = 103)))
            val live = noticesFor(start, done, false, prefs, mutableSetOf(), NoticeWords("", "", "", "", "", "")).single()
            val message = PushMessage("one", 100, PushMessage.BOT_MESSAGE, bot = "work", session = "s1",
                text = "Current", replyRowId = 103)
            val push = desktopPushNotice(message, { true })!!.notice
            assertEquals(103L, live.replyRowId)
            assertEquals(103L, push.replyRowId)
            notices.post(live.copy(body = "Old", replyRowId = 101), owner)
            time = (age - 1) * 1_000_000_000
            notices.post(if (pushFirst) push else live, owner, pushFirst)
            time += 1_000_000_000
            notices.post(push.copy(body = "Old", replyRowId = 101), owner, true)
            notices.post(push.copy(body = "Unnumbered", replyRowId = null), owner, true)
            notices.post(push.copy(body = "Changed"), owner, true)
            notices.post(if (pushFirst) live else push, owner, !pushFirst)
            val (id, current) = sink.shown.entries.single()
            assertEquals("Current", current.body)
            assertEquals(2, sink.added)
            notices.post(live.copy(replyRowId = 105), owner, !pushFirst)
            assertEquals(3, sink.added)
            notices.action(id, current.defaultAction)
            assertTrue(id in sink.shown)
            notices.action(id, sink.shown.getValue(id).defaultAction)
            notices.post(push, owner, true)
            assertTrue(sink.shown.isEmpty())
        }
        assertEquals(4, opened)
    }

    private class Inbox : PushInbox {
        var pin = PushSubscription("https://example.invalid", "first", "server", "topic", PushGateway("g", "e", "s"), null)
        override fun subscription(gatewayUrl: String) = pin.takeIf { it.gatewayUrl == gatewayUrl }
        override fun current(subscription: PushSubscription) = subscription == pin.copy(sinceSeconds = null)
        override fun receive(subscription: PushSubscription, event: NtfyEvent) = error("unused")
        override suspend fun receivePersisting(subscription: PushSubscription, event: NtfyEvent,
            persist: suspend (PushMessage) -> Unit) = error("unused")
    }

    @Test
    fun reopeningProtectsOnlyTheOriginalRegistrationAndConversation() = runTest {
        val store = InMemoryKeyValueStore()
        val inbox = Inbox()
        var now = 0L
        fun reopen() = LinuxNotifications(delivery, { labels }, order = LinuxReplyOrder(inbox, store) { now }) { prefs }
        val first = reopen()
        val numbered = reply.copy(replyPreview = "Ready", replyRowId = 103)
        val bot = owner.copy(profile = null)
        first.post(numbered, bot)
        first.close()
        now = 86400 + 300 + 900
        val second = reopen()
        val old = numbered.copy(replyRowId = 101)
        inbox.pin = inbox.pin.copy(sinceSeconds = 42)
        second.post(old, owner.copy(profile = "default"), true, inbox.pin)
        assertTrue(delivery.shown.isEmpty())
        second.post(old.copy(sessionId = "s2"), bot)
        second.post(old, owner)
        second.post(old, bot.copy(gateway = "https://other.invalid"))
        assertEquals(3, delivery.shown.size)
        val before = inbox.pin
        inbox.pin = before.copy(deviceId = "second")
        second.post(old, bot, true, before)
        assertEquals(4, delivery.added)
        second.post(old, bot, true, inbox.pin)
        inbox.pin = inbox.pin.copy(gateway = inbox.pin.gateway.copy(sigPub = "rotated"))
        second.post(old, bot, true, inbox.pin)
        assertEquals(6, delivery.added)
        now += 87601
        second.post(old.copy(replyRowId = null), bot, true, inbox.pin)
        assertEquals(7, delivery.added)
    }

    @Test
    fun ownerChangesDuringCommitCannotPostOrFallBack() = runTest {
        val inbox = Inbox()
        val store = object : KeyValueStore by InMemoryKeyValueStore() {
            override suspend fun put(key: String, value: String) {
                assertTrue("private body" !in value)
                inbox.pin = inbox.pin.copy(topic = "new")
            }
        }
        val notices = LinuxNotifications(delivery, { labels }, fallback = { _, _ -> error("obsolete") },
            order = LinuxReplyOrder(inbox, store)) { prefs }
        notices.post(reply.copy(body = "private body", replyRowId = 7), owner, true, inbox.pin)
        assertEquals(0, delivery.added)
    }

    @Test
    fun aRevokedLiveOwnerDoesNotConsumeTheSurvivingPush() = runTest {
        val inbox = Inbox()
        val data = InMemoryKeyValueStore()
        val store = object : KeyValueStore by data {
            override suspend fun put(key: String, value: String) {
                data.put(key, value)
                valid = false
            }
        }
        val notices = LinuxNotifications(delivery, { labels }, order = LinuxReplyOrder(inbox, store)) { prefs }
        val numbered = reply.copy(replyRowId = 103)
        notices.post(numbered, owner)
        assertEquals(0, delivery.added)
        notices.post(numbered, owner.copy(current = { true }), true, inbox.pin)
        assertEquals(1, delivery.added)
    }

    @Test
    fun mixedNumberedAndUnnumberedSourcesDeduplicateWithoutBlockingLaterReplies() = runTest {
        for (numberedIsPush in listOf(false, true)) {
            var nanos = 0L
            val sink = Delivery()
            val notices = LinuxNotifications(sink, { labels }, nowNanos = { nanos }) { prefs }
            val numbered = reply.copy(body = "First", replyPreview = "First", replyRowId = 103)
            val sameUnnumbered = reply.copy(body = "First", replyPreview = "First", replyRowId = null)
            val laterUnnumbered = reply.copy(body = "Second", replyPreview = "Second", replyRowId = null)
            notices.post(numbered, owner, fromPush = numberedIsPush)
            assertEquals(1, sink.added)
            // The same reply from the legacy unnumbered opposite source deduplicates within 15s.
            nanos += 3_000_000_000L
            notices.post(sameUnnumbered, owner, fromPush = !numberedIsPush)
            assertEquals(1, sink.added)
            // A brand-new reply from that legacy unnumbered opposite source still notifies instead of blacking out.
            nanos += 60_000_000_000L
            notices.post(laterUnnumbered, owner, fromPush = !numberedIsPush)
            assertEquals(2, sink.added)
            assertEquals("Second", sink.shown.values.single().body)
            // An unnumbered reply from the ALREADY-numbered source is still dropped while its row is protected.
            notices.post(laterUnnumbered.copy(body = "Downgraded", replyPreview = "Downgraded"), owner, fromPush = numberedIsPush)
            assertEquals(2, sink.added)
        }
    }

    @Test
    fun unnumberedFirstFollowedByNumberedOppositeSourceDoesNotDuplicate() = runTest {
        for (unnumberedIsPush in listOf(true, false)) {
            var nanos = 0L
            val sink = Delivery()
            val notices = LinuxNotifications(sink, { labels }, nowNanos = { nanos }) { prefs }
            val unnumbered = reply.copy(body = "Ready", replyPreview = "Ready", replyRowId = null)
            val numbered = reply.copy(body = "Ready", replyPreview = "Ready", replyRowId = 103)
            notices.post(unnumbered, owner, fromPush = unnumberedIsPush)
            assertEquals(1, sink.added)
            nanos += 2_000_000_000L
            notices.post(numbered, owner, fromPush = !unnumberedIsPush)
            assertEquals(1, sink.added)
            // Row 103 was still recorded, so a late older numbered reply is dropped while a newer identical reply posts.
            notices.post(numbered.copy(body = "Old", replyRowId = 101), owner, fromPush = !unnumberedIsPush)
            assertEquals(1, sink.added)
            notices.post(numbered.copy(replyRowId = 105), owner, fromPush = !unnumberedIsPush)
            assertEquals(2, sink.added)
        }
    }

    @Test
    fun farFutureMarksArePrunedAfterABackwardClockJump() = runTest {
        val store = InMemoryKeyValueStore()
        val inbox = Inbox()
        var now = 200_000L
        val notices = LinuxNotifications(delivery, { labels }, order = LinuxReplyOrder(inbox, store) { now }) { prefs }
        val numbered = reply.copy(replyPreview = "Ready", replyRowId = 103)
        notices.post(numbered, owner, true, inbox.pin)
        assertEquals(1, delivery.added)
        // Clock jumps backward further than HORIZON (87600s); the far-future mark must not stay pinned.
        now = 10_000L
        notices.post(numbered.copy(replyRowId = 101), owner, true, inbox.pin)
        assertEquals(2, delivery.added)
    }

    @Test
    fun focusChangeDuringCommitDropsAndRollsBackMark() = runTest {
        val inbox = Inbox()
        val data = InMemoryKeyValueStore()
        var unfocused = true
        val store = object : KeyValueStore by data {
            override suspend fun put(key: String, value: String) {
                data.put(key, value)
                unfocused = false
            }
        }
        val notices = LinuxNotifications(delivery, { labels }, order = LinuxReplyOrder(inbox, store)) { prefs }
        val numbered = reply.copy(replyPreview = "Ready", replyRowId = 103)
        val posted = notices.post(numbered, owner) { unfocused }
        assertEquals(false, posted)
        assertEquals(0, delivery.added)
        // Because the commit was rolled back, an eligible delivery of row 103 can still notify.
        assertTrue(notices.post(numbered, owner, true, inbox.pin))
        assertEquals(1, delivery.added)
    }

    @Test
    fun liveReplyOrderingUsesPinWithoutReadingCorruptReplayState() = runTest {
        val base = Inbox()
        val corruptReplayInbox = object : PushInbox by base {
            override fun subscription(gatewayUrl: String): PushSubscription = throw PushInboxException()
            override fun pin(gatewayUrl: String): PushSubscription? = base.subscription(gatewayUrl)?.copy(sinceSeconds = null)
        }
        val store = InMemoryKeyValueStore()
        val notices = LinuxNotifications(delivery, { labels }, order = LinuxReplyOrder(corruptReplayInbox, store)) { prefs }
        assertTrue(notices.post(reply.copy(replyPreview = "Ready", replyRowId = 103), owner))
        assertEquals(1, delivery.added)
        assertFalse(notices.post(reply.copy(replyPreview = "Old", replyRowId = 101), owner))
        assertEquals(1, delivery.added)
    }

    @Test
    fun liveNoticeEligibilityChecksWindowFocusAndRegistrationForNumberedRepliesWithoutPreview() {
        var unfocused = true
        var sameRegistration = true
        val numberedNoPreview = reply.copy(replyPreview = null, replyRowId = 103)
        val nonReply = reply.copy(replyPreview = null, replyRowId = null)
        assertTrue(liveNoticeEligible(numberedNoPreview, { unfocused }) { sameRegistration })
        sameRegistration = false
        assertFalse(liveNoticeEligible(numberedNoPreview, { unfocused }) { sameRegistration })
        assertTrue(liveNoticeEligible(nonReply, { unfocused }) { sameRegistration })
        sameRegistration = true
        unfocused = false
        assertFalse(liveNoticeEligible(numberedNoPreview, { unfocused }) { sameRegistration })
        assertFalse(liveNoticeEligible(nonReply, { unfocused }) { sameRegistration })
    }

    @Test
    fun repeatedNoticesUpdateOneScopedIdWithFreshActions() = runTest {
        notifications.post(reply, owner)
        val id = delivery.shown.keys.single()
        val first = delivery.shown.getValue(id)
        notifications.post(reply.copy(body = "updated"), owner)
        assertEquals(setOf(id), delivery.shown.keys)
        assertEquals("updated", delivery.shown.getValue(id).body)
        notifications.action(id, first.defaultAction)
        assertEquals(0, opened)
        notifications.action(id, delivery.shown.getValue(id).defaultAction)
        assertEquals(1, opened)
        notifications.action(id, first.defaultAction)
        assertEquals(1, opened)
    }

    @Test
    fun liveAndPushRepliesPostOnceInEitherOrder() = runTest {
        val reply = reply.copy(replyPreview = "Ready")
        for (pushFirst in listOf(false, true)) {
            val sink = Delivery()
            val notices = LinuxNotifications(sink, actionLabels = { labels }) { prefs }
            val live = owner.copy(profile = "default")
            val push = owner.copy(profile = null)
            notices.post(reply, if (pushFirst) push else live, fromPush = pushFirst)
            notices.post(reply, if (pushFirst) live else push, fromPush = !pushFirst)
            assertEquals(1, sink.added)
            assertEquals(1, sink.shown.size)
        }
    }

    @Test
    fun outcomePreviewsStillPairAcrossRoutesEvenWhenPushOnlyHasTheOpening() = runTest {
        val start = ChatState(storedSessionId = "s1", running = true)
        val words = NoticeWords("failed", "reply", "in", "approval", "question", "you")
        val opening = "Checking.\n\n" + "Progress. ".repeat(30)
        val result = "All checks passed."
        val text = "$opening\n\n$result\n\n::preview{file=\"/tmp/report.html\"}"
        val done = start.copy(running = false, messages = listOf(ChatMessage.Assistant("a", text, outcome = TurnOutcome.Complete)))
        val live = noticesFor(start, done, false, prefs, mutableSetOf(), words).single()
        val message = PushMessage("p", 100, PushMessage.BOT_MESSAGE, bot = "work", session = "s1", text = text)
        val push = desktopPushNotice(message, { true })!!.notice
        val clipped = desktopPushNotice(message.copy(text = "Checking."), { true })!!.notice
        assertEquals(result, live.body)
        assertEquals(result, push.body)
        assertEquals("Checking.", clipped.body)
        for (other in listOf(push, clipped)) {
            for (pushFirst in listOf(false, true)) {
                val sink = Delivery()
                val notices = LinuxNotifications(sink, actionLabels = { labels }) { prefs }
                notices.post(if (pushFirst) other else live, owner, fromPush = pushFirst)
                notices.post(if (pushFirst) live else other, owner, fromPush = !pushFirst)
                assertEquals(1, sink.added)
                assertEquals(if (pushFirst) other.body else result, sink.shown.values.single().body)
            }
        }
        // Distinct openings with a common conclusion must not become a new false match.
        notifications.post(live, owner)
        val different = desktopPushNotice(message.copy(id = "p2", text = "Other $text"), { true })!!.notice
        notifications.post(different, owner, fromPush = true)
        assertEquals(2, delivery.added)
        notifications.post(push, owner, fromPush = true)
        assertEquals(2, delivery.added)
        val later = desktopPushNotice(message.copy(id = "p3", text = "$opening\n\nDeployment deferred."), { true })!!.notice
        notifications.post(later, owner, fromPush = true)
        assertEquals(3, delivery.added)
        assertEquals("Deployment deferred.", delivery.shown.values.single().body)
    }

    @Test
    fun distinctOwnersAndUnpairedOrLaterRepliesStillPost() = runTest {
        var nanos = 0L
        val notices = LinuxNotifications(delivery, actionLabels = { labels }, nowNanos = { nanos }) { prefs }
        val reply = reply.copy(replyPreview = "Ready")
        notices.post(reply, owner, fromPush = true)
        notices.post(reply, owner, fromPush = true)
        notices.post(reply.copy(sessionId = "another"), owner)
        notices.post(reply, owner.copy(profile = "another"))
        notices.post(reply, owner.copy(gateway = "https://elsewhere.invalid"))
        notices.post(reply.copy(replyPreview = "Different reply"), owner)
        assertEquals(6, delivery.added)
        nanos += 16_000_000_000L
        notices.post(reply, owner)
        assertEquals(7, delivery.added)
    }

    @Test
    fun gatewayAndProfileAndSessionAreSeparateOwners() = runTest {
        notifications.post(reply, owner)
        val first = delivery.shown.keys.single()
        notifications.post(reply, owner.copy(profile = "other"))
        notifications.post(reply, owner.copy(gateway = "https://elsewhere.invalid"))
        notifications.post(reply.copy(sessionId = "s2"), owner)
        assertEquals(4, delivery.shown.size)
        assertTrue(delivery.shown.keys.all { it.matches(Regex("kyllene-[a-f0-9]{64}")) })
        assertNotEquals(first, delivery.shown.keys.last())
        assertEquals(reply.body, delivery.shown.getValue(first).body)
    }

    @Test
    fun obsoleteSourceCannotPostOrActivateEvenBeforeReconcile() = runTest {
        notifications.post(reply, owner)
        val (id, notice) = delivery.shown.entries.single()
        valid = false
        notifications.action(id, notice.defaultAction)
        notifications.post(reply, owner)
        assertEquals(0, opened)
        assertTrue(delivery.shown.isEmpty())
    }

    @Test
    fun approvalCanOnlyBeAnsweredOnce() = runTest {
        val approval = InputRequest.Approval("q1", "echo hello", "Run command", null, listOf(ApprovalChoice.Once, ApprovalChoice.Deny))
        notifications.post(reply.copy(request = approval), owner)
        val (id, notice) = delivery.shown.entries.single()
        assertEquals(listOf("Approve", "Deny"), notice.buttons.map { it.first })
        notifications.action(id, notice.buttons.first().second)
        notifications.action(id, notice.buttons.last().second)
        assertEquals(listOf(ApprovalChoice.Once), answers)
        assertEquals(0, opened)
        assertTrue(delivery.shown.isEmpty())
    }

    @Test
    fun denyingAnApprovalDoesNotOpenItsSource() = runTest {
        val request = InputRequest.Approval("deny", "example", "Run command", null, listOf(ApprovalChoice.Once, ApprovalChoice.Deny))
        notifications.post(reply.copy(request = request), owner)
        val (id, notice) = delivery.shown.entries.single()
        notifications.action(id, notice.buttons.last().second)
        notifications.action(id, notice.buttons.last().second)
        assertEquals(listOf(ApprovalChoice.Deny), answers)
        assertEquals(0, opened)
        assertTrue(delivery.shown.isEmpty())
    }

    @Test
    fun deliveryAndOwnerExpiryDoNotOpenTheSource() = runTest {
        notifications.post(reply, owner)
        assertEquals(0, opened)
        valid = false
        notifications.reconcile()
        assertEquals(0, opened)
        assertTrue(delivery.shown.isEmpty())
    }

    @Test
    fun approvalButtonsUseTheCurrentApplicationLanguage() = runTest {
        val approval = InputRequest.Approval("q1", "echo hello", "Run command", null, listOf(ApprovalChoice.Once, ApprovalChoice.Deny))
        labels = "Einmal freigeben" to "Ablehnen"
        notifications.post(reply.copy(request = approval), owner)
        assertEquals(listOf(labels.first, labels.second), delivery.shown.values.single().buttons.map { it.first })
    }

    @Test
    fun disablingPreferencesWithdrawsAndRejectsQueuedActions() = runTest {
        notifications.post(reply, owner)
        val (id, notice) = delivery.shown.entries.single()
        prefs = prefs.copy(notifyReplies = false)
        notifications.action(id, notice.defaultAction)
        assertEquals(0, opened)
        assertTrue(delivery.shown.isEmpty())
        notifications.post(reply, owner)
        assertTrue(delivery.shown.isEmpty())
    }

    @Test
    fun pushNoticesWithoutTheReplyPreferenceStillPostAndOpen() = runTest {
        prefs = prefs.copy(notifyReplies = false)
        notifications.post(reply, owner.copy(usesReplyPreference = false))
        val (id, notice) = delivery.shown.entries.single()
        notifications.reconcile()
        notifications.action(id, notice.defaultAction)
        assertEquals(1, opened)
    }

    @Test
    fun reconcileAndCloseWithdrawOwnedNotices() = runTest {
        notifications.post(reply, owner)
        valid = false
        notifications.reconcile()
        assertTrue(delivery.shown.isEmpty())
        valid = true
        notifications.post(reply, owner)
        notifications.close()
        notifications.post(reply, owner)
        assertTrue(delivery.shown.isEmpty())
        assertEquals(2, delivery.removed.size)
    }

    @Test
    fun identityReplacementDoesNotReviveWhenProfileReturnsToItsOriginalName() = runTest {
        val original = Any()
        var active = original
        val captured = owner.copy(current = { active === original })
        notifications.post(reply, captured)
        val (id, notice) = delivery.shown.entries.single()
        active = Any() // Another profile's chat.
        active = Any() // A newly opened chat in the original profile.
        notifications.post(reply, captured) // Delayed producer from the original source.
        notifications.action(id, notice.defaultAction)
        assertEquals(0, opened)
        assertTrue(delivery.shown.isEmpty())
    }

    @Test
    fun answeredRequestsWithdrawWithoutSendingAnAnswer() = runTest {
        val approval = InputRequest.Approval("q1", "echo hello", "Run command", null, listOf(ApprovalChoice.Once, ApprovalChoice.Deny))
        notifications.post(reply.copy(request = approval), owner)
        val (id, notice) = delivery.shown.entries.single()
        valid = false // The exact request is no longer pending in the source.
        notifications.reconcile()
        notifications.action(id, notice.buttons.first().second)
        assertTrue(answers.isEmpty())
        assertTrue(delivery.shown.isEmpty())
    }

    @Test
    fun nullAndEmptyProfileCannotCollideAndRetainedNoticesAreBounded() = runTest {
        notifications.post(reply, owner.copy(profile = null))
        notifications.post(reply, owner.copy(profile = ""))
        assertEquals(2, delivery.shown.size)
        repeat(40) { notifications.post(reply.copy(sessionId = "s$it"), owner) }
        assertEquals(32, delivery.shown.size)
        notifications.close()
        assertTrue(delivery.shown.isEmpty())
    }

    @Test
    fun delayedFailureCannotWithdrawAReplacementWithTheSameId() = runTest {
        var fallback = 0
        val notices = LinuxNotifications(delivery, actionLabels = { labels }, fallback = { _, _ -> fallback++ }) { prefs }
        notices.post(reply, owner)
        val id = delivery.shown.keys.single()
        val first = delivery.shown.getValue(id)
        notices.post(reply.copy(body = "Replacement"), owner)
        val replacement = delivery.shown.getValue(id)
        notices.failed(id, first.defaultAction)
        assertEquals(replacement, delivery.shown.getValue(id))
        assertTrue(delivery.removed.isEmpty())
        assertEquals(0, fallback)
        notices.action(id, replacement.defaultAction)
        assertEquals(1, opened)
    }

    @Test
    fun failedDeliveryFallsBackOnlyWhileItsExactSourceIsStillCurrent() = runTest {
        var fallback = 0
        val notices = LinuxNotifications(delivery, actionLabels = { labels }, fallback = { _, captured -> if (captured.current()) fallback++ }) { prefs }
        notices.post(reply, owner)
        val (firstId, first) = delivery.shown.entries.single()
        notices.failed(firstId, first.defaultAction)
        assertEquals(1, fallback)
        notices.post(reply, owner)
        val id = delivery.shown.keys.single()
        val notice = delivery.shown.getValue(id)
        valid = false
        notices.failed(id, notice.defaultAction)
        assertEquals(1, fallback)
    }
}
