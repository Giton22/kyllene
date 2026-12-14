package dev.hermeskotlin.ui.chat

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runComposeUiTest
import com.composeunstyled.theme.ColorScheme
import dev.hermeskotlin.core.chat.ConnectionRequest
import dev.hermeskotlin.core.chat.McpInstall
import dev.hermeskotlin.designsystem.HermesTheme
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalTestApi::class)
class ConnectionPanelTest {
    @Test
    fun onlyTheReviewableInstallCanBeApprovedAfterThePanelAppears() = runComposeUiTest {
        val servers = listOf(McpInstall("needs-credentials"), McpInstall("demo", "demo --serve"))
        val request = ConnectionRequest("op", 1, Long.MAX_VALUE, servers)
        val answers = mutableListOf<Pair<String, Boolean>>()
        setContent {
            HermesTheme(ColorScheme.Light) {
                ConnectionPanel(request, connected = true) { _, name, allow -> answers.add(name to allow) }
            }
        }
        onNodeWithText("Review and finish setup in Hermes Desktop.").assertIsDisplayed()
        onNodeWithText("demo --serve").assertIsDisplayed()
        onNodeWithText("Allow install").assertIsNotEnabled()
        mainClock.advanceTimeBy(1_000)
        onNodeWithText("Allow install").performClick()
        assertEquals(listOf("demo" to true), answers)
    }
}
