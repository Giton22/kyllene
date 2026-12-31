package dev.hermeskotlin.ui.bots

import android.content.ComponentName
import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import com.composeunstyled.theme.ColorScheme
import com.composeunstyled.theme.Theme
import dev.hermeskotlin.core.bots.Bot
import dev.hermeskotlin.core.bots.BotSession
import dev.hermeskotlin.designsystem.HermesTheme
import dev.hermeskotlin.designsystem.accent
import dev.hermeskotlin.designsystem.colors
import dev.hermeskotlin.ui.sessions.PreviewBotActions
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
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
import kotlin.math.abs
import kotlin.math.roundToInt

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
        val scout = Bot(
            name = "scout",
            displayName = "Scout",
            description = "Scout ready",
            lastSession = BotSession(id = "scout-regular", preview = "Scout regular"),
        )
        val bots = listOf(work, ops, scout)
        val running = mutableStateOf(mapOf("work-regular" to true, "scout-regular" to true, "ops-bot" to false))
        val selectedId = mutableStateOf<String?>("work-bot")
        val selectedRunning = mutableStateOf(false)
        var accentColor = Color.Unspecified

        composeRule.setContent {
            HermesTheme(ColorScheme.Dark) {
                accentColor = Theme[colors][accent]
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

        // Regular chats are running in Work's and Scout's profiles, but all Bot Chats are idle with dim dots.
        composeRule.onNodeWithText("Idle bot preview").assertIsDisplayed()
        composeRule.onNodeWithText("Ops preview").assertIsDisplayed()
        composeRule.onNodeWithText("Thinking…").assertDoesNotExist()
        assertDotActive("Work", accentColor, expectedActive = false)
        assertDotActive("Ops", accentColor, expectedActive = false)
        assertDotActive("Scout", accentColor, expectedActive = false)

        // Switching to a busy regular chat (with or without a canonical Bot Chat) still keeps rows idle.
        selectedId.value = "work-regular"
        selectedRunning.value = true
        settle()
        composeRule.onNodeWithText("Idle bot preview").assertIsDisplayed()
        composeRule.onNodeWithText("Thinking…").assertDoesNotExist()
        assertDotActive("Work", accentColor, expectedActive = false)

        selectedId.value = "scout-regular"
        selectedRunning.value = true
        settle()
        composeRule.onNodeWithText("Thinking…").assertDoesNotExist()
        assertDotActive("Scout", accentColor, expectedActive = false)

        // Selecting Work's canonical Bot Chat while it is mid-turn shows Thinking and the active accent dot.
        selectedId.value = "work-bot"
        selectedRunning.value = true
        settle()
        composeRule.onNodeWithText("Thinking…").assertIsDisplayed()
        composeRule.onNodeWithText("Idle bot preview").assertDoesNotExist()
        assertDotActive("Work", accentColor, expectedActive = true)
        assertDotActive("Ops", accentColor, expectedActive = false)

        // Ending the open canonical Bot Chat turn restores its preview and dim dot.
        selectedRunning.value = false
        settle()
        composeRule.onNodeWithText("Idle bot preview").assertIsDisplayed()
        composeRule.onNodeWithText("Thinking…").assertDoesNotExist()
        assertDotActive("Work", accentColor, expectedActive = false)

        // Starting a background turn in Ops's canonical Bot Chat shows Thinking and active dot only for Ops.
        selectedId.value = "work-regular"
        selectedRunning.value = true
        running.value = mapOf("work-regular" to true, "scout-regular" to true, "ops-bot" to true)
        settle()
        composeRule.onNodeWithText("Idle bot preview").assertIsDisplayed()
        composeRule.onNodeWithText("Thinking…").assertIsDisplayed()
        composeRule.onNodeWithText("Ops preview").assertDoesNotExist()
        assertDotActive("Work", accentColor, expectedActive = false)
        assertDotActive("Ops", accentColor, expectedActive = true)
        assertDotActive("Scout", accentColor, expectedActive = false)

        // Ending Ops's canonical Bot Chat turn restores its preview and dim dot.
        running.value = mapOf("work-regular" to true, "scout-regular" to true, "ops-bot" to false)
        settle()
        composeRule.onNodeWithText("Idle bot preview").assertIsDisplayed()
        composeRule.onNodeWithText("Ops preview").assertIsDisplayed()
        composeRule.onNodeWithText("Thinking…").assertDoesNotExist()
        assertDotActive("Work", accentColor, expectedActive = false)
        assertDotActive("Ops", accentColor, expectedActive = false)
        assertDotActive("Scout", accentColor, expectedActive = false)
    }

    private fun assertDotActive(botLabel: String, accentColor: Color, expectedActive: Boolean) {
        val pixels = composeRule.onNodeWithText(botLabel).captureToImage().toPixelMap()
        // BotStatus is a 14.dp box inset 8.dp from the row's trailing edge, vertically centered.
        val x = (pixels.width - 15f * composeRule.density.density).roundToInt().coerceIn(0, pixels.width - 1)
        val y = (pixels.height / 2).coerceIn(0, pixels.height - 1)
        val sample = pixels[x, y]
        val isAccent = abs(sample.red - accentColor.red) < 0.08f &&
            abs(sample.green - accentColor.green) < 0.08f &&
            abs(sample.blue - accentColor.blue) < 0.08f
        if (expectedActive) {
            assertTrue("Expected $botLabel status dot ($sample) to match active accent ($accentColor)", isAccent)
        } else {
            assertFalse("Expected $botLabel status dot ($sample) to stay dim, not active accent ($accentColor)", isAccent)
        }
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
