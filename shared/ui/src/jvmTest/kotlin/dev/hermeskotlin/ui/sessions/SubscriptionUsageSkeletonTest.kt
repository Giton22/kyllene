package dev.hermeskotlin.ui.sessions

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.v2.runDesktopComposeUiTest
import androidx.compose.ui.unit.Density
import com.composeunstyled.theme.ColorScheme
import dev.hermeskotlin.designsystem.*
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalTestApi::class)
class SubscriptionUsageSkeletonTest {
    @Test
    fun loadingMirrorsQuotaTracksWithContentInsets() {
        for (theme in listOf(ColorScheme.Light, ColorScheme.Dark)) {
            runDesktopComposeUiTest(width = 360, height = 780) {
                mainClock.autoAdvance = false
                setContent {
                    CompositionLocalProvider(LocalDensity provides Density(1f)) {
                        HermesTheme(theme) {
                            SubscriptionUsageView(null, "Demo data · loading", {}, {})
                        }
                    }
                }
                mainClock.advanceTimeBy(240)
                onNodeWithText("Subscription usage").assertExists()
                onNodeWithContentDescription("Loading").assertExists()
                val tracks = onAllNodes(SemanticsMatcher("full-width 6dp quota track") {
                    it.boundsInRoot.height == 6f && it.boundsInRoot.width == 320f
                }, useUnmergedTree = true)
                tracks.assertCountEquals(4)
                tracks.fetchSemanticsNodes().forEach { assertEquals(20f, it.boundsInRoot.left) }

            }
        }
    }
}
