package dev.hermeskotlin.ui.settings

import android.content.ComponentName
import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.isSelectable
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import com.composeunstyled.theme.ColorScheme
import dev.hermeskotlin.core.settings.AppSettings
import dev.hermeskotlin.designsystem.HermesTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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
@Config(sdk = [35], qualifiers = "w360dp-h800dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class DictationLanguageTest {
    private val composeRule = createAndroidComposeRule<ComponentActivity>()

    @get:Rule
    val rules: TestRule = RuleChain.outerRule(RegisterHostActivity()).around(composeRule)

    @Test
    fun deviceLanguageSurvivesSwitchingEnginesAndResetsIndependently() {
        var settings by mutableStateOf(AppSettings())
        composeRule.setContent {
            HermesTheme(ColorScheme.Light) {
                SettingsView(settings, GatewayInfo(), "https://fixture.example", { settings = it(settings) }, {}, {}, {})
            }
        }

        val picker = composeRule.onNodeWithText("Dictation language")
        picker.performScrollTo().performClick()
        composeRule.onNodeWithText("Deutsch").performScrollTo().performClick()
        composeRule.runOnIdle { assertEquals("de", settings.dictationLanguage) }

        composeRule.onAllNodes(hasText("Gateway") and isSelectable())[0].performScrollTo().performClick()
        picker.assertDoesNotExist()
        composeRule.onAllNodes(hasText("Device") and isSelectable())[0].performScrollTo().performClick()
        composeRule.onNodeWithText("Deutsch").assertExists()
        picker.performScrollTo().performClick()
        composeRule.onNode(hasText("System default") and isSelectable()).performScrollTo().performClick()
        composeRule.runOnIdle { assertNull(settings.dictationLanguage) }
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
