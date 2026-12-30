package dev.hermeskotlin.ui.sessions

import android.content.ComponentName
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import com.composeunstyled.theme.ColorScheme
import dev.hermeskotlin.core.profiles.Profile
import dev.hermeskotlin.core.sessions.SessionSummary
import dev.hermeskotlin.core.threads.ChatThread
import dev.hermeskotlin.designsystem.HermesTheme
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.rules.TestRule
import org.junit.runner.Description
import org.junit.runner.RunWith
import org.junit.runners.model.Statement
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w360dp-h640dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ChatListFilterUiTest {
    private val composeRule = createAndroidComposeRule<ComponentActivity>()

    @get:Rule
    val rules: TestRule = RuleChain.outerRule(RegisterHostActivity()).around(composeRule)

    @Test
    fun flatListRendersStatusNotices() {
        composeRule.setContent {
            HermesTheme(ColorScheme.Light) {
                SessionList(
                    sessions = emptyList(),
                    selectedId = null,
                    onOpen = {},
                    onActions = {},
                    sectioned = false,
                    pinsFirst = false,
                    status = {
                        item(key = "saved-copy") { ListNotice("Saved copy banner") }
                        item(key = "none-match") { ListNotice("No chats match.") }
                    },
                )
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Saved copy banner").assertIsDisplayed()
        composeRule.onNodeWithText("No chats match.").assertIsDisplayed()
    }

    @Test
    fun flatListPreservesThreadActionsAndKeepsThreadsOutOfSelection() {
        val threadSession = SessionSummary("t-new", title = "Old chat title", pinned = true)
        val thread = ChatThread(id = "th-1", name = "Daily standup", sessionId = "t-old")
        val threadRow = ThreadRow(thread, threadSession)
        val normal = SessionSummary("n-1", title = "Regular chat")
        var openedThread: ThreadRow? = null
        var actionedThread: ThreadRow? = null
        var openedNormal: SessionSummary? = null
        var toggled = mutableListOf<String>()

        composeRule.setContent {
            HermesTheme(ColorScheme.Light) {
                SessionList(
                    sessions = listOf(threadSession.copy(title = thread.name), normal),
                    selectedId = "t-old",
                    onOpen = { openedNormal = it },
                    onActions = { error("Regular onActions must not run for a thread") },
                    sectioned = false,
                    pinsFirst = false,
                    flatThreads = mapOf(threadSession.id to threadRow),
                    onOpenThread = { openedThread = it },
                    onThreadActions = { actionedThread = it },
                    selectionMode = false,
                    onToggleSelect = { toggled += it.id },
                )
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Daily standup").assertIsDisplayed().performClick()
        assertEquals(threadRow, openedThread)
        assertEquals(null, openedNormal)

        composeRule.onNodeWithText("Daily standup").performTouchInput { longClick() }
        composeRule.waitForIdle()
        assertEquals(threadRow, actionedThread)
    }

    @Test
    fun flatListDoesNotToggleThreadDuringMultiSelect() {
        val threadSession = SessionSummary("t-1", title = "Pinned thread", pinned = true)
        val threadRow = ThreadRow(ChatThread(id = "th-1", name = "Daily standup", sessionId = "t-1"), threadSession)
        val normal = SessionSummary("n-1", title = "Regular chat")
        val toggled = mutableListOf<String>()

        composeRule.setContent {
            HermesTheme(ColorScheme.Light) {
                SessionList(
                    sessions = listOf(threadSession.copy(title = "Daily standup"), normal),
                    selectedId = null,
                    onOpen = {},
                    onActions = {},
                    sectioned = false,
                    pinsFirst = false,
                    flatThreads = mapOf(threadSession.id to threadRow),
                    selectionMode = true,
                    onToggleSelect = { toggled += it.id },
                )
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Daily standup").performClick()
        composeRule.onNodeWithText("Regular chat").performClick()
        assertEquals(listOf("n-1"), toggled)
    }

    @Test
    fun flatListRespectsPinsFirstFalseOrder() {
        val unpinned = SessionSummary("u-1", title = "Alpha first", pinned = false)
        val pinned = SessionSummary("p-1", title = "Beta pinned", pinned = true)

        composeRule.setContent {
            HermesTheme(ColorScheme.Light) {
                SessionList(
                    sessions = listOf(unpinned, pinned),
                    selectedId = null,
                    onOpen = {},
                    onActions = {},
                    sectioned = false,
                    pinsFirst = false,
                )
            }
        }
        composeRule.waitForIdle()
        val firstBounds = composeRule.onNodeWithText("Alpha first").getUnclippedBoundsInRoot()
        val secondBounds = composeRule.onNodeWithText("Beta pinned").getUnclippedBoundsInRoot()
        assertTrue(firstBounds.top < secondBounds.top, "Unpinned row should stay above pinned row when pinsFirst is false")
    }

    @Test
    fun filterSheetSwitchExposesToggleableSemanticsAndScopesHideScheduled() {
        var pinsFirst = true
        composeRule.setContent {
            HermesTheme(ColorScheme.Light) {
                ChatFiltersSheet(
                    visible = true,
                    sessions = listOf(SessionSummary("a", title = "Alpha", source = "desktop", model = "m1")),
                    sort = ChatSort.Recent,
                    attentionFilter = AttentionFilter.All,
                    source = null,
                    model = null,
                    hideScheduled = false,
                    showHideScheduled = false,
                    pinsFirst = pinsFirst,
                    runningCount = 0,
                    needsAttentionCount = 0,
                    onDismiss = {},
                    onSort = {},
                    onFilter = {},
                    onSource = {},
                    onModel = {},
                    onHideScheduled = {},
                    onPinsFirst = { pinsFirst = it },
                    onReset = {},
                )
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Hide scheduled").assertDoesNotExist()
        composeRule.onNodeWithText("Pins first")
            .assertIsDisplayed()
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.ToggleableState, ToggleableState.On))
            .performClick()
        assertEquals(false, pinsFirst)
    }

    @Test
    fun filterSheetShowsHideScheduledWhenEnabledAndTogglesIt() {
        var hideScheduled = false
        composeRule.setContent {
            HermesTheme(ColorScheme.Light) {
                ChatFiltersSheet(
                    visible = true,
                    sessions = listOf(SessionSummary("a", title = "Cron run", source = "cron")),
                    sort = ChatSort.Recent,
                    attentionFilter = AttentionFilter.All,
                    source = null,
                    model = null,
                    hideScheduled = hideScheduled,
                    showHideScheduled = true,
                    pinsFirst = true,
                    runningCount = 0,
                    needsAttentionCount = 0,
                    onDismiss = {},
                    onSort = {},
                    onFilter = {},
                    onSource = {},
                    onModel = {},
                    onHideScheduled = { hideScheduled = it },
                    onPinsFirst = {},
                    onReset = {},
                )
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Hide scheduled")
            .assertIsDisplayed()
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.ToggleableState, ToggleableState.Off))
            .performClick()
        assertEquals(true, hideScheduled)
    }

    @Test
    fun narrowHeaderWithFilterButtonAndLongProfileKeepsGatewayVisible() {
        val profiles = listOf(
            Profile("default", isDefault = true),
            Profile("long", displayName = "A research assistant for the whole household"),
        )
        composeRule.setContent {
            HermesTheme(ColorScheme.Light) {
                Box(Modifier.width(304.dp)) {
                    MainHeader(
                        gatewayLabel = "homelab",
                        connection = null,
                        onAccount = {},
                        onSettings = {},
                        onSearch = {},
                        onFilters = {},
                        filtersActive = true,
                        profiles = profiles,
                        activeProfile = "long",
                    )
                }
            }
        }
        composeRule.waitForIdle()
        val gwBounds = composeRule.onNodeWithText("homelab").assertIsDisplayed().getUnclippedBoundsInRoot()
        assertTrue(gwBounds.right - gwBounds.left >= 36.dp, "Gateway label squeezed too narrow: ${gwBounds.right - gwBounds.left}")
    }

    private class RegisterHostActivity : TestRule {
        override fun apply(base: Statement, description: Description): Statement = object : Statement() {
            override fun evaluate() {
                val app = RuntimeEnvironment.getApplication()
                Shadows.shadowOf(app.packageManager).addActivityIfNotPresent(
                    ComponentName(app.packageName, ComponentActivity::class.java.name),
                )
                base.evaluate()
            }
        }
    }
}
