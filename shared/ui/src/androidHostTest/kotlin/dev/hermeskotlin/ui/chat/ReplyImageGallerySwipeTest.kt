package dev.hermeskotlin.ui.chat

import android.content.ComponentName
import android.content.pm.ApplicationInfo
import android.graphics.Bitmap
import android.graphics.Color as AndroidColor
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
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
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.doubleClick
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.isSelectable
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.pinch
import androidx.compose.ui.test.swipe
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
import kotlinx.coroutines.CompletableDeferred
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
    fun remountingAtTheSameHeightDoesNotRestartTheReveal() {
        var delta by mutableStateOf(0)
        val frames = mutableListOf<Int>()
        compose.setContent {
            val state = remember { ReplyImageGalleryState() }
            val step = delta
            val reveal = state.reveal(step > 0, atEnd = step < 2) { frames.add(step) }
            if (reveal != null) androidx.compose.runtime.key(step) { Spacer(reveal.height(160.dp)) }
        }
        compose.mainClock.autoAdvance = false
        repeat(48) {
            compose.runOnIdle { delta++ }
            compose.mainClock.advanceTimeByFrame()
            compose.waitForIdle()
        }
        compose.runOnIdle {
            assertTrue(frames.isNotEmpty())
            assertTrue("Still anchoring at step ${frames.last()}", frames.last() < 45)
        }
        compose.mainClock.autoAdvance = true
    }

    @Test
    fun returningGalleryUsesCachedPicturesWithoutReloadingOrGrantingConsent() {
        val png = pictureBytes()
        val web = ReplyMedia("https://example.com/image.png", "Web", isImage = true)
        val reads = mutableSetOf<String>()
        val loads = mutableListOf<String>()
        compose.setContent {
            hermesTheme(AccentPalette.Blue)(ColorScheme.Dark) {
                CompositionLocalProvider(
                    LocalCachedMedia provides { source -> reads.add(source); png },
                    LocalMediaLoader provides { source -> loads.add(source); null },
                ) {
                    ReplyMediaList(pictures + web)
                }
            }
        }
        compose.onNode(hasContentDescription("Coast") and hasClickAction() and !isSelectable()).assertExists()
        compose.runOnIdle {
            assertEquals(pictures.map { it.source }.toSet(), reads)
            assertTrue(loads.isEmpty())
        }
        thumbnail("Web").performClick()
        compose.runOnIdle { assertTrue(web.source !in reads && loads.isEmpty()) }
    }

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

    @Test
    fun theViewerCanPinchAfterOneFingerStartsToMove() {
        openFirstPicture()
        val viewport = compose.onNode(isDialog())
        assertEquals(Color.Black, viewerPixel(verticalDivisor = 5))
        viewport.performTouchInput {
            val spread = Offset(width * 0.16f, 0f)
            down(0, center - spread)
            moveTo(0, center - spread * 1.45f)
            down(1, center + spread)
            updatePointerTo(0, center - spread * 2.7f)
            updatePointerTo(1, center + spread * 2.7f)
            move(delayMillis = 48)
            up(1)
            up(0)
        }
        compose.onNode(inViewer and hasContentDescription("Coast") and !isSelectable()).assertExists()
        compose.waitUntil(5_000) { viewerPixel(verticalDivisor = 5) == Color.Red }
    }

    @Test
    fun swipesWorkAfterPinchingBackToNearFit() {
        openFirstPicture()
        val viewport = compose.onNode(isDialog())
        viewport.performTouchInput {
            val spread = Offset(width * 0.2f, 0f)
            down(0, center - spread)
            down(1, center + spread)
            updatePointerTo(0, center - spread * 1.8f)
            updatePointerTo(1, center + spread * 1.8f)
            move(delayMillis = 48)
            updatePointerTo(0, center - spread * 1.03f)
            updatePointerTo(1, center + spread * 1.03f)
            move(delayMillis = 48)
            up(1)
            up(0)
        }
        viewport.performTouchInput { swipeLeft() }
        compose.waitUntilExactlyOneExists(inViewer and hasContentDescription("Hills") and !isSelectable(), 5_000)
    }

    @Test
    fun aShortFastFlickMovesOneImageWhileASlowDragStaysPut() {
        showReply()
        val coast = hasContentDescription("Coast") and hasClickAction() and !isSelectable()
        compose.waitUntilExactlyOneExists(coast, 5_000)
        val preview = compose.onNode(coast)
        preview.performTouchInput { swipe(center, center - Offset(32f, 0f), durationMillis = 320) }
        thumbnail("Coast").assertIsSelected()
        preview.performTouchInput { swipe(center, center - Offset(32f, 0f), durationMillis = 30) }
        thumbnail("Hills").assertIsSelected()
    }

    @Test
    fun aViewerDragDoesNotGrantWebImageConsentOrToggleTheControls() {
        val remote = ReplyMedia("https://example.com/image.png", "Web", isImage = true)
        var remoteLoads = 0
        showReply(media = listOf(pictures.first(), remote, pictures.last())) {
            if (it == remote.source) remoteLoads++
        }
        openFirstPreview()
        compose.onNode(inViewer and isSelectable() and hasContentDescription(remote.name)).performClick()
        val consent = inViewer and hasText("example.com", substring = true) and hasClickAction()
        compose.waitUntilExactlyOneExists(consent, 5_000)
        val card = compose.onNode(consent)
        card.performTouchInput { swipe(center, center + Offset(32f, 0f), durationMillis = 320) }
        compose.onNode(inViewer and hasContentDescription("Save")).assertExists()
        card.assertExists()
        card.performTouchInput {
            down(0, center - Offset(12f, 0f))
            moveTo(0, center - Offset(40f, 0f))
            down(1, center + Offset(12f, 0f))
            up(1)
            up(0)
        }
        card.assertExists()
        card.performTouchInput { swipeRight() }
        compose.waitUntilExactlyOneExists(inViewer and hasContentDescription("Coast") and !isSelectable(), 5_000)
        compose.runOnIdle { assertEquals(0, remoteLoads) }
    }

    @Test
    fun aPictureFinishingItsLoadDoesNotCancelAnActiveSwipe() {
        val png = pictureBytes()
        val firstBytes = CompletableDeferred<ByteArray>()
        val first = pictures.first()
        val request = ViewerImage(first.name, first.source, gallery = ViewerGallery(pictures, ReplyImageGalleryState()))
        compose.setContent {
            hermesTheme(AccentPalette.Blue)(ColorScheme.Dark) {
                CompositionLocalProvider(LocalMediaLoader provides { source ->
                    if (source == first.source) firstBytes.await() else png
                }) {
                    ImageViewer(request, onDismiss = {})
                }
            }
        }
        val viewport = compose.onNode(isDialog())
        viewport.performTouchInput {
            down(center + Offset(80f, 0f))
            moveTo(center + Offset(40f, 0f))
        }
        compose.runOnIdle { firstBytes.complete(png) }
        compose.waitUntilExactlyOneExists(inViewer and hasContentDescription(first.name) and !isSelectable(), 5_000)
        viewport.performTouchInput {
            moveTo(center - Offset(80f, 0f))
            up()
        }
        compose.waitUntilExactlyOneExists(inViewer and hasContentDescription("Hills") and !isSelectable(), 5_000)
    }

    private fun openFirstPicture() {
        showReply()
        openFirstPreview()
    }

    private fun openFirstPreview() {
        val preview = hasContentDescription("Coast") and hasClickAction() and !isSelectable()
        compose.waitUntilExactlyOneExists(preview, 5_000)
        compose.onNode(preview).performClick()
        compose.waitUntilExactlyOneExists(inViewer and hasContentDescription("Coast") and !isSelectable(), 5_000)
    }

    private fun viewerPixel(verticalDivisor: Int = 2): Color {
        val pixels = compose.onNode(isDialog()).captureToImage().toPixelMap()
        return pixels[pixels.width / 4, pixels.height / verticalDivisor]
    }

    private fun thumbnail(name: String) = compose.onNode(isSelectable() and hasContentDescription(name))

    private fun showReply(
        layoutDirection: LayoutDirection = LayoutDirection.Ltr,
        media: List<ReplyMedia> = pictures,
        onLoad: (String) -> Unit = {},
    ) {
        val png = pictureBytes()
        compose.setContent {
            hermesTheme(AccentPalette.Blue)(ColorScheme.Dark) {
                val scroll = rememberScrollState()
                scrollPosition = { scroll.value }
                var viewer by remember { mutableStateOf<ViewerImage?>(null) }
                CompositionLocalProvider(
                    LocalLayoutDirection provides layoutDirection,
                    LocalMediaLoader provides { source -> onLoad(source); png },
                    LocalOpenImage provides { viewer = it },
                ) {
                    Column(Modifier.verticalScroll(scroll)) {
                        ReplyMediaList(media)
                        Spacer(Modifier.height(800.dp))
                    }
                    viewer?.let { ImageViewer(it) { viewer = null } }
                }
            }
        }
    }
    @Test
    fun overwritingASamePathImageShowsUpdatedPixelsOnAndroidWithoutRedownloadingOnRemount() {
        val path = "/opt/data/cache/scratch/repro.png"
        val item = ReplyMedia(path, "repro.png", isImage = true)
        val redPng = solidPictureBytes(AndroidColor.RED)
        val bluePng = solidPictureBytes(AndroidColor.BLUE)
        var currentOnDisk = redPng
        var fetches = 0
        val cacheMap = mutableMapOf<Pair<String?, String>, ByteArray>()
        val mediaCache = object : MediaCache {
            override fun cached(source: String, scope: String?): ByteArray? = cacheMap[scope to source]
            override suspend fun load(source: String, scope: String?): ByteArray? =
                cacheMap[scope to source] ?: run {
                    fetches++
                    currentOnDisk.also { cacheMap[scope to source] = it }
                }
            override suspend fun download(source: String): ByteArray? {
                fetches++
                return currentOnDisk
            }
        }
        var showSecond by mutableStateOf(false)
        var showSecondVisible by mutableStateOf(true)
        var viewer by mutableStateOf<ViewerImage?>(null)

        compose.setContent {
            hermesTheme(AccentPalette.Blue)(ColorScheme.Dark) {
                CompositionLocalProvider(
                    LocalMediaCache provides mediaCache,
                    LocalMediaLoader provides { mediaCache.load(it, null) },
                    LocalCachedMedia provides { mediaCache.cached(it, null) },
                    LocalOpenImage provides { viewer = it },
                ) {
                    Column {
                        Box(Modifier.testTag("msg1")) {
                            ReplyMediaList(listOf(item), messageKey = "m1", mediaScope = "m1#1")
                        }
                        if (showSecond && showSecondVisible) {
                            Box(Modifier.testTag("msg2")) {
                                ReplyMediaList(listOf(item), messageKey = "m2", mediaScope = "m2#1")
                            }
                        }
                    }
                    viewer?.let { ImageViewer(it) { viewer = null } }
                }
            }
        }

        val msg1Image = hasAnyAncestor(hasTestTag("msg1")) and hasContentDescription("repro.png") and !isSelectable()
        val msg2Image = hasAnyAncestor(hasTestTag("msg2")) and hasContentDescription("repro.png") and !isSelectable()
        compose.waitUntilExactlyOneExists(msg1Image, 5_000)
        val msg1Color = centerPixel(compose.onNode(msg1Image).captureToImage().toPixelMap())
        assertTrue("Expected red for message 1, got $msg1Color", msg1Color.red > 0.8f && msg1Color.blue < 0.2f)
        assertEquals(1, fetches)

        compose.runOnIdle {
            currentOnDisk = bluePng
            showSecond = true
        }
        compose.waitUntilExactlyOneExists(msg2Image, 5_000)
        val msg2Color = centerPixel(compose.onNode(msg2Image).captureToImage().toPixelMap())
        assertTrue("Expected blue for message 2, got $msg2Color", msg2Color.blue > 0.8f && msg2Color.red < 0.2f)
        assertEquals(2, fetches)

        // Opening message 2 in ImageViewer shows the updated blue bytes from its scope cache without refetching.
        compose.onNode(msg2Image).performClick()
        val viewerImage = inViewer and hasContentDescription("repro.png") and !isSelectable()
        compose.waitUntilExactlyOneExists(viewerImage, 5_000)
        val viewerColor = centerPixel(compose.onNode(viewerImage).captureToImage().toPixelMap())
        assertTrue("Expected blue in ImageViewer, got $viewerColor", viewerColor.blue > 0.8f && viewerColor.red < 0.2f)
        assertEquals(2, fetches)

        // Remounting message 2 hits cache with zero extra downloads.
        compose.runOnIdle {
            viewer = null
            showSecondVisible = false
        }
        compose.waitForIdle()
        compose.runOnIdle { showSecondVisible = true }
        compose.waitUntilExactlyOneExists(msg2Image, 5_000)
        assertEquals(2, fetches)
    }

    @Test
    fun multiImageGalleryThumbnailsAndNonImageReplyFileReflectOverwritesOnAndroid() {
        val pathA = "/opt/data/cache/scratch/a.png"
        val pathB = "/opt/data/cache/scratch/b.png"
        val docPath = "/opt/data/cache/scratch/report.txt"
        val itemA = ReplyMedia(pathA, "a.png", isImage = true)
        val itemB = ReplyMedia(pathB, "b.png", isImage = true)
        val docItem = ReplyMedia(docPath, "report.txt", isImage = false)
        val redPng = solidPictureBytes(AndroidColor.RED)
        val bluePng = solidPictureBytes(AndroidColor.BLUE)
        val greenPng = solidPictureBytes(AndroidColor.GREEN)
        var currentA: ByteArray? = redPng
        var currentDoc = "v1".encodeToByteArray()
        val downloadedDocs = mutableListOf<String>()
        val cacheMap = mutableMapOf<Pair<String?, String>, ByteArray>()
        val mediaCache = object : MediaCache {
            override fun cached(source: String, scope: String?): ByteArray? = cacheMap[scope to source]
            override suspend fun load(source: String, scope: String?): ByteArray? =
                cacheMap[scope to source] ?: when (source) {
                    pathA -> currentA?.also { cacheMap[scope to source] = it }
                    pathB -> greenPng.also { cacheMap[scope to source] = it }
                    else -> "stale".encodeToByteArray()
                }
            override suspend fun download(source: String): ByteArray? {
                val bytes = currentDoc
                downloadedDocs += bytes.decodeToString()
                return bytes
            }
        }
        var scope by mutableStateOf("m1#1")
        val notices = mutableListOf<String>()

        compose.setContent {
            hermesTheme(AccentPalette.Blue)(ColorScheme.Dark) {
                CompositionLocalProvider(
                    LocalMediaCache provides mediaCache,
                    LocalMediaLoader provides { mediaCache.load(it, null) },
                    LocalCachedMedia provides { mediaCache.cached(it, null) },
                    LocalNotice provides { notices += it },
                ) {
                    ReplyMediaList(listOf(itemA, itemB, docItem), messageKey = "m1", mediaScope = scope)
                }
            }
        }

        val thumbA = hasContentDescription("a.png") and isSelectable()
        compose.waitUntil(5_000) {
            compose.onAllNodes(thumbA).fetchSemanticsNodes().size == 1 &&
                centerPixel(compose.onNode(thumbA).captureToImage().toPixelMap()).red > 0.8f
        }

        // Overwrite a.png and advance revision: thumbnail updates to blue.
        compose.runOnIdle {
            currentA = bluePng
            scope = "m1#2"
        }
        compose.waitUntil(5_000) {
            centerPixel(compose.onNode(thumbA).captureToImage().toPixelMap()).blue > 0.8f
        }

        // If a later revision fails to fetch (file deleted), thumbnail retains the blue pixels.
        compose.runOnIdle {
            currentA = null
            scope = "m1#3"
        }
        compose.waitForIdle()
        val retainedColor = centerPixel(compose.onNode(thumbA).captureToImage().toPixelMap())
        assertTrue("Expected thumbnail to keep blue on failed refresh, got $retainedColor", retainedColor.blue > 0.8f && retainedColor.red < 0.2f)

        // Clicking Save on non-image ReplyFile downloads fresh bytes every time on Android.
        val saveDoc = hasContentDescription("Save report.txt")
        compose.onNode(saveDoc).performClick()
        compose.waitUntil(5_000) { downloadedDocs.size == 1 && notices.size == 1 }
        assertEquals(listOf("v1"), downloadedDocs)

        compose.runOnIdle { currentDoc = "v2".encodeToByteArray() }
        compose.onNode(saveDoc).performClick()
        compose.waitUntil(5_000) { downloadedDocs.size == 2 && notices.size == 2 }
        assertEquals(listOf("v1", "v2"), downloadedDocs)
    }

    private fun centerPixel(pixels: androidx.compose.ui.graphics.PixelMap): Color =
        pixels[pixels.width / 2, pixels.height / 2]

    private fun solidPictureBytes(color: Int): ByteArray = ByteArrayOutputStream().use { bytes ->
        val pixels = IntArray(64 * 64) { color }
        Bitmap.createBitmap(pixels, 64, 64, Bitmap.Config.ARGB_8888)
            .compress(Bitmap.CompressFormat.PNG, 100, bytes)
        bytes.toByteArray()
    }

    private fun pictureBytes(): ByteArray = ByteArrayOutputStream().use { bytes ->
        val stripes = IntArray(16 * 12) { if (it % 16 < 8) AndroidColor.RED else AndroidColor.GREEN }
        Bitmap.createBitmap(stripes, 16, 12, Bitmap.Config.ARGB_8888)
            .compress(Bitmap.CompressFormat.PNG, 100, bytes)
        bytes.toByteArray()
    }
}
