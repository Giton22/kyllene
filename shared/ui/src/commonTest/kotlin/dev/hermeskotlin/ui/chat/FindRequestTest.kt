package dev.hermeskotlin.ui.chat

import dev.hermeskotlin.core.chat.ChatMessage
import dev.hermeskotlin.core.chat.ChatState
import dev.hermeskotlin.core.sessions.SessionSummary
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FindRequestTest {

    // Found by what was said in them: the gateway names whose message matched.
    private val found = listOf(SessionSummary("s1", title = "Ethics reading", role = "user"), SessionSummary("s2", title = "Stats", role = "assistant"))

    @Test
    fun aChatTheSearchFoundOpensWithFindOnItsWords() {
        val request = assertNotNull(searchFindRequest("  utilitarian  ", found, "s2"))
        assertEquals("s2", request.sessionId)
        assertEquals("utilitarian", request.query)
    }

    @Test
    fun aChatOpenedWithoutASearchOrNotAmongItsResultsOpensAsUsual() {
        assertNull(searchFindRequest(null, null, "s1"))
        assertNull(searchFindRequest("   ", found, "s1"))
        assertNull(searchFindRequest("utilitarian", found, "s9"))
        // Words typed since the results came hold no results of their own: searchedFor is still the old words.
        assertNull(searchFindRequest("utilitarian", null, "s1"))
    }

    /** Found by its id or its title, not by anything said in it: Find would show nothing and load the chat whole for it. */
    @Test
    fun aChatFoundByItsIdOrTitleOpensAsUsual() {
        val byId = listOf(SessionSummary("a1b2c3", snippet = "Session ID: a1b2c3"))
        assertNull(searchFindRequest("a1b2", byId, "a1b2c3"))
        val byTitle = listOf(SessionSummary("s3", title = "Ethics", snippet = "Session title matched: ethics"))
        assertNull(searchFindRequest("ethics", byTitle, "s3"))
        // Found in a tool's output, which Find doesn't look through.
        val inTool = listOf(SessionSummary("s4", snippet = "exit code 0", role = "tool"))
        assertNull(searchFindRequest("exit code", inTool, "s4"))
    }

    @Test
    fun findLoadsTheWholeChatOnlyForTwoCharactersOrMore() {
        assertFalse(findLoadsWholeChat("a"))
        assertFalse(findLoadsWholeChat(" a "))
        assertTrue(findLoadsWholeChat("ab"))
    }

    @Test
    fun aRequestOpensTheBarOnceAndOnlyInItsOwnChat() {
        val menu = FindRequest("s1")
        assertTrue(takesFindRequest(menu, taken = null, openId = "s1"))
        assertFalse(takesFindRequest(menu, taken = menu, openId = "s1"))
        // A search result's chat still opening: the request waits for it.
        val result = FindRequest("s2", "utilitarian")
        assertFalse(takesFindRequest(result, taken = menu, openId = "s1"))
        assertTrue(takesFindRequest(result, taken = menu, openId = "s2"))
        assertFalse(takesFindRequest(null, taken = null, openId = "s1"))
    }

    @Test
    fun aResultsRequestIsDroppedWhenAnotherChatOpensInstead() {
        val result = FindRequest("s2", "utilitarian")
        assertTrue(keepsFindRequest(result, askedFor = "s2"))
        // A notification asked for another chat meanwhile, or New chat for a new one.
        assertFalse(keepsFindRequest(result, askedFor = "s7"))
        assertFalse(keepsFindRequest(result, askedFor = null))
        // The menu's request is for whichever chat is open.
        assertTrue(keepsFindRequest(FindRequest(), askedFor = "s7"))
    }

    @Test
    fun theSameWordsAskedAgainOpenTheBarAgain() {
        val first = FindRequest("s1", "utilitarian")
        val again = FindRequest("s1", "utilitarian")
        assertTrue(takesFindRequest(again, taken = first, openId = "s1"))
    }

    @Test
    fun wordsNotSaidTogetherAreFoundWhereEveryOneIs() {
        val messages = listOf(
            ChatMessage.User("u1", "What did Mill say about rule utilitarianism?"),
            ChatMessage.User("u2", "Rule of thumb"),
            ChatMessage.User("u3", "utilitarianism and the rule against lying"),
        )
        // Together where they are together; every word where they aren't; none for a word that's nowhere.
        assertEquals(listOf(0), findMatches(messages, "rule utilitarianism", everyWord = true))
        assertEquals(listOf(0, 2), findMatches(messages, "utilitarianism rule", everyWord = true))
        assertEquals(emptyList(), findMatches(messages, "rule kant", everyWord = true))
        assertEquals(listOf(0, 1, 2), findMatches(messages, "rule", everyWord = true))
        // Typed into the bar (Ctrl+F, the chat's options): the words as typed, as Desktop finds them.
        assertEquals(emptyList(), findMatches(messages, "utilitarianism rule"))
    }

    @Test
    fun findLoadsOlderPagesOnlyWhenThereAreSomeAndNotOnASavedCopy() {
        assertTrue(wantsWholeChat(ChatState(olderMessages = true)))
        assertFalse(wantsWholeChat(ChatState(olderMessages = false)))
        assertFalse(wantsWholeChat(ChatState(olderMessages = true, savedCopyAt = 1_700_000_000_000)))
    }
}
