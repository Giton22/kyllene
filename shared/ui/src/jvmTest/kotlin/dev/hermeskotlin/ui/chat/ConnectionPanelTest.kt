package dev.hermeskotlin.ui.chat

import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runComposeUiTest
import com.composeunstyled.theme.ColorScheme
import dev.hermeskotlin.core.chat.ConnectionRequest
import dev.hermeskotlin.core.chat.InstallField
import dev.hermeskotlin.core.chat.InstallState
import dev.hermeskotlin.core.chat.McpInstall
import dev.hermeskotlin.designsystem.HermesTheme
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalTestApi::class)
class ConnectionPanelTest {
    @Test
    fun setupAndBackSendNothingAndOnlyExplicitApprovalSubmitsTheFields() = runComposeUiTest {
        val fields = listOf(
            InstallField("USER", "Username", false, false, "guest"),
            InstallField("TOKEN", "API key", true, true, ""),
        )
        val server = McpInstall("demo", "demo --serve", fields = fields)
        val request = ConnectionRequest("op", 1, Long.MAX_VALUE, listOf(server))
        val answers = mutableListOf<Map<String, String>>()
        setContent {
            HermesTheme(ColorScheme.Light) {
                ConnectionPanel(request, connected = true) { _, _, _, values -> answers.add(values) }
            }
        }
        mainClock.advanceTimeBy(1_000)
        onNodeWithText("Set up").performClick()
        onNodeWithText("Allow install").assertIsNotEnabled()
        val password = onAllNodes(hasSetTextAction())[1]
        password.performTextInput("discard")
        onNodeWithText("Back").performClick()
        assertEquals(0, answers.size)
        onNodeWithText("Set up").performClick()
        onNodeWithText("Allow install").assertIsNotEnabled()
        password.performTextInput("sample")
        onNodeWithText("Allow install").performClick()
        assertEquals(listOf(mapOf("USER" to "guest", "TOKEN" to "sample")), answers)
    }

    @Test
    fun progressAndOutcomesCannotBeApprovedAgain() = runComposeUiTest {
        val servers = listOf(
            McpInstall("one", state = InstallState.Connected),
            McpInstall("two", state = InstallState.Installing),
            McpInstall("three", "demo", state = InstallState.Failed),
        )
        val request = ConnectionRequest("op", 1, Long.MAX_VALUE, servers, allVisible = true)
        val answers = mutableListOf<String?>()
        setContent {
            HermesTheme(ColorScheme.Light) {
                ConnectionPanel(request, connected = true) { _, name, _, _ -> answers.add(name) }
            }
        }
        mainClock.advanceTimeBy(1_000)
        onNodeWithText("Connected").assertExists()
        onNodeWithText("Installing…").assertExists()
        onNodeWithText("Continue without remaining servers").assertDoesNotExist()
        onNodeWithText("Retry").performClick()
        assertEquals(listOf<String?>("three"), answers)
    }

    @Test
    fun onlyTheReviewableInstallCanBeApprovedAfterThePanelAppears() = runComposeUiTest {
        val servers = listOf(McpInstall("needs-credentials"), McpInstall("demo", "demo --serve", instructions = "Review this server"))
        val request = ConnectionRequest("op", 1, Long.MAX_VALUE, servers)
        val answers = mutableListOf<Pair<String, Boolean>>()
        setContent {
            HermesTheme(ColorScheme.Light) {
                ConnectionPanel(request, connected = true) { _, name, allow, _ -> answers.add(requireNotNull(name) to allow) }
            }
        }
        onNodeWithText("Review and finish setup in Hermes Desktop.").assertIsDisplayed()
        onNodeWithText("Review this server").assertExists()
        onNodeWithText("demo --serve").assertIsDisplayed()
        onNodeWithText("Allow install").assertIsNotEnabled()
        mainClock.advanceTimeBy(1_000)
        onNodeWithText("Allow install").performClick()
        assertEquals(listOf("demo" to true), answers)
    }
}
