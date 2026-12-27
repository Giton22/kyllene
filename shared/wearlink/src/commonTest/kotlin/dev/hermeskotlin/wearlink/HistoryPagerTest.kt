package dev.hermeskotlin.wearlink

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class HistoryPagerTest {
    private val owner = WatchScope("https://gateway.example", "work")
    private fun request(id: String = "first", offset: Int = 0) = HistoryRequest(id, owner, owner, "saved", offset = offset)
    private fun row(id: String, text: String = id) = HistoryMessage(id, "assistant", text)

    @Test
    fun ignoresLateResponseAfterSwitchAndKeepsChronologicalPagesWithoutDuplicates() {
        val pager = HistoryPager()
        val first = request()
        pager.begin(first)
        assertTrue(pager.accept(HistoryPage(first, "saved", listOf(row("2"), row("3")), 20)))
        val older = request("older", 20)
        pager.begin(older)
        assertTrue(pager.accept(HistoryPage(older, "saved", listOf(row("1"), row("2")), null)))
        assertEquals(listOf("1", "2", "3"), pager.page!!.messages.map { it.id })
        val next = request("next", 20).copy(scope = owner.copy(profile = "other"))
        pager.begin(next)
        assertFalse(pager.accept(HistoryPage(first, "saved", listOf(row("private")))))
        assertTrue(pager.page!!.messages.isEmpty())
    }

    @Test
    fun errorsEndLoadingAndKeepEarlierRowsButNewBotTipNeedsRefresh() {
        val pager = HistoryPager()
        val first = request()
        pager.begin(first)
        pager.accept(HistoryPage(first, "saved", listOf(row("1")), 20))
        val older = request("older", 20)
        pager.begin(older)
        pager.accept(HistoryPage(older, error = "Offline"))
        assertFalse(pager.loading)
        assertEquals(listOf(row("1")), pager.page!!.messages)
        assertEquals(20, pager.page!!.nextOffset)
        pager.begin(older)
        pager.accept(HistoryPage(older, "new-tip", listOf(row("new"))))
        assertTrue(pager.page!!.messages.isEmpty())
        assertTrue(pager.page!!.error != null)
    }

    @Test
    fun resetAndRoundTripCannotRestoreAnotherOwnersPendingPage() {
        val pager = HistoryPager()
        val pending = request()
        pager.begin(pending)
        pager.reset()
        assertFalse(pager.accept(HistoryPage(pending, "saved", listOf(row("private")))))
        assertFalse(pager.loading)
        val page = HistoryPage(pending, "saved", listOf(row("1", "\r\n```code```" + "word".repeat(3000))))
        assertEquals(page, WearJson.decode<HistoryPage>(WearJson.encode(page)))
    }
    @Test
    fun adoptedConversationClearsLoadedAndPendingHistoryButUnchangedSelectionDoesNot() {
        val pager = HistoryPager()
        val first = request()
        pager.begin(first)
        pager.accept(HistoryPage(first, "saved", listOf(row("private")), 20))
        assertFalse(pager.select(owner, "saved", null))
        assertEquals(1, pager.page!!.messages.size)
        val older = request("older", 20)
        pager.begin(older)
        assertTrue(pager.select(owner, "new-chat", null))
        assertEquals(null, pager.page)
        assertFalse(pager.loading)
        assertFalse(pager.accept(HistoryPage(older, "saved", listOf(row("late")))))
        pager.begin(first)
        pager.accept(HistoryPage(first, "saved", listOf(row("old-profile"))))
        assertTrue(pager.select(owner.copy(profile = "other"), "saved", null))
        assertEquals(null, pager.page)
    }

    @Test
    fun localizedFailureKeepsOlderWireTextAndDoesNotOutliveALegacyError() {
        val pager = HistoryPager()
        val first = request()
        pager.begin(first)
        pager.accept(HistoryPage(first, "saved", listOf(row("old"))))

        val refresh = request("refresh")
        val error = HistoryPage(refresh, HistoryFailure.GatewayTimeout)
        val wire = WearJson.encode(error)
        assertEquals(error, WearJson.decode<HistoryPage>(wire))
        assertTrue(wire.decodeToString().contains(HistoryFailure.GatewayTimeout.fallback))
        val futureWire = wire.decodeToString().replace(HistoryFailure.GatewayTimeout.name, "FutureReason").encodeToByteArray()
        val futurePage = WearJson.decode<HistoryPage>(futureWire)!!
        assertEquals(null, futurePage.failure)
        assertEquals(error.error, futurePage.error)
        pager.begin(refresh)
        pager.accept(error)
        assertEquals(HistoryFailure.GatewayTimeout, pager.page!!.failure)
        assertEquals(listOf(row("old")), pager.page!!.messages)

        val retry = request("retry")
        pager.begin(retry)
        pager.accept(HistoryPage(retry, error = "Offline"))
        assertEquals("Offline", pager.page!!.error)
        assertEquals(null, pager.page!!.failure)
    }

    @Test
    fun aNewVisitReloadsCachedHistoryWhileReconnectKeepsIt() {
        val pager = HistoryPager()
        val first = request()
        pager.begin(first)
        pager.accept(HistoryPage(first, "saved", listOf(row("old")), 20))
        assertFalse(pager.page.shouldLoadHistory(onEntry = false))
        assertTrue(pager.page.shouldLoadHistory(onEntry = true))

        val emptyError = HistoryPage(first, error = "Offline")
        assertTrue(emptyError.shouldLoadHistory(onEntry = false))
        assertFalse(HistoryPage(first).shouldLoadHistory(onEntry = false))

        val older = request("older", 20)
        pager.begin(older)
        pager.cancelPending()
        assertFalse(pager.accept(HistoryPage(older, "saved", listOf(row("late")))))
        assertEquals(listOf(row("old")), pager.page!!.messages)
    }

    @Test
    fun aRefreshKeepsTheTranscriptUntilAReplacementArrives() {
        val pager = HistoryPager()
        val first = request()
        pager.begin(first)
        pager.accept(HistoryPage(first, "saved", listOf(row("old")), 20))
        val refresh = request("refresh")
        pager.begin(refresh)
        assertEquals(listOf(row("old")), pager.page!!.messages)
        pager.accept(HistoryPage(refresh, error = "Offline"))
        assertEquals(listOf(row("old")), pager.page!!.messages)
        val retry = request("retry")
        pager.begin(retry)
        pager.accept(HistoryPage(retry, "saved", listOf(row("new"))))
        assertEquals(listOf(row("new")), pager.page!!.messages)
    }

    @Test
    fun aBotThreadKeepsAnOlderRootWhenTheFirstReplyAdoptsTheStoredChatId() {
        val pager = HistoryPager()
        val first = request().copy(chatId = null, botProfile = "work")
        val root = row("10").copy(replyThreadRow = 10, replyThreadCount = 1)
        val reply = row("12").copy(replyThreadRow = 12, replyThreadRoot = 10)
        pager.begin(first)
        assertTrue(pager.accept(HistoryPage(first, "canonical", listOf(root, reply))))
        pager.openThread = 10

        assertFalse(pager.select(owner, "canonical", "work"))
        val refresh = first.copy(requestId = "refresh", chatId = "canonical")
        pager.begin(refresh)
        val earlier = row("11").copy(replyThreadRow = 11, replyThreadRoot = 10)
        assertTrue(pager.accept(HistoryPage(refresh, "canonical", listOf(earlier, reply))))
        assertEquals(listOf("10", "11", "12"), pager.page!!.messages.map { it.id })

        assertTrue(pager.select(owner.copy(profile = "other"), null, "other"))
        assertEquals(null, pager.openThread)
        assertEquals(null, pager.page)
    }

}
