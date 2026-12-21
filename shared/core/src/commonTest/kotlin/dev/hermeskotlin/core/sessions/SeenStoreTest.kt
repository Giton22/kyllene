package dev.hermeskotlin.core.sessions

import dev.hermeskotlin.core.gateway.GatewayUrl
import dev.hermeskotlin.core.storage.InMemoryKeyValueStore
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SeenStoreTest {

    private fun sharedRow(read: String, unread: Boolean = false) = dev.hermeskotlin.core.network.HermesJson.decodeFromString(
        SessionSummary.serializer(), """{"id":"s1","last_active":1300.0,"last_read_at":$read,"unread":$unread}""",
    )

    @Test
    fun readingElsewhereOutranksAnOlderLocalBookmark() {
        val seen = SeenChats(since = 1000.0)
        assertFalse(seen.isUnread(sharedRow("1500.0")))
        assertNull(seen.readUpTo(sharedRow("1500.0")))
    }

    @Test
    fun aSharedUnreadBoundaryOutranksAnOlderLocalLook() {
        val seen = SeenChats(since = 1000.0, chats = mapOf("s1" to 1100.0))
        assertTrue(seen.isUnread(sharedRow("1200.0", unread = true)))
        assertEquals(1200.0, seen.readUpTo(sharedRow("1200.0", unread = true)))
        // Never looked at here: tracking's start is no read.
        assertTrue(SeenChats(since = 1400.0).isUnread(sharedRow("1200.0", unread = true)))
    }

    @Test
    fun readingHereClearsAChatBeforeTheGatewaysWatermarkCatchesUp() {
        // Read to the end here after its last activity, while the list still has the old watermark (or the write failed).
        val seen = SeenChats(since = 1000.0, chats = mapOf("s1" to 1300.0))
        assertFalse(seen.isUnread(sharedRow("1200.0", unread = true)))
        assertNull(seen.readUpTo(sharedRow("1200.0", unread = true)))
        // Something new since that look is new again.
        assertTrue(seen.isUnread(sharedRow("1200.0", unread = true).copy(lastActive = 1350.0)))
    }

    @Test
    fun anExplicitSharedUnreadDoesNotBecomeAnInventedEpochBoundary() {
        val seen = SeenChats(since = 1000.0, chats = mapOf("s1" to 1400.0))
        assertTrue(seen.isUnread(sharedRow("0", unread = true)))
        assertEquals(1400.0, seen.readUpTo(sharedRow("0", unread = true)))
    }

    @Test
    fun untrackedAndInvalidSharedTimesUseTheLocalFallback() {
        val seen = SeenChats(since = 1000.0, chats = mapOf("s1" to 1200.0))
        for (read in listOf("null", "-1")) assertEquals(1200.0, seen.readUpTo(sharedRow(read)))
        assertEquals(1200.0, seen.readUpTo(SessionSummary("s1", lastActive = 1300.0)))
    }

    private val home = GatewayUrl.parse("https://hermes.example.ts.net")
    private var clock = 1_000.0

    private fun session(id: String, at: Double, active: Boolean = false) = SessionSummary(id, lastActive = at, isActive = active)

    @Test
    fun historyFromBeforeTrackingStartedIsRead() = runTest {
        val seen = SeenStore(InMemoryKeyValueStore()) { clock }.seen(home).first()

        assertFalse(seen.isUnread(session("old", at = 900.0)))
        assertTrue(seen.isUnread(session("new", at = 1_100.0)))
    }

    @Test
    fun readUpToIsWhereTheUserLastLookedAndOnlyWhenSomethingIsNew() = runTest {
        val store = SeenStore(InMemoryKeyValueStore()) { clock }
        store.markSeen(home, session("s1", at = 1_200.0))
        val seen = store.seen(home).first()

        assertEquals(1_200.0, seen.readUpTo(session("s1", at = 1_300.0)))
        assertNull(seen.readUpTo(session("s1", at = 1_200.0)))
        // Never opened on this phone: everything since tracking started is new.
        assertEquals(1_000.0, seen.readUpTo(session("s2", at = 1_100.0)))
    }

    @Test
    fun aChatIsReadUntilItHasNewActivity() = runTest {
        val store = SeenStore(InMemoryKeyValueStore()) { clock }
        store.markSeen(home, session("s1", at = 1_200.0))

        assertFalse(store.seen(home).first().isUnread(session("s1", at = 1_200.0)))
        assertTrue(store.seen(home).first().isUnread(session("s1", at = 1_300.0)))
    }

    @Test
    fun aChatTheGatewayStillCallsActiveCanHaveAnUnreadReply() = runTest {
        val seen = SeenStore(InMemoryKeyValueStore()) { clock }.seen(home).first()

        assertTrue(seen.isUnread(session("s1", at = 1_500.0, active = true)))
    }

    @Test
    fun whatWasSeenSurvivesARestart() = runTest {
        val disk = InMemoryKeyValueStore()
        SeenStore(disk) { clock }.markSeen(home, session("s1", at = 1_200.0))
        clock = 5_000.0

        val seen = SeenStore(disk) { clock }.seen(home).first()

        assertFalse(seen.isUnread(session("s1", at = 1_200.0)))
        // The baseline is the first launch's, not this one's.
        assertTrue(seen.isUnread(session("s2", at = 1_300.0)))
    }

    @Test
    fun aChatOpenedFromOutsideTheListGetsTheSameLastLookAsFromTheList() = runTest {
        val store = SeenStore(InMemoryKeyValueStore()) { clock }
        store.markSeen(home, session("s1", at = 1_200.0))
        val inList = session("s1", at = 1_500.0)

        // A notification has only the chat's id, not its summary: same answer as the list's.
        assertEquals(store.seen(home).first().readUpTo(inList), store.lastLook(home, "s1"))
        assertEquals(1_200.0, store.lastLook(home, "s1"))
    }

    @Test
    fun aChatNeverOpenedHereWasLastLookedAtWhenTrackingBegan() = runTest {
        val store = SeenStore(InMemoryKeyValueStore()) { clock }

        assertEquals(1_000.0, store.lastLook(home, "never-opened"))
    }

    @Test
    fun eachProfileKeepsItsOwnLastLook() = runTest {
        val store = SeenStore(InMemoryKeyValueStore()) { clock }
        store.markSeen(home, session("s1", at = 1_200.0), profile = "scribe")

        assertEquals(1_200.0, store.lastLook(home, "s1", profile = "scribe"))
        assertEquals(1_000.0, store.lastLook(home, "s1"))
    }

    @Test
    fun leavingTheAppOnAChatRecordsWhatWasOnScreenAsRead() = runTest {
        val store = SeenStore(InMemoryKeyValueStore()) { clock }
        store.markLooked(home, "s1", at = 1_300.0)

        assertEquals(1_300.0, store.lastLook(home, "s1"))
        // The reply that comes in afterwards is new.
        assertTrue(store.seen(home).first().isUnread(session("s1", at = 1_400.0)))
    }

    @Test
    fun aLastLookNeverMovesBack() = runTest {
        val store = SeenStore(InMemoryKeyValueStore()) { clock }
        store.markLooked(home, "s1", at = 1_300.0)
        store.markLooked(home, "s1", at = 1_100.0)

        assertEquals(1_300.0, store.lastLook(home, "s1"))
    }

    private fun from(source: String?, id: String, at: Double, unread: Boolean = false) =
        SessionSummary(id, source = source, lastActive = at, unread = unread)

    @Test
    fun aChatFromOutsideTheGatewaysClientsIsReadWhereItCameIn() = runTest {
        val seen = SeenStore(InMemoryKeyValueStore()) { clock }.seen(home).first()

        assertFalse(seen.isUnread(from("telegram", "tg", at = 1_100.0)))
        // A plugin's bridge with a source id of its own is outside too.
        assertFalse(seen.isUnread(from("my-discord-bridge", "bridge", at = 1_100.0)))
        assertNull(seen.readUpTo(from("telegram", "tg", at = 1_100.0)))
        // Herald's and Desktop's own chats, and rows without a source, still get their replies marked.
        assertTrue(seen.isUnread(from("desktop", "app", at = 1_100.0)))
        assertTrue(seen.isUnread(from("cli", "cli", at = 1_100.0)))
        assertTrue(seen.isUnread(from(null, "legacy", at = 1_100.0)))
    }

    @Test
    fun theGatewaysUnreadFlagRemainsUntilItConfirmsTheRead() = runTest {
        val store = SeenStore(InMemoryKeyValueStore()) { clock }
        val flagged = from("telegram", "tg", at = 1_100.0, unread = true)

        assertTrue(store.seen(home).first().isUnread(flagged))
        assertEquals(1_000.0, store.seen(home).first().readUpTo(flagged))

        store.markSeen(home, flagged)

        // A local look must not override a shared unread flag; the next gateway refresh confirms a read.
        assertTrue(store.seen(home).first().isUnread(flagged))
        assertTrue(store.seen(home).first().isUnread(from("telegram", "tg", at = 1_200.0, unread = true)))
    }

    @Test
    fun aTurnLeftRunningMarksItsReplyEvenInAMessagingChat() = runTest {
        val disk = InMemoryKeyValueStore()
        val store = SeenStore(disk) { clock }
        store.markLooked(home, "tg", at = 1_100.0, running = true)

        // The reply lands after the user left, and stays new across a restart.
        assertTrue(SeenStore(disk) { clock }.seen(home).first().isUnread(from("telegram", "tg", at = 1_150.0)))

        // Looking at it again, with no turn running, ends that.
        store.markLooked(home, "tg", at = 1_150.0)
        assertFalse(store.seen(home).first().isUnread(from("telegram", "tg", at = 1_300.0)))
    }

    @Test
    fun leavingAfterTheTurnEndedClearsTheRunningMarkEvenWithoutNewMessages() = runTest {
        val store = SeenStore(InMemoryKeyValueStore()) { clock }
        store.markLooked(home, "tg", at = 1_100.0, running = true)
        store.markLooked(home, "tg", at = 1_100.0)

        assertFalse(store.seen(home).first().isUnread(from("telegram", "tg", at = 1_300.0)))
    }

    @Test
    fun markingAReadChatUnreadLastsUntilItIsReadAgain() = runTest {
        val store = SeenStore(InMemoryKeyValueStore()) { clock }
        val read = session("s1", at = 1_200.0)
        store.markSeen(home, read)

        store.markUnread(home, "s1", readAt = null)
        assertTrue(store.seen(home).first().isUnread(read))
        // Leaving it without reading it to its end doesn't end the mark.
        store.markLooked(home, "s1", at = 1_200.0, read = false)
        assertTrue(store.seen(home).first().isUnread(read))

        // Read again to the same end it had.
        store.markLooked(home, "s1", at = 1_200.0)
        assertFalse(store.seen(home).first().isUnread(read))

        // Mark read.
        store.markUnread(home, "s1", readAt = null)
        store.markSeen(home, read)
        assertFalse(store.seen(home).first().isUnread(read))
        // A row with no times to record is marked read too.
        store.markUnread(home, "s2", readAt = null)
        store.markSeen(home, SessionSummary("s2"))
        assertFalse(store.seen(home).first().isUnread(SessionSummary("s2")))
    }

    @Test
    fun aMarkUnreadLastsUntilAnotherClientReadsTheChat() = runTest {
        val store = SeenStore(InMemoryKeyValueStore()) { clock }
        store.markLooked(home, "s1", at = 1_400.0)
        store.markUnread(home, "s1", readAt = 1_200.0)
        val seen = store.seen(home).first()

        // A list read before the gateway took the mark, or one that ignores it, or that marks it with zero.
        assertTrue(seen.isUnread(sharedRow("1200.0")))
        assertTrue(seen.isUnread(sharedRow("1100.0")))
        assertTrue(seen.isUnread(sharedRow("0")))
        // Read in another client since: the gateway's watermark moved past the mark.
        assertFalse(seen.isUnread(sharedRow("1500.0")))
        // A gateway that keeps no watermark.
        assertTrue(seen.isUnread(SessionSummary("s1", lastActive = 1_300.0)))
    }

    @Test
    fun aMarkMadeWithoutAWatermarkEndsWithTheFirstRead() = runTest {
        val store = SeenStore(InMemoryKeyValueStore()) { clock }
        store.markLooked(home, "s1", at = 1_400.0)
        store.markUnread(home, "s1", readAt = null)
        val seen = store.seen(home).first()

        assertTrue(seen.isUnread(SessionSummary("s1", lastActive = 1_300.0)))
        assertFalse(seen.isUnread(sharedRow("1350.0")))
        // The gateway's own mark-unread still says unread.
        assertTrue(seen.isUnread(sharedRow("0", unread = true)))
    }

    @Test
    fun aChatFromOutsideTheGatewaysClientsCanBeMarkedUnread() = runTest {
        val store = SeenStore(InMemoryKeyValueStore()) { clock }
        val telegram = from("telegram", "tg", at = 1_100.0)
        store.markUnread(home, "tg", readAt = null)

        assertTrue(store.seen(home).first().isUnread(telegram))
        assertEquals(1_000.0, store.seen(home).first().readUpTo(telegram))
    }

    @Test
    fun eachProfileKeepsItsOwnMarks() = runTest {
        val store = SeenStore(InMemoryKeyValueStore()) { clock }
        store.markUnread(home, "s1", readAt = null, profile = "scribe")

        assertTrue(store.seen(home, "scribe").first().isUnread(session("s1", at = 900.0)))
        assertFalse(store.seen(home).first().isUnread(session("s1", at = 900.0)))
    }

    @Test
    fun whatWasKeptBeforeMarksExistedStillLoads() = runTest {
        val disk = InMemoryKeyValueStore()
        disk.put("chat.seen.v1.$home", """{"since":500.0,"chats":{"s1":1200.0},"leftRunning":["s1"]}""")
        clock = 5_000.0

        val seen = SeenStore(disk) { clock }.seen(home).first()

        assertEquals(SeenChats(since = 500.0, chats = mapOf("s1" to 1_200.0), leftRunning = setOf("s1")), seen)
    }

    @Test
    fun marksSurviveARestartAndTheLooksLimit() = runTest {
        val disk = InMemoryKeyValueStore()
        val store = SeenStore(disk) { clock }
        store.markUnread(home, "kept", readAt = null)
        // More looks than are remembered, at chats the mark has nothing to do with.
        repeat(301) { store.markLooked(home, "other$it", at = 1_100.0 + it) }

        assertTrue(SeenStore(disk) { clock }.seen(home).first().isUnread(session("kept", at = 900.0)))
    }

    @Test
    fun pastTheLimitTheOldestMarkGoesFirst() = runTest {
        val store = SeenStore(InMemoryKeyValueStore()) { clock }
        repeat(301) { store.markUnread(home, "s$it", readAt = null) }

        val seen = store.seen(home).first()
        assertFalse(seen.isUnread(session("s0", at = 900.0)))
        assertTrue(seen.isUnread(session("s1", at = 900.0)))
        assertTrue(seen.isUnread(session("s300", at = 900.0)))
    }

    @Test
    fun aRefusedMarkPutsTheChatBackAsItWas() = runTest {
        val store = SeenStore(InMemoryKeyValueStore()) { clock }
        store.markLooked(home, "s1", at = 1_200.0, running = true)
        val before = store.seen(home).first()
        val unread = session("s1", at = 1_300.0)

        // Mark read moved the look on; the gateway said no.
        store.markSeen(home, unread)
        store.restore(home, "s1", before)
        assertEquals(before, store.seen(home).first())
        assertTrue(store.seen(home).first().isUnread(unread))

        // Mark unread, said no to.
        store.markUnread(home, "s2", readAt = null)
        store.restore(home, "s2", before)
        assertEquals(before, store.seen(home).first())
    }

    @Test
    fun sourcesOutsideTheGatewaysClients() {
        assertTrue(isExternalSource("telegram"))
        assertTrue(isExternalSource(" Discord "))
        assertTrue(isExternalSource("api_server"))
        assertTrue(isExternalSource("some-plugin"))
        assertFalse(isExternalSource("desktop"))
        assertFalse(isExternalSource("tui"))
        assertFalse(isExternalSource("cron"))
        assertFalse(isExternalSource("unknown"))
        assertFalse(isExternalSource(""))
        assertFalse(isExternalSource(null))
    }
    @Test
    fun aCompressedBotChatAcknowledgesEitherItsStableOrResolvedId() {
        val chat = SessionSummary("stable", source = "local", lastActive = 1300.0)
        val seen = SeenChats(since = 1000.0, chats = mapOf("tip" to 1300.0))
        assertFalse(seen.isUnread(chat, resolvedId = "tip"))
        assertFalse(SeenChats(since = 1000.0, chats = mapOf("stable" to 1300.0)).isUnread(chat, resolvedId = "tip"))
        val left = SeenChats(since = 1000.0, leftRunning = setOf("tip"))
        assertTrue(left.isUnread(chat.copy(source = "telegram"), resolvedId = "tip"))
        // The gateway's older watermark doesn't undo a read here under either id; activity after it does.
        assertFalse(seen.isUnread(chat.copy(lastReadAt = 1200.0), resolvedId = "tip"))
        assertTrue(seen.isUnread(chat.copy(lastReadAt = 1200.0, lastActive = 1400.0), resolvedId = "tip"))
    }

    @Test
    fun leavingWithoutReadingDoesNotRecordALookAndTracksUnconfirmedReadsSeparately() = runTest {
        val store = SeenStore(InMemoryKeyValueStore()) { 1_350.0 }
        store.markLeftRunning(home, "s1", running = false)
        assertTrue(store.seen(home).first().chats.isEmpty())

        store.markLeftRunning(home, "s1", running = true)
        assertTrue("s1" in store.seen(home).first().leftRunning)
        assertTrue(store.seen(home).first().chats.isEmpty())

        store.recordUnconfirmedRead(home, "s1", at = 1_300.0)
        assertEquals(1_300.0, store.seen(home).first().unconfirmedRead["s1"])

        // Confirming an older timestamp does not erase a newer unconfirmed read.
        store.recordUnconfirmedRead(home, "s1", at = 1_400.0)
        store.confirmRead(home, "s1", upTo = 1_300.0)
        assertEquals(1_400.0, store.seen(home).first().unconfirmedRead["s1"])

        // Confirming up to or past the stored timestamp clears it.
        store.confirmRead(home, "s1", upTo = 1_400.0)
        assertNull(store.seen(home).first().unconfirmedRead["s1"])

        // Marking unread clears any pending unconfirmed read; restore puts it back.
        store.recordUnconfirmedRead(home, "s1", at = 1_400.0)
        val before = store.seen(home).first()
        store.markUnread(home, "s1", readAt = 1_200.0)
        assertNull(store.seen(home).first().unconfirmedRead["s1"])
        store.restore(home, "s1", before)
        assertEquals(1_400.0, store.seen(home).first().unconfirmedRead["s1"])
    }

}
