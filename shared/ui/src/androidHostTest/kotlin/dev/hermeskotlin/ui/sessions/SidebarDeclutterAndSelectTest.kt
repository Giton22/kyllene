package dev.hermeskotlin.ui.sessions

import android.content.ComponentName
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.composeunstyled.theme.ColorScheme
import dev.hermeskotlin.core.chat.Waiting
import dev.hermeskotlin.core.sessions.SessionSummary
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w360dp-h640dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SidebarDeclutterAndSelectTest {

    private val composeRule = createAndroidComposeRule<ComponentActivity>()

    @get:Rule
    val rules: TestRule = RuleChain.outerRule(RegisterHostActivity()).around(composeRule)

    private val nowSeconds = 1_795_953_600.0
    private val nowMillis = (nowSeconds * 1000.0).toLong()
    private val sampleSessions = listOf(
        SessionSummary("s1", title = "Fix the nightly backup", pinned = true, lastActive = nowSeconds - 120),
        SessionSummary("s2", title = "Audit the home server", lastActive = nowSeconds - 1_000),
        SessionSummary("s3", title = "Plan a weekend in Vienna", lastActive = nowSeconds - 90_000),
    )

    private fun show(
        selectedId: String = "s1",
        statuses: Map<String, RowStatus> = emptyMap(),
        initialTab: MobileSidebarTab = MobileSidebarTab.Chats,
        initialSelection: Set<String>? = null,
    ) {
        composeRule.setContent {
            HermesTheme(ColorScheme.Dark) {
                SessionsSidebarSample(
                    sessions = sampleSessions,
                    selectedId = selectedId,
                    userLabel = "Alex",
                    statuses = statuses,
                    initialTab = initialTab,
                    initialSelection = initialSelection,
                    nowMillis = nowMillis,
                )
            }
        }
        composeRule.waitForIdle()
    }

    @Test
    fun bottomDockSwitchesToHubAndShowsGroupedPages() {
        show()
        // Chats tab does not crowd the list with nav tiles.
        composeRule.onNodeWithText("ACTIVITY").assertDoesNotExist()
        composeRule.onNodeWithContentDescription("Hub, 2").assertIsDisplayed().performClick()
        composeRule.waitForIdle()

        composeRule.onNodeWithText("ACTIVITY").assertIsDisplayed()
        composeRule.onNodeWithText("Inbox").assertIsDisplayed()
        composeRule.onNodeWithText("Scheduled").assertIsDisplayed()
        composeRule.onNodeWithText("AGENT").assertIsDisplayed()
        composeRule.onNodeWithText("Capabilities").assertIsDisplayed()
    }

    @Test
    fun waitingChatSurfacesUnderPriorityNeedsYouAndGroupsRestByDate() {
        show(statuses = mapOf("s2" to RowStatus(waiting = Waiting.Approval)))
        composeRule.onNodeWithText("NEEDS YOU").assertIsDisplayed()
        composeRule.onNodeWithText("Audit the home server").assertIsDisplayed()
        composeRule.onNodeWithText("YESTERDAY").assertIsDisplayed()
    }

    @Test
    fun tappingLeadingDiscEntersMultiSelectWithoutHeaderClutter() {
        show()
        composeRule.onNodeWithContentDescription("Select chats").assertDoesNotExist()
        composeRule.onNodeWithContentDescription("Select Audit the home server").performClick()
        composeRule.waitForIdle()

        composeRule.onNodeWithText("1 selected").assertIsDisplayed()
        composeRule.onNodeWithText("Select all").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("3 selected").assertIsDisplayed()

        composeRule.onNodeWithText("Clear").assertIsDisplayed().performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("0 selected").assertIsDisplayed()

        composeRule.onNodeWithContentDescription("Cancel selection").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithContentDescription("New chat").assertIsDisplayed()
    }

    @Test
    fun collapsedIdlePinnedChatsAreExcludedFromSelectAll() {
        show(selectedId = "s2")
        // Collapse the Pinned section so idle pinned chat s1 is hidden.
        composeRule.onNodeWithText("PINNED · 1").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Fix the nightly backup").assertDoesNotExist()

        composeRule.onNodeWithContentDescription("Select Audit the home server").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Select all").performClick()
        composeRule.waitForIdle()
        // Only the 2 visible non-pinned chats should be selected, not the hidden collapsed pinned chat.
        composeRule.onNodeWithText("2 selected").assertIsDisplayed()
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
