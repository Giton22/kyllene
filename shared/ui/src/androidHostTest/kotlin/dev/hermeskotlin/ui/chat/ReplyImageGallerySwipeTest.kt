package dev.hermeskotlin.ui.chat

import android.content.ComponentName
import android.content.pm.ApplicationInfo
import android.graphics.Bitmap
import android.graphics.Color as AndroidColor
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.doubleClick
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.isSelectable
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.pinch
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.test.swipeRight
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.composeunstyled.theme.ColorScheme
import dev.hermeskotlin.core.chat.ReplyMedia
import dev.hermeskotlin.designsystem.AccentPalette
import dev.hermeskotlin.designsystem.hermesTheme
import java.io.ByteArrayOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.rules.TestRule
import org.junit.runner.RunWith
import org.junit.runners.model.Statement
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w360dp-h720dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ReplyImageGallerySwipeTest {
    private val compose = createAndroidComposeRule<ComponentActivity>()

    @get:Rule
    val rules: TestRule = RuleChain.outerRule(TestRule { base, _ ->
        object : Statement() {
            override fun evaluate() {
                val app = RuntimeEnvironment.getApplication()
                app.applicationInfo.flags = app.applicationInfo.flags or ApplicationInfo.FLAG_SUPPORTS_RTL
                Shadows.shadowOf(app.packageManager)
                    .addActivityIfNotPresent(ComponentName(app, ComponentActivity::class.java))
                base.evaluate()
            }
        }
    }).around(compose)

    private val pictures = listOf("Coast", "Hills", "Dunes").map {
        ReplyMedia("/$it.png", it, isImage = true)
    }
    private var scrollPosition: () -> Int = { 0 }
    private val inViewer = hasAnyAncestor(isDialog())

    @Test
    fun swipesSelectOneInlinePictureAndVerticalDragsScrollTheReply() {
        showReply()
        val coast = hasContentDescription("Coast") and hasClickAction() and !isSelectable()
        val hills = hasContentDescription("Hills") and hasClickAction() and !isSelectable()
        compose.waitUntilExactlyOneExists(coast, 5_000)
        compose.onNode(coast).performTouchInput { swipeRight() }
        thumbnail("Coast").assertIsSelected()
        compose.onNode(coast).performTouchInput { swipeLeft() }
        thumbnail("Hills").assertIsSelected()
        compose.onNode(hills).performTouchInput { swipeRight() }
        thumbnail("Coast").assertIsSelected()
        compose.onNode(coast).performTouchInput { swipeUp() }
        compose.runOnIdle { assertTrue(scrollPosition() > 0) }
    }

    @Test
    fun theViewerSwipesAtFitZoomAndPansWhileZoomed() {
        showReply()
        val first = hasContentDescription("Coast") and hasClickAction() and !isSelectable()
        compose.waitUntilExactlyOneExists(first, 5_000)
        compose.onNode(first).performClick()
        val coast = inViewer and hasContentDescription("Coast") and !isSelectable()
        val hills = inViewer and hasContentDescription("Hills") and !isSelectable()
        val dunes = inViewer and hasContentDescription("Dunes") and !isSelectable()
        compose.waitUntilExactlyOneExists(coast, 5_000)
        compose.onNode(coast).performTouchInput { swipeLeft() }
        compose.waitUntilExactlyOneExists(hills, 5_000)
        compose.onNode(hills).performTouchInput {
            val spread = Offset(width * 0.12f, 0f)
            pinch(center - spread, center - spread * 3f, center + spread, center + spread * 3f)
        }
        val viewport = compose.onNode(isDialog())
        assertEquals(Color.Red, viewerPixel())
        viewport.performTouchInput { swipeLeft() }
        compose.onNode(hills).assertExists()
        compose.waitUntil(5_000) { viewerPixel() == Color.Green }
        viewport.performTouchInput { doubleClick() }
        compose.onNode(hills).performTouchInput { swipeLeft() }
        compose.waitUntilExactlyOneExists(dunes, 5_000)
        compose.onNode(dunes).performTouchInput { swipeLeft() }
        compose.onNode(dunes).assertExists()
        compose.onNode(dunes).performTouchInput { swipeRight() }
        compose.waitUntilExactlyOneExists(hills, 5_000)
    }

    @Test
    @Config(qualifiers = "ar-ldrtl-w360dp-h720dp-mdpi")
    fun swipesFollowTheThumbnailOrderInRightToLeftLayouts() {
        showReply(LayoutDirection.Rtl)
        val coast = hasContentDescription("Coast") and hasClickAction() and !isSelectable()
        val hills = hasContentDescription("Hills") and !isSelectable()
        compose.waitUntilExactlyOneExists(coast, 5_000)
        compose.onNode(coast).performTouchInput { swipeRight() }
        thumbnail("Hills").assertIsSelected()
        compose.onNode(hills and hasClickAction()).performClick()
        compose.waitUntilExactlyOneExists(inViewer and hills, 5_000)
        compose.onNode(inViewer and hills).performTouchInput { swipeRight() }
        val dunes = inViewer and hasContentDescription("Dunes") and !isSelectable()
        compose.waitUntilExactlyOneExists(dunes, 5_000)
        compose.onNode(dunes).performTouchInput { swipeLeft() }
        compose.waitUntilExactlyOneExists(inViewer and hills, 5_000)
    }

    private fun viewerPixel(): Color {
        val pixels = compose.onNode(isDialog()).captureToImage().toPixelMap()
        return pixels[pixels.width / 4, pixels.height / 2]
    }

    private fun thumbnail(name: String) = compose.onNode(isSelectable() and hasContentDescription(name))

    private fun showReply(layoutDirection: LayoutDirection = LayoutDirection.Ltr) {
        val png = ByteArrayOutputStream().use { bytes ->
            val stripes = IntArray(16 * 12) { if (it % 16 < 8) AndroidColor.RED else AndroidColor.GREEN }
            Bitmap.createBitmap(stripes, 16, 12, Bitmap.Config.ARGB_8888)
                .compress(Bitmap.CompressFormat.PNG, 100, bytes)
            bytes.toByteArray()
        }
        compose.setContent {
            hermesTheme(AccentPalette.Blue)(ColorScheme.Dark) {
                val scroll = rememberScrollState()
                scrollPosition = { scroll.value }
                var viewer by remember { mutableStateOf<ViewerImage?>(null) }
                CompositionLocalProvider(
                    LocalLayoutDirection provides layoutDirection,
                    LocalMediaLoader provides { png },
                    LocalOpenImage provides { viewer = it },
                ) {
                    Column(Modifier.verticalScroll(scroll)) {
                        ReplyMediaList(pictures)
                        Spacer(Modifier.height(800.dp))
                    }
                    viewer?.let { ImageViewer(it) { viewer = null } }
                }
            }
        }
    }
}
