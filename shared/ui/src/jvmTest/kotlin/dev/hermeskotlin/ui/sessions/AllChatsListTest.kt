package dev.hermeskotlin.ui.sessions

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.SaverScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SkikoComposeUiTest
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasStateDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isSelectable
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.v2.runSkikoComposeUiTest
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.composeunstyled.theme.ColorScheme
import dev.hermeskotlin.core.chat.Waiting
import dev.hermeskotlin.core.gateway.SavedGateway
import dev.hermeskotlin.core.profiles.Profile
import dev.hermeskotlin.core.sessions.KnownProfile
import dev.hermeskotlin.core.sessions.SessionListFilter
import dev.hermeskotlin.core.sessions.SessionSummary
import dev.hermeskotlin.designsystem.AccentPalette
import dev.hermeskotlin.designsystem.LocalDesktopLayout
import dev.hermeskotlin.designsystem.hermesTheme
import kotlin.test.Test
import kotlin.test.assertEquals

/** The list of all profiles as it draws: its groups, the profiles it is narrowed to, and what its rows say. */
@OptIn(ExperimentalTestApi::class)
class AllChatsListTest {

    private val now = 1_800_000_000L
    private val home = KnownProfile("default", "Home")
    private val lab = KnownProfile("lab", "Lab")
    private val url = SavedGateway("https://hermes.example.ts.net").gatewayUrl

    private fun chat(id: String, minutesAgo: Int, profile: KnownProfile, status: RowStatus? = null) =
        OwnedChat(ChatOwner(url, profile), SessionListFilter.Chats, SessionSummary(id, "Chat $id", lastActive = now - minutesAgo * 60.0), status)

    private val state = AllChatsUiState(
        on = true,
        profiles = listOf(home, lab, KnownProfile("old", "Old", hidden = true)),
        chats = listOf(chat("one", 1, home), chat("asks", 2, lab, RowStatus(waiting = Waiting.Approval)), chat("two", 3, lab)) +
            (1..5).map { chat("job$it", 10 + it, home, RowStatus(running = true)) },
        loading = false,
    )

    private fun list(
        width: Int = 360,
        content: @Composable () -> Unit = { AllChatsSample(state, now * 1000) },
        test: SkikoComposeUiTest.() -> Unit,
    ) = runSkikoComposeUiTest(size = Size(width.toFloat(), 900f), density = Density(1f)) {
        setContent {
            CompositionLocalProvider(LocalDesktopLayout provides false) {
                hermesTheme(AccentPalette.Blue)(ColorScheme.Dark) { Box(Modifier.width(width.dp)) { content() } }
            }
        }
        test()
    }

    /** The titles and labels on screen, top to bottom, of those asked for. */
    private fun SkikoComposeUiTest.order(vararg texts: String): List<String> = texts
        .mapNotNull { text -> onAllNodes(hasText(text, substring = true)).fetchSemanticsNodes().minOfOrNull { it.boundsInRoot.top }?.let { text to it } }
        .sortedBy { it.second }.map { it.first }

    private fun SkikoComposeUiTest.tap(what: SemanticsMatcher) {
        onNode(what and hasClickAction()).performClick()
        waitForIdle()
    }

    /** A grouping or a profile to narrow the list to, rather than a row that names one. */
    private fun choice(text: String) = hasText(text) and isSelectable()

    @Test
    fun whatNeedsTheUserComesFirstAndALongGroupIsCutShort() = list {
        assertEquals(
            listOf("NEEDS YOU · 1", "Chat asks", "RUNNING · 5", "Chat job1", "Chat job3", "Show 2 more", "NOTHING NEW · 2", "Chat one"),
            order("Chat one", "NOTHING NEW · 2", "Show 2 more", "Chat job3", "Chat job1", "RUNNING · 5", "Chat asks", "NEEDS YOU · 1", "Chat job5"),
        )
        tap(hasText("Show 2 more"))
        assertEquals(listOf("Chat job3", "Chat job5"), order("Chat job5", "Chat job3", "Show 2 more"))
    }

    @Test
    fun aFoldedGroupKeepsItsLabel() = list {
        tap(hasText("RUNNING · 5"))
        assertEquals(listOf("RUNNING · 5", "NOTHING NEW · 2"), order("RUNNING · 5", "Chat job1", "Show 2 more", "NOTHING NEW · 2"))
    }

    @Test
    fun aRowSaysWhoseItIsAndWhatItIsDoing() = list {
        assertEquals(1, onAllNodes(hasText("Needs approval · Lab")).fetchSemanticsNodes().size)
        assertEquals(1, onAllNodes(hasText("Lab") and hasText("Chat two")).fetchSemanticsNodes().size)
    }

    @Test
    fun theMenuNarrowsTheListToTheProfilesPickedInIt() = list {
        tap(hasText("All profiles"))
        onNode(choice("All profiles")).assertIsSelected()
        // A hidden profile isn't offered.
        assertEquals(0, onAllNodes(hasText("Old")).fetchSemanticsNodes().size)
        tap(choice("Lab"))
        assertEquals(listOf("Chat asks", "Chat two"), order("Chat one", "Chat two", "Chat asks", "Chat job1"))
        // It stays open, to pick another. With all of them picked it is all profiles again.
        onNode(choice("Lab")).assertIsSelected()
        onNode(choice("All profiles")).assertIsNotSelected()
        tap(choice("Home"))
        onNode(choice("All profiles")).assertIsSelected()
        onNode(choice("Home")).assertIsNotSelected()
    }

    @Test
    fun theButtonOfTheMenuNamesTheProfilesPicked() {
        val shop = KnownProfile("shop", "Shop")
        val button = hasStateDescription("Expanded")
        list(content = { AllChatsSample(state.copy(profiles = state.profiles + shop), now * 1000) }) {
            tap(hasText("All profiles"))
            tap(choice("Shop"))
            onNode(button and hasText("Shop")).assertExists()
            // In the order of the menu, not in that of the taps.
            tap(choice("Home"))
            onNode(button and hasText("Home, Shop")).assertExists()
            // That one closes it, as there is nothing to add to it.
            tap(choice("All profiles"))
            onNode(hasStateDescription("Collapsed") and hasText("All profiles")).assertExists()
        }
    }

    @Test
    fun byProfileEachGroupIsNamedForItsProfile() = list {
        tap(choice("Profile"))
        assertEquals(listOf("HOME · 6", "Chat one", "Show 3 more", "LAB · 2", "Chat asks"), order("LAB · 2", "Chat asks", "Chat one", "HOME · 6", "Show 3 more"))
        // Under its own label a chat doesn't name its profile again.
        assertEquals(1, onAllNodes(hasText("Needs approval")).fetchSemanticsNodes().size)
    }

    @Test
    fun whyAProfileCouldntBeHiddenIsInSightHoweverManyThereAre() {
        val many = (1..20).map { KnownProfile("bot$it", "Bot $it") }
        list(
            content = {
                AllChatsSheet(
                    true, state.copy(profiles = many), rememberProfileFaces(many, emptyList(), emptyMap()), canHide = true, problem = "Couldn’t change Bot 1",
                    onDismiss = {}, onSort = {}, onRuns = { _, _ -> }, onHide = { _, _ -> }, onReset = {},
                )
            },
        ) {
            onNode(hasText("Couldn’t change Bot 1")).assertIsDisplayed()
            onNode(hasText("Bot 20")).assertIsNotDisplayed()
        }
    }

    private fun assertWhole(node: SemanticsNode) {
        val results = mutableListOf<TextLayoutResult>()
        node.config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action?.invoke(results)
        assertEquals(false, results.any { it.isLineEllipsized(0) }, node.config.getOrNull(SemanticsProperties.Text).toString())
    }

    @Test
    fun theFourGroupingsFitANarrowSidebar() = list(width = 304) {
        val labels = listOf("Status", "Profile", "Project", "Date").map { onNode(choice(it)).fetchSemanticsNode() }
        labels.zipWithNext { left, right -> assertEquals(true, left.boundsInRoot.right <= right.boundsInRoot.left + 1) }
        assertEquals(true, labels.all { it.boundsInRoot.right <= 304f })
        labels.forEach(::assertWhole)
    }

    @Test
    fun theHeaderOfANarrowSidebarSaysAllProfilesInFull() = list(width = 304, content = {
        MainHeader(
            gatewayLabel = "a-gateway-with-a-long-name.example.ts.net", connection = null, onAccount = {}, onSettings = {}, onSearch = {}, onFilters = {},
            profiles = listOf(Profile("default", isDefault = true), Profile("lab")), activeProfile = "default", allProfiles = true,
        )
    }) {
        assertWhole(onNode(hasText("· All profiles"), useUnmergedTree = true).fetchSemanticsNode())
    }

    @Test
    fun outOfReachTheListSaysItIsASavedCopy() = list(content = { AllChatsSample(state.copy(savedCopyAt = 1L), now * 1000) }) {
        assertEquals(listOf("Saved copy", "Try again", "NEEDS YOU · 1"), order("NEEDS YOU · 1", "Try again", "Saved copy", "Couldn’t read"))
    }

    @Test
    fun withTheOldestGroupFoldedNoOlderPagesAreAskedFor() {
        val old = chat("old", 30 * 24 * 60, home)
        var shown by mutableStateOf(state.copy(groupBy = ChatGrouping.Date, chats = state.chats + old, canLoadMore = true, rowsRead = 50))
        var asked = 0
        list(content = {
            AllChatsList(
                shown, sectionsOf(shown.chats, shown.groupBy, now * 1000), remember { GroupFolds() },
                rememberProfileFaces(shown.profiles, emptyList(), emptyMap()),
                row = {}, onGroupBy = {}, onPick = {}, onLoadMore = { asked++ }, onRetry = {},
            )
        }) {
            waitForIdle()
            assertEquals(1, asked)
            tap(hasText("OLDER"))
            // The page came, and all of it is in the folded group: the list's end is still in view.
            shown = shown.copy(rowsRead = 100)
            waitForIdle()
            assertEquals(1, asked)
            tap(hasText("OLDER"))
            assertEquals(2, asked)
        }
    }

    @Test
    fun aListThatStaysOpenIsPutInOrderNowAndThenButNotWhileScrolledDown() {
        var asked = 0
        list(content = {
            // Whole groups, so there is something to scroll.
            val sections = remember { sectionsOf(state.chats + (1..30).map { chat("more$it", 60 + it, home) }, ChatGrouping.Date, now * 1000) }
            AllChatsList(
                state.copy(groupBy = ChatGrouping.Date), sections, remember { GroupFolds() }, rememberProfileFaces(state.profiles, emptyList(), emptyMap()),
                row = { Box(Modifier.height(64.dp)) }, onGroupBy = {}, onPick = {}, onLoadMore = {}, onRetry = {}, onReorder = { asked++ },
            )
        }) {
            mainClock.autoAdvance = false
            mainClock.advanceTimeBy(59_000)
            assertEquals(0, asked)
            mainClock.advanceTimeBy(2_000)
            assertEquals(1, asked)

            onNode(hasScrollToIndexAction()).performScrollToIndex(20)
            mainClock.advanceTimeBy(200_000)
            assertEquals(1, asked)
            onNode(hasScrollToIndexAction()).performScrollToIndex(0)
            mainClock.advanceTimeBy(1_000)
            assertEquals(2, asked)
        }
    }

    @Test
    fun theFoldsAreKeptWhenTheScreenTurns() {
        val folds = GroupFolds()
        val (first, second) = sectionsOf(state.chats, ChatGrouping.Status, now * 1000)
        folds.toggle(first)
        folds.showWhole(second)
        val back = with(GroupFolds.Saver) { restore(SaverScope { true }.save(folds)!!)!! }
        assertEquals(emptyList(), back.rows(first))
        assertEquals(second.chats, back.rows(second))
    }

    @Test
    fun anOlderPageThatFailsIsntAskedForOverAndOver() {
        var shown by mutableStateOf(state.copy(canLoadMore = true, rowsRead = 50))
        var asked = 0
        list(content = {
            AllChatsList(
                shown, sectionsOf(shown.chats, shown.groupBy, now * 1000), remember { GroupFolds() },
                rememberProfileFaces(shown.profiles, emptyList(), emptyMap()),
                row = {}, onGroupBy = {}, onPick = {}, onLoadMore = { asked++ }, onRetry = {},
            )
        }) {
            waitForIdle()
            assertEquals(1, asked)
            shown = shown.copy(loadingMore = true)
            waitForIdle()
            shown = shown.copy(loadingMore = false)
            waitForIdle()
            assertEquals(1, asked)
            // One that came is followed by the next, while the list's end is in view.
            shown = shown.copy(rowsRead = 100)
            waitForIdle()
            assertEquals(2, asked)
        }
    }
}
