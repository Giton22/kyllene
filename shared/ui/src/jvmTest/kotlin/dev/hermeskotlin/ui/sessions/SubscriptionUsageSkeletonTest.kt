package dev.hermeskotlin.ui.sessions

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.v2.runDesktopComposeUiTest
import androidx.compose.ui.unit.Density
import com.composeunstyled.theme.ColorScheme
import com.composeunstyled.theme.Theme
import dev.hermeskotlin.designsystem.*
import java.io.File
import javax.imageio.ImageIO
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
                            Box(Modifier.fillMaxSize().background(Theme[colors][background])) {
                                SubscriptionUsageView(null, "Demo data · loading", {}, {})
                            }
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
                System.getenv("KYLLENE_QUOTA_SKELETON_CAPTURE")?.let { dir ->
                    File(dir).mkdirs()
                    val root = onNode(isRoot() and hasAnyDescendant(hasText("Subscription usage")))
                    ImageIO.write(root.captureToImage().toAwtImage(), "png", File(dir, "subscription-loading-${if (theme == ColorScheme.Light) "light" else "dark"}.png"))
                }
            }
        }
    }
}
