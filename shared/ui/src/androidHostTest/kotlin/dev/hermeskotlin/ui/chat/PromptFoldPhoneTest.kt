package dev.hermeskotlin.ui.chat

import android.content.ComponentName
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import com.composeunstyled.theme.ColorScheme
import dev.hermeskotlin.core.chat.ChatMessage
import dev.hermeskotlin.designsystem.HermesTheme
import dev.hermeskotlin.ui.preview.PreviewChatActions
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

/** The phone's prompt bubble (its own Text, not the desktop's selectable one): a long prompt folds and opens. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w411dp-h891dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PromptFoldPhoneTest {

    private val composeRule = createAndroidComposeRule<ComponentActivity>()

    // The library ships no manifest declaring an activity, so register one before createComposeRule.
    @get:Rule
    val rules: TestRule = RuleChain.outerRule(RegisterFoldHostActivity()).around(composeRule)

    private val prompt = (1..20).joinToString("\n") { if (it == 18) "Line 18 needle" else "Line $it" }

    @Test
    fun aLongPromptFoldsAndShowAllOpensIt() {
        composeRule.setContent {
            HermesTheme(ColorScheme.Light) {
                Box(Modifier.width(320.dp)) {
                    UserBubble(
                        message = ChatMessage.User(key = "prompt", text = prompt),
                        actions = PreviewChatActions(),
                        connected = true,
                        editLabel = "Edit",
                        onEdit = null,
                        onBranch = null,
                        editing = false,
                    )
                }
            }
        }
        composeRule.waitForIdle()
        val promptText = composeRule.onNode(hasText("Line 18 needle", substring = true))
        assertEquals(PROMPT_FOLD_LINES, promptText.lineCount())

        composeRule.onNodeWithText("Show all").performClick()
        composeRule.waitForIdle()
        assertEquals(20, promptText.lineCount())

        composeRule.onNodeWithText("Show less").performClick()
        composeRule.waitForIdle()
        assertEquals(PROMPT_FOLD_LINES, promptText.lineCount())
    }

    private fun SemanticsNodeInteraction.lineCount(): Int {
        val layouts = mutableListOf<TextLayoutResult>()
        performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        return layouts.single().lineCount
    }
}

private class RegisterFoldHostActivity : TestRule {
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
