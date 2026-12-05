package dev.hermeskotlin.ui.settings

import android.content.ComponentName
import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import com.composeunstyled.theme.ColorScheme
import dev.hermeskotlin.core.settings.AppSettings
import dev.hermeskotlin.designsystem.HermesTheme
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

/** Settings › Voice › Phone Live on the phone: below the call target, above Dictation, off until it's turned on. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w360dp-h800dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PhoneLiveSettingsTest {
    private val composeRule = createAndroidComposeRule<ComponentActivity>()

    @get:Rule
    val rules: TestRule = RuleChain.outerRule(RegisterHostActivity()).around(composeRule)

    @Test
    fun phoneLiveSitsUnderTheCallTargetStartsOffAndOnlyStoresTheChoice() {
        var settings by mutableStateOf(AppSettings())
        composeRule.setContent {
            HermesTheme(ColorScheme.Light) {
                SettingsView(settings, GatewayInfo(), "https://fixture.example", { settings = it(settings) }, {}, {}, {})
            }
        }

        val toggle = composeRule.onNodeWithText("Phone Live")
        toggle.performScrollTo().assertIsOff()
        composeRule.onNodeWithText("Off: a voice chat records one request until you send it. On: it starts a live call.").assertExists()
        val callTarget = composeRule.onNodeWithText("Default Call target").getUnclippedBoundsInRoot()
        val phoneLive = toggle.getUnclippedBoundsInRoot()
        val dictation = composeRule.onNodeWithText("Dictation").getUnclippedBoundsInRoot()
        assertTrue("Phone Live isn't below the call target", phoneLive.top > callTarget.bottom)
        assertTrue("Phone Live isn't above Dictation", phoneLive.bottom < dictation.top)

        toggle.performClick()
        toggle.assertIsOn()
        assertTrue(settings.phoneLive)
        toggle.performClick()
        toggle.assertIsOff()
        assertFalse(settings.phoneLive)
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
