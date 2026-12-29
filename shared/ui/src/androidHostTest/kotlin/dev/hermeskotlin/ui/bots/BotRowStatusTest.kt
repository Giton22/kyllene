package dev.hermeskotlin.ui.bots

import android.content.ComponentName
import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import com.composeunstyled.theme.ColorScheme
import dev.hermeskotlin.core.bots.Bot
import dev.hermeskotlin.core.bots.BotSession
import dev.hermeskotlin.designsystem.HermesTheme
import dev.hermeskotlin.ui.sessions.PreviewBotActions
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
class BotRowStatusTest {

    private val composeRule = createAndroidComposeRule<ComponentActivity>()

    @get:Rule
    val rules: TestRule = RuleChain.outerRule(RegisterHostActivity()).around(composeRule)

    @Test
    fun busyRegularChatDoesNotReplaceBotChatPreviewWithThinking() {
        val work = Bot(
            name = "work",
            displayName = "Work",
            canonicalSession = BotSession(id = "work-bot", preview = "Idle bot preview"),
            lastSession = BotSession(id = "work-regular", preview = "Busy regular chat"),
        )
        val ops = Bot(
            name = "ops",
            displayName = "Ops",
            canonicalSession = BotSession(id = "ops-bot", preview = "Ops preview"),
            lastSession = BotSession(id = "ops-regular", preview = "Ops regular"),
        )
        val bots = listOf(work, ops)
        val running = mutableStateOf(mapOf("work-regular" to true, "ops-bot" to false))
        val selectedId = mutableStateOf<String?>("work-bot")
        val selectedRunning = mutableStateOf(false)

        composeRule.setContent {
            HermesTheme(ColorScheme.Dark) {
                BotsRoster(
                    state = BotsUiState(bots = bots, loading = false),
                    avatars = emptyMap(),
                    selectedId = selectedId.value,
                    selectedRunning = selectedRunning.value,
                    runningBots = runningBots(bots, running.value),
                    nowSeconds = 0.0,
                    actions = PreviewBotActions,
                    onRetry = {},
                    onDismissNotice = {},
                )
            }
        }
        settle()

        // Regular chat is running in Work's profile, but Work's Bot Chat is idle.
        composeRule.onNodeWithText("Idle bot preview").assertIsDisplayed()
        composeRule.onNodeWithText("Ops preview").assertIsDisplayed()
        composeRule.onNodeWithText("Thinking…").assertDoesNotExist()

        // Switching to the busy regular chat still keeps the Bot Chat row idle.
        selectedId.value = "work-regular"
        selectedRunning.value = true
        settle()
        composeRule.onNodeWithText("Idle bot preview").assertIsDisplayed()
        composeRule.onNodeWithText("Thinking…").assertDoesNotExist()

        // Starting a turn in Ops's canonical Bot Chat shows Thinking only for Ops.
        running.value = mapOf("work-regular" to true, "ops-bot" to true)
        settle()
        composeRule.onNodeWithText("Idle bot preview").assertIsDisplayed()
        composeRule.onNodeWithText("Thinking…").assertIsDisplayed()
        composeRule.onNodeWithText("Ops preview").assertDoesNotExist()

        // Ending Ops's canonical Bot Chat turn restores its preview.
        running.value = mapOf("work-regular" to true, "ops-bot" to false)
        settle()
        composeRule.onNodeWithText("Idle bot preview").assertIsDisplayed()
        composeRule.onNodeWithText("Ops preview").assertIsDisplayed()
        composeRule.onNodeWithText("Thinking…").assertDoesNotExist()
    }

    private fun settle() {
        composeRule.waitForIdle()
        composeRule.mainClock.advanceTimeBy(2000)
        composeRule.waitForIdle()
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
