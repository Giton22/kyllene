package dev.hermeskotlin.ui.settings

import android.content.ComponentName
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import com.composeunstyled.theme.ColorScheme
import dev.hermeskotlin.core.vault.LoginIdentifier
import dev.hermeskotlin.core.vault.VaultLogin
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

/**
 * Settings › Saved logins on a 360 dp phone, with names, sites and accounts too long for it: each login keeps its
 * Remove button at full size on the screen, and a name with a line break shows whole, on one line.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w360dp-h800dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class VaultScreenFitTest {

    private val composeRule = createAndroidComposeRule<ComponentActivity>()

    // The library ships no manifest declaring an activity, so register one before createComposeRule.
    @get:Rule
    val rules: TestRule = RuleChain.outerRule(RegisterHostActivity()).around(composeRule)

    @Test
    fun longLoginsKeepTheirRemoveButtonsOnANarrowScreen() {
        val site = "https://a-very-long-subdomain-name-for-testing.example-company-with-a-long-name.com"
        val logins = listOf(
            VaultLogin("a", "Unbroken".repeat(15), "https://example.com", "sam@example.com", LoginIdentifier.Email),
            VaultLogin("b", "Long site", site, "sam.rivera.with.a.long.address@subdomain.example-company.com", LoginIdentifier.Email, hasOtp = true),
            VaultLogin("c", "Work\r\nmail", "https://mail.example.com", null, null),
            VaultLogin("bw:d", "Bank", site, "sam@example.com", LoginIdentifier.Email, hasOtp = true, backend = "bitwarden"),
        )
        composeRule.setContent {
            HermesTheme(ColorScheme.Light) {
                VaultView(VaultUiState(logins = logins), VaultForm(), scope = "Test gateway · work", onBack = {})
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Work mail").assertExists()
        val width = composeRule.onRoot().fetchSemanticsNode().boundsInRoot.width
        val touch = with(composeRule.density) { 48.dp.toPx() }
        val removes = composeRule.onAllNodes(hasContentDescription("Remove ", substring = true)).fetchSemanticsNodes()
        // A password manager's login has none: it's changed there.
        assertEquals(3, removes.size)
        for (remove in removes) {
            val right = remove.positionInRoot.x + remove.size.width
            assertTrue(remove.size.width >= touch - 1, "Remove is ${remove.size.width}px wide, expected ${touch}px")
            assertTrue(right <= width + 1, "Remove ends at ${right}px, past the ${width}px screen")
        }
    }

    @Test
    fun portsStayVisibleAndRemoveDialogFlattensNewlines() {
        val logins = listOf(
            VaultLogin("p1", "nas.local", "http://nas.local:8080", "sam", LoginIdentifier.Username),
            VaultLogin("p2", "Work\r\nmail", "http://nas.local:9090", null, null),
        )
        composeRule.setContent {
            HermesTheme(ColorScheme.Light) {
                VaultView(VaultUiState(logins = logins), VaultForm(), scope = "Test gateway", onBack = {})
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("sam · nas.local:8080").assertExists()
        composeRule.onNodeWithText("nas.local:9090").assertExists()

        composeRule.onNodeWithContentDescription("Remove Work mail").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("“Work mail”", substring = true).assertExists()
    }

    /** Registers the Compose host activity Robolectric would otherwise fail to resolve. */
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
