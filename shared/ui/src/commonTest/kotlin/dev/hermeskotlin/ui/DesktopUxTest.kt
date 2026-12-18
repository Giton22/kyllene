package dev.hermeskotlin.ui

import com.composables.icons.lucide.Lucide
import com.composables.icons.lucide.Search
import dev.hermeskotlin.core.bots.MentionQuery
import dev.hermeskotlin.core.chat.ChatMessage
import dev.hermeskotlin.core.chat.completion
import dev.hermeskotlin.core.chat.pathRefQuery
import dev.hermeskotlin.core.projects.PathEntry
import dev.hermeskotlin.core.sessions.SessionSummary
import dev.hermeskotlin.ui.chat.PromptRecall
import dev.hermeskotlin.ui.chat.findMatches
import dev.hermeskotlin.ui.chat.moveHighlight
import dev.hermeskotlin.ui.chat.refChoices
import dev.hermeskotlin.ui.chat.resolveFoundMatch
import dev.hermeskotlin.ui.chat.transcriptMarkdown
import dev.hermeskotlin.ui.components.PaletteItem
import dev.hermeskotlin.ui.components.paletteHighlightRanges
import dev.hermeskotlin.ui.components.paletteMatches
import dev.hermeskotlin.ui.components.shortcutKeycaps
import dev.hermeskotlin.ui.sessions.ShownChats
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class DesktopUxTest {

    @Test
    fun quickEntryHelpOnlyShowsAnAssignedShortcut() {
        val keys = "Ctrl+Shift+Space"
        assertEquals(keys, quickEntryKeys(keys, enabled = true, mac = false, taken = false, status = null))
        assertNull(quickEntryKeys(keys, enabled = false, mac = false, taken = false, status = null))
        assertNull(quickEntryKeys(keys, enabled = true, mac = true, taken = false, status = null))
        assertNull(quickEntryKeys(keys, enabled = true, mac = false, taken = true, status = null))
        val bound = QuickEntryHotkey.Status(QuickEntryHotkey.State.Bound, "Super+H")
        assertEquals("Super+H", quickEntryKeys(keys, true, false, false, bound))
        assertNull(quickEntryKeys(keys, true, false, false, bound.copy(state = QuickEntryHotkey.State.Declined)))
        assertEquals("Desktop choice", quickEntryKeys("Desktop choice", true, false, false, bound.copy(trigger = null)))
    }

    @Test
    fun rowClicksByKeysHeld() {
        assertEquals(RowClick.Open, rowClick(shift = false, primary = false, alt = false))
        assertEquals(RowClick.Pin, rowClick(shift = true, primary = false, alt = false))
        assertEquals(RowClick.NewWindow, rowClick(shift = false, primary = true, alt = false))
        // Alt+Shift holds Shift too, and wins.
        assertEquals(RowClick.Archive, rowClick(shift = true, primary = false, alt = true))
    }

    @Test
    fun aRemovedRowHandsOverToTheNextOrThePrevious() {
        val rows = listOf("a", "b", "c")
        assertEquals("b", neighbourAfterRemoving(rows, 0))
        assertEquals("c", neighbourAfterRemoving(rows, 1))
        // The last row: the one before it.
        assertEquals("b", neighbourAfterRemoving(rows, 2))
        // The only row, or one not in the list: nothing takes its place.
        assertNull(neighbourAfterRemoving(listOf("a"), 0))
        assertNull(neighbourAfterRemoving(rows, -1))
        assertNull(neighbourAfterRemoving(emptyList<String>(), 0))
    }

    @Test
    fun aDeletedChatOpensTheOneListedInItsPlace() {
        val shown = ShownChats()
        val (a, b, c) = listOf("a", "b", "c").map { SessionSummary(it) }
        // Nothing reported yet (the sidebar not drawn): a new chat.
        assertNull(shown.after(a))
        shown.rows = { listOf(a, b, c) }
        assertEquals(b, shown.after(a))
        assertEquals(b, shown.after(c))
        // A chat this view doesn't list (another filter, or the Archived view): a new chat, not a guess.
        assertNull(shown.after(SessionSummary("elsewhere")))
        shown.rows = { listOf(b) }
        assertNull(shown.after(b))
    }

    @Test
    fun ctrlTabGoesRoundTheList() {
        assertEquals(1, stepChat(0, 3, forward = true))
        assertEquals(0, stepChat(2, 3, forward = true))
        assertEquals(2, stepChat(0, 3, forward = false))
        // From a chat not in the list (a new one): the first, or the last.
        assertEquals(0, stepChat(-1, 3, forward = true))
        assertEquals(2, stepChat(-1, 3, forward = false))
    }

    @Test
    fun theBusAsksTheNewestHandlerFirst() {
        val bus = ShortcutBus()
        val heard = mutableListOf<String>()
        bus.add(ShortcutBus.Handler(true) { heard += "app"; true })
        bus.add(ShortcutBus.Handler(true) { heard += "chat"; it == Shortcut.FindInChat })
        bus.add(ShortcutBus.Handler(false) { heard += "covered"; true })
        assertEquals(true, bus.fire(Shortcut.FindInChat))
        assertEquals(listOf("chat"), heard)
        assertEquals(true, bus.fire(Shortcut.NewChat))
        assertEquals(listOf("chat", "chat", "app"), heard)
    }

    @Test
    fun macKeysAreWrittenTheMacWay() {
        assertEquals("⇧⌘N", keysLabel("Ctrl+Shift+N", mac = true))
        assertEquals("⌘K", keysLabel("Ctrl+K", mac = true))
        assertEquals("Ctrl+K", keysLabel("Ctrl+K", mac = false))
        // The tab-cycle chord is the Control key on a Mac as well; ⌘Tab would switch apps.
        assertEquals("⌃Tab", keysLabel("Ctrl+Tab", mac = true))
        assertEquals("⌃⇧Tab", keysLabel("Ctrl+Shift+Tab", mac = true))
        assertEquals("⌥⇧click", keysLabel("Alt+Shift+click", mac = true))
    }

    @Test
    fun upWalksBackOnlyFromAnEmptyComposer() {
        val recall = PromptRecall()
        val sent = listOf("one", "two", "three")
        assertNull(recall.older("a draft", sent))
        assertEquals("three", recall.older("", sent))
        assertEquals("two", recall.older("three", sent))
        assertEquals("one", recall.older("two", sent))
        assertNull(recall.older("one", sent))
        assertEquals("two", recall.newer("one", sent))
        assertEquals("three", recall.newer("two", sent))
        assertEquals("", recall.newer("three", sent))
        // Changed after it came back, it's a draft: Up leaves it.
        assertEquals("three", recall.older("", sent))
        assertNull(recall.older("three, edited", sent))
    }

    @Test
    fun thePaletteFindsByEveryWord() {
        fun item(label: String, keywords: String = "") = PaletteItem("Go to", label, Lucide.Search, keywords = keywords) {}
        val items = listOf(item("Settings"), item("New chat", "start"), item("Archived chats"), item("Search chats"))
        assertEquals(items, paletteMatches("  ", items))
        assertEquals(listOf("New chat"), paletteMatches("start new", items).map { it.label })
        // A label starting with it comes first; the rest keep their order.
        assertEquals(listOf("Search chats", "Old chats search"), paletteMatches("search ch", listOf(item("Old chats search")) + items).map { it.label })
        assertEquals(listOf("New chat", "Archived chats", "Search chats"), paletteMatches("ch", items).map { it.label })
    }

    @Test
    fun paletteHighlightsMatchedWordsAndSplitsKeycaps() {
        assertEquals(listOf(0..5, 7..8), paletteHighlightRanges("Search chats", "search ch"))
        assertEquals(listOf(0..3), paletteHighlightRanges("Chat", "ch hat"))
        assertEquals(emptyList(), paletteHighlightRanges("Settings", "   "))
        assertEquals(listOf("Ctrl", "Shift", "F"), shortcutKeycaps("Ctrl+Shift+F"))
        assertEquals(listOf("Ctrl", ","), shortcutKeycaps("Ctrl+,"))
        assertEquals(listOf("Ctrl", "+"), shortcutKeycaps("Ctrl++"))
        assertEquals(listOf("⌘", "+"), shortcutKeycaps("⌘+"))
        assertEquals(listOf("⇧", "⌘", "+"), shortcutKeycaps("⇧⌘+"))
        assertEquals(listOf("+"), shortcutKeycaps("+"))
        assertEquals(listOf("⇧", "⌘", "F"), shortcutKeycaps("⇧⌘F"))
        assertEquals(listOf("Esc"), shortcutKeycaps("Esc"))
        assertEquals(emptyList(), shortcutKeycaps("  "))
    }

    @Test
    fun findLooksThroughWhatWasSaid() {
        val messages = listOf(
            ChatMessage.User("u1", "Deploy the API"),
            ChatMessage.Assistant("a1", text = "Deployed. The api is up."),
            ChatMessage.Notice("n1", "Model changed"),
        )
        assertEquals(listOf(0, 1), findMatches(messages, " api "))
        assertEquals(emptyList(), findMatches(messages, ""))
        assertEquals(listOf(2), findMatches(messages, "model"))
        // Saved commentary is shown in the transcript, so it's found there too.
        assertEquals(listOf(0), findMatches(listOf(ChatMessage.Assistant("a2", commentary = listOf("Checking the logs."))), "logs"))
    }

    @Test
    fun findMatchesSavedProgressWithOrWithoutAnAnswer() {
        val messages = listOf(
            ChatMessage.Assistant("a1", text = "Done.", commentary = listOf("Checking logs.")),
            ChatMessage.Assistant("a2", commentary = listOf("Checking more logs.")),
        )
        assertEquals(listOf(0, 1), findMatches(messages, "checking"))
        assertEquals(listOf(0), findMatches(messages, "done"))
    }

    @Test
    fun findMatchFallsBackWhenTheHighlightedCardIsDismissed() {
        assertEquals("row-2" to 1, resolveFoundMatch(listOf("row-1", "row-2", "side-1"), "row-2"))
        // Dismissing the active match moves to the newest remaining match instead of showing 0 of N.
        assertEquals("row-2" to 1, resolveFoundMatch(listOf("row-1", "row-2"), "side-1"))
        assertEquals(null to -1, resolveFoundMatch(emptyList(), "side-1"))
    }

    @Test
    fun exportIncludesSavedProgressInTranscriptOrder() {
        val messages = listOf(
            ChatMessage.Assistant("a1", text = "Done.", commentary = listOf("Checking logs.", "Found it.")),
            ChatMessage.User("hidden", "Generated reaction prompt", hidden = true),
            ChatMessage.Assistant("a2", commentary = listOf("Checking again.")),
        )
        assertEquals("# Chat\n\n## Hermes\n\nChecking logs.\n\nFound it.\n\nDone.\n\n## Hermes\n\nChecking again.\n",
            transcriptMarkdown("Chat", messages))
    }

    @Test
    fun atOffersFileReferencesThenTheFolderEntries() {
        val kinds = refChoices(MentionQuery(0, 2, "f"), null, emptyList())
        assertEquals(listOf("@file:", "@folder:"), kinds.map { it.insert })

        val text = "read @file:src/Ma"
        val ref = pathRefQuery(text, text.length)!!
        assertEquals("src/", ref.folder)
        val entries = listOf(PathEntry("Main.kt", false), PathEntry("main", true), PathEntry("Other.kt", false))
        val choices = refChoices(null, ref, entries)
        assertEquals(listOf("@file:src/Main.kt ", "@file:src/main/"), choices.map { it.insert })
        assertEquals(5, choices.first().start)
        assertEquals(text.length, choices.first().end)

        val folder = pathRefQuery("@folder:", 8)!!
        assertEquals(listOf("@folder:main/"), refChoices(null, folder, entries).map { it.insert })
    }

    @Test
    fun fileReferencesKeepSpacesWhenPickingFilesAndBrowsingFolders() {
        val start = pathRefQuery("@file:", 6)!!
        val entries = listOf(PathEntry("March budget.txt", false), PathEntry("My docs", true))
        val picks = refChoices(null, start, entries)
        assertEquals("@file:\"March budget.txt\" ", picks.first().insert)
        val text = "read " + picks.last().insert
        assertEquals("read @file:\"My docs/\"", text)
        val nested = pathRefQuery(text, text.length)!!
        assertEquals("My docs/", nested.folder)
        assertEquals(5, nested.start)
        assertEquals("@file:\"My docs/a.txt\" ", refChoices(null, nested, listOf(PathEntry("a.txt", false))).single().insert)
        val filtered = pathRefQuery("${text}ab", text.length + 2)!!
        assertEquals("My docs/ab", filtered.path)
        assertEquals(text.length + 2, filtered.end)
        assertEquals("@file:\"My docs/abc.txt\" ", filtered.completion("abc.txt", false))
        assertNull(pathRefQuery("$text ", text.length + 1))
    }

    @Test
    fun onlyAWordThatStartsAReferenceCounts() {
        assertNull(pathRefQuery("mail@file:x", 11))
        assertNull(pathRefQuery("@file:\"my docs/a", 16))
        assertEquals("~/", pathRefQuery("@file:~/no", 10)!!.folder)
        assertEquals("/", pathRefQuery("@file:/et", 9)!!.folder)
        assertEquals("", pathRefQuery("@file:RE", 8)!!.folder)
    }

    @Test
    fun upAndDownGoRoundTheSuggestions() {
        // With none marked, Down starts at the first and Up at the last.
        assertEquals(0, moveHighlight(-1, 1, 4))
        assertEquals(3, moveHighlight(-1, -1, 4))
        assertEquals(2, moveHighlight(1, 1, 4))
        assertEquals(0, moveHighlight(3, 1, 4))
        assertEquals(3, moveHighlight(0, -1, 4))
        // One marked past a list that got shorter starts over.
        assertEquals(0, moveHighlight(7, 1, 4))
        assertEquals(-1, moveHighlight(0, 1, 0))
    }
}
