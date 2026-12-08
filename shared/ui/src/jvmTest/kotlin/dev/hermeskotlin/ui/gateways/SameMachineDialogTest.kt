package dev.hermeskotlin.ui.gateways

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.v2.runDesktopComposeUiTest
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import dev.hermeskotlin.core.gateway.SavedGateway
import dev.hermeskotlin.designsystem.HermesTheme
import dev.hermeskotlin.designsystem.LocalDesktopLayout
import kotlin.test.Test
import kotlin.test.assertTrue

/** The same-machine picker keeps its Cancel button in sight in a short landscape window. */
@OptIn(ExperimentalTestApi::class)
class SameMachineDialogTest {

    @Test
    fun cancelButtonFitsInAShortLandscapeWindow() = runDesktopComposeUiTest(width = 640, height = 360) {
        val current = SavedGateway("https://home.example.ts.net", name = "Tailnet")
        val others = (1..7).map { SavedGateway("http://192.168.1.${10 + it}:9119", name = "Address $it") }
        setContent {
            CompositionLocalProvider(LocalDesktopLayout provides false) {
                HermesTheme {
                    SameMachineDialog(
                        gateway = current,
                        others = others,
                        partners = emptySet(),
                        onDismiss = {},
                        onPick = { _, _ -> },
                    )
                }
            }
        }
        val cancel = onNodeWithText("Cancel")
        cancel.assertIsDisplayed()
        val bounds = cancel.getUnclippedBoundsInRoot()
        assertTrue(
            bounds.height >= 24.dp && bounds.bottom <= 360.dp,
            "Cancel button ($bounds) must fit with full height inside the 360.dp landscape viewport",
        )
    }
}
