package dev.hermeskotlin.ui.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.input.key.Key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.click
import androidx.compose.ui.test.doubleClick
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isSelectable
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.test.v2.runDesktopComposeUiTest
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import androidx.compose.ui.unit.width
import com.composeunstyled.Text
import dev.hermeskotlin.core.chat.AttachmentKind
import dev.hermeskotlin.core.chat.ChatMessage
import dev.hermeskotlin.core.chat.ChatState
import dev.hermeskotlin.core.chat.GeneratedImage
import dev.hermeskotlin.core.chat.ReplyMedia
import dev.hermeskotlin.core.chat.ShownAttachment
import dev.hermeskotlin.core.chat.ToolActivity
import dev.hermeskotlin.core.media.GatewayFile
import dev.hermeskotlin.designsystem.HermesTheme
import dev.hermeskotlin.designsystem.LocalDesktopLayout
import dev.hermeskotlin.ui.preview.HeraldPreview
import dev.hermeskotlin.ui.preview.PreviewChatActions
import dev.hermeskotlin.ui.preview.PreviewScene
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import javax.imageio.ImageIO
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class ReplyImageGalleryTest {
    @Test
    fun svgSketchOpensFromTheReply() = runDesktopComposeUiTest(width = 480, height = 360) {
        val diagram = ReplyMedia("/diagram.svg", "diagram.svg", isImage = true)
        val svg = """<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 240 120">
            <rect width="240" height="120" fill="#eef2ff"/>
            <path d="M50 60H190" stroke="#344567" stroke-width="4"/>
            <circle cx="50" cy="60" r="18" fill="#139887"/>
            <circle cx="120" cy="60" r="22" fill="#0044ff"/>
            <circle cx="190" cy="60" r="18" fill="#139887"/>
        </svg>""".encodeToByteArray()
        setContent {
            HermesTheme {
                var request by remember { mutableStateOf<ViewerImage?>(null) }
                CompositionLocalProvider(LocalMediaLoader provides { svg }, LocalOpenImage provides { request = it }) {
                    ReplyMediaList(listOf(diagram))
                    request?.let { ImageViewer(it) { request = null } }
                }
            }
        }
        val image = hasContentDescription(diagram.name) and !isSelectable()
        waitUntil { onAllNodes(image and hasClickAction()).fetchSemanticsNodes().size == 1 }
        val preview = onNode(image and hasClickAction())
        val color = centerPixel(preview.captureToImage().toPixelMap())
        assertTrue(color.blue > 0.9f && color.red < 0.1f)
        preview.performClick()
        waitUntil { onAllNodes(image and hasAnyAncestor(isDialog())).fetchSemanticsNodes().size == 1 }
    }

    @Test
    fun dockedThreadKeepsSamePathImagesSeparate() = threadImages(true)

    @Test
    fun fullPageThreadKeepsSamePathImagesSeparate() = threadImages(false)

    private fun threadImages(docked: Boolean) = runDesktopComposeUiTest(width = 480, height = 1100) {
        val path = "/opt/data/cache/scratch/repro.png"
        val first = ChatMessage.Assistant("first", "First\nMEDIA:$path", reactionRowId = 1)
        val second = ChatMessage.Assistant("second", "Second\nMEDIA:$path", replyThreadRoot = 1)
        var chat by mutableStateOf(ChatState(historyLoaded = true, messages = listOf(first)))
        val cache = mutableMapOf<String?, ByteArray>()
        var bytes = png(64, 64, 0xFF0000)
        val actions = object : ChatActions by PreviewChatActions() {
            override fun cachedMedia(source: String, scope: String?) = cache[scope]
            override suspend fun loadMedia(source: String, scope: String?) = cache.getOrPut(scope) { bytes }
        }
        setContent {
            HermesTheme {
                CompositionLocalProvider(LocalDesktopLayout provides docked, LocalMediaLoader provides { actions.loadMedia(it) }) {
                    BotReplyThreadPane(chat, 1, remember { TextFieldState() }, true, actions,
                        onClose = {}, onSend = { _, _, _ -> }, onRetrySync = {}, docked = docked)
                }
            }
        }
        val images = onAllNodes(hasContentDescription("repro.png") and !isSelectable())
        waitUntil { images.fetchSemanticsNodes().size == 1 }
        assertTrue(centerPixel(images[0].captureToImage().toPixelMap()).red > 0.8f)
        runOnIdle {
            bytes = png(64, 64, 0x0000FF)
            chat = chat.copy(messages = listOf(first, second))
        }
        waitUntil { images.fetchSemanticsNodes().size == 2 }
        assertTrue(centerPixel(images[0].captureToImage().toPixelMap()).red > 0.8f)
        assertTrue(centerPixel(images[1].captureToImage().toPixelMap()).blue > 0.8f, "Second reply reused the first image")
    }

    @Test
    fun galleryCentersAndResizesWithTheConversation() = runDesktopComposeUiTest(width = 900, height = 1250) {
        val width = mutableStateOf(900.dp)
        val height = mutableStateOf(1250.dp)
        val portrait = png(90, 120)
        setContent {
            Box(Modifier.size(width.value, height.value)) {
                CompositionLocalProvider(LocalDesktopLayout provides true) {
                    HeraldPreview(PreviewScene.ImageGallery, galleryMediaLoader = { portrait })
                }
            }
        }
        val picture = hasContentDescription("alpine-lake.jpg") and hasClickAction() and !isSelectable()
        waitUntil { onAllNodes(picture).fetchSemanticsNodes().size == 1 }
        fun frame() = onNode(picture).getUnclippedBoundsInRoot()
        assertEquals(560.dp, frame().width)
        assertEquals(170.dp, frame().left)
        assertEquals(480.dp, frame().height)

        runOnIdle { height.value = 740.dp }
        val middle = frame()
        assertEquals(560.dp, middle.width)
        runOnIdle { height.value = 640.dp }
        assertEquals(middle.height - 60.dp, frame().height)

        runOnIdle { height.value = 400.dp }
        assertEquals(160.dp, frame().height)
        runOnIdle { width.value = 360.dp }
        assertEquals(328.dp, frame().width)
        assertEquals(16.dp, frame().left)
    }

    @Test
    fun selectingAThumbnailChangesThePreviewAndStaysSelectedAsImagesArrive() = runComposeUiTest {
        val coast = ReplyMedia("/coast.png", "Coast", isImage = true)
        val hills = ReplyMedia("/hills.png", "Hills", isImage = true)
        val notes = ReplyMedia("/notes.pdf", "notes.pdf", isImage = false)
        val reply = listOf(coast, hills, notes)
        val generated = mutableStateOf(emptyList<ReplyMedia>())
        var opened: ViewerImage? = null
        setContent {
            HermesTheme {
                CompositionLocalProvider(LocalMediaLoader provides { png }, LocalOpenImage provides { opened = it }) {
                    val state = remember { ReplyImageGalleryState() }
                    val gallery = replyGalleryImages(generated.value + reply)
                    Column {
                        if (generated.value.isNotEmpty()) ReplyMediaList(generated.value, gallery, imageState = state)
                        ReplyMediaList(reply, gallery, showGallery = generated.value.isEmpty(), imageState = state)
                    }
                }
            }
        }
        val coastThumbnail = onNode(isSelectable() and hasContentDescription(coast.name))
        val hillsThumbnail = onNode(isSelectable() and hasContentDescription(hills.name))
        coastThumbnail.assertIsSelected()
        hillsThumbnail.assertIsNotSelected()
        onNodeWithText(notes.name).assertExists()
        hillsThumbnail.performClick()
        coastThumbnail.assertIsNotSelected()
        hillsThumbnail.assertIsSelected()
        runOnIdle { generated.value = listOf(ReplyMedia("/dunes.png", "Dunes", isImage = true, generated = true)) }
        hillsThumbnail.assertIsSelected()
        val preview = hasContentDescription(hills.name) and hasClickAction() and !isSelectable()
        waitUntil { onAllNodes(preview).fetchSemanticsNodes().size == 1 }
        onNode(preview).performClick()
        runOnIdle { assertEquals(hills.source, opened?.source) }
    }

    @Test
    fun aReplyKeepsItsFirstPreviewWhileImagesArriveOneAtATime() = runComposeUiTest {
        val coast = ReplyMedia("/coast.png", "Coast", isImage = true)
        val hills = ReplyMedia("/hills.png", "Hills", isImage = true)
        val dunes = ReplyMedia("/dunes.png", "Dunes", isImage = true)
        val pictures = mutableStateOf(listOf(coast))
        val pending = CompletableDeferred<ByteArray>()
        var firstLoad = true
        setContent {
            HermesTheme {
                CompositionLocalProvider(LocalMediaLoader provides {
                    if (it == coast.source && firstLoad) {
                        firstLoad = false
                        png
                    } else pending.await()
                }) {
                    ReplyMediaList(pictures.value)
                }
            }
        }
        val preview = hasContentDescription(coast.name) and !isSelectable()
        waitUntil { onAllNodes(preview).fetchSemanticsNodes().size == 1 }
        val frame = onNode(preview).fetchSemanticsNode().boundsInRoot
        for (picture in listOf(hills, dunes)) {
            runOnIdle { pictures.value += picture }
            onNode(isSelectable() and hasContentDescription(picture.name)).assertExists()
            assertEquals(frame, onNode(preview).fetchSemanticsNode().boundsInRoot)
            onNode(isSelectable() and hasContentDescription(coast.name)).assertIsSelected()
        }
        runOnIdle { pending.complete(png) }
    }

    @Test
    fun aGeneratedPictureCanMoveTheGalleryWithoutReloadingItsPreview() = runComposeUiTest {
        val coast = ReplyMedia("/coast.png", "Coast", isImage = true)
        val dunes = ReplyMedia("/dunes.png", "Dunes", isImage = true, generated = true)
        val generated = mutableStateOf(emptyList<ReplyMedia>())
        val pending = CompletableDeferred<ByteArray>()
        var firstLoad = true
        setContent {
            HermesTheme {
                CompositionLocalProvider(LocalMediaLoader provides {
                    if (it == coast.source && firstLoad) {
                        firstLoad = false
                        png
                    } else pending.await()
                }) {
                    val state = remember { ReplyImageGalleryState() }
                    val gallery = replyGalleryImages(generated.value + coast)
                    Column {
                        if (generated.value.isNotEmpty()) ReplyMediaList(generated.value, gallery, imageState = state)
                        Text("Here are the pictures.")
                        ReplyMediaList(listOf(coast), gallery, showGallery = generated.value.isEmpty(), imageState = state)
                    }
                }
            }
        }
        val preview = hasContentDescription(coast.name) and !isSelectable()
        waitUntil { onAllNodes(preview).fetchSemanticsNodes().size == 1 }
        val height = onNode(preview).fetchSemanticsNode().boundsInRoot.height
        runOnIdle { generated.value = listOf(dunes) }
        onNode(isSelectable() and hasContentDescription(dunes.name)).assertExists()
        onNode(isSelectable() and hasContentDescription(coast.name)).assertIsSelected()
        assertEquals(height, onNode(preview).fetchSemanticsNode().boundsInRoot.height)
        runOnIdle { pending.complete(png) }
    }

    @Test
    fun morePicturesAppearInAnAlreadyOpenFullScreenGallery() = runDesktopComposeUiTest(width = 900, height = 600) {
        val coast = ReplyMedia("/coast.png", "Coast", isImage = true)
        val hills = ReplyMedia("/hills.png", "Hills", isImage = true)
        val dunes = ReplyMedia("/dunes.png", "Dunes", isImage = true)
        val pictures = mutableStateOf(listOf(coast))
        setContent {
            HermesTheme {
                var request by remember { mutableStateOf<ViewerImage?>(null) }
                CompositionLocalProvider(LocalMediaLoader provides { png }, LocalOpenImage provides { request = it }) {
                    ReplyMediaList(pictures.value)
                    request?.let { ImageViewer(it) { request = null } }
                }
            }
        }
        val preview = hasContentDescription(coast.name) and hasClickAction() and !isSelectable()
        waitUntil { onAllNodes(preview).fetchSemanticsNodes().size == 1 }
        onNode(preview).performClick()
        val inDialog = hasAnyAncestor(isDialog())
        val first = inDialog and isSelectable() and hasContentDescription(coast.name)
        onNode(first).assertDoesNotExist()
        runOnIdle { pictures.value += hills }
        onNode(first).assertIsSelected()
        runOnIdle { pictures.value += dunes }
        val third = onNode(inDialog and isSelectable() and hasContentDescription(dunes.name))
        third.performClick()
        third.assertIsSelected()
        waitUntil {
            onAllNodes(inDialog and !isSelectable() and hasContentDescription(dunes.name)).fetchSemanticsNodes().size == 1
        }
    }

    @Test
    fun aPortraitIsUsableInAGalleryThatStartsWithAPanorama() = runComposeUiTest {
        val panorama = ReplyMedia("/panorama.png", "Panorama", isImage = true)
        val portrait = ReplyMedia("/portrait.png", "Portrait", isImage = true)
        val panoramaBytes = png(1280, 1)
        val portraitBytes = png(8, 20)
        setContent {
            HermesTheme {
                CompositionLocalProvider(LocalMediaLoader provides { if (it == panorama.source) panoramaBytes else portraitBytes }) {
                    ReplyMediaList(listOf(panorama, portrait))
                }
            }
        }
        val first = hasContentDescription(panorama.name) and !isSelectable()
        val next = hasContentDescription(portrait.name) and !isSelectable()
        waitUntil { onAllNodes(first).fetchSemanticsNodes().size == 1 }
        val frame = onNode(first).fetchSemanticsNode().boundsInRoot
        onNode(isSelectable() and hasContentDescription(portrait.name)).performClick()
        waitUntil { onAllNodes(next).fetchSemanticsNodes().size == 1 }
        val portraitFrame = onNode(next).fetchSemanticsNode().boundsInRoot
        assertEquals(frame, portraitFrame)
        assertTrue(portraitFrame.height >= 144f, "Portrait preview was only ${portraitFrame.height}px high")
    }

    @Test
    fun anImageLoadExceptionDoesNotPreventSelectingTheNextPicture() = runComposeUiTest {
        val missing = ReplyMedia("/missing.png", "Missing", isImage = true)
        val coast = ReplyMedia("/coast.png", "Coast", isImage = true)
        setContent {
            HermesTheme {
                CompositionLocalProvider(LocalMediaLoader provides {
                    if (it == missing.source) throw IllegalStateException("Image unavailable")
                    png
                }) {
                    ReplyMediaList(listOf(missing, coast))
                }
            }
        }
        waitUntil { onAllNodes(hasText("Missing", substring = true)).fetchSemanticsNodes().isNotEmpty() }
        onNode(isSelectable() and hasContentDescription(coast.name)).performClick()
        val preview = hasContentDescription(coast.name) and !isSelectable()
        waitUntil { onAllNodes(preview).fetchSemanticsNodes().size == 1 }
    }

    @Test
    fun retryingThePreviewAlsoRefreshesItsThumbnail() = runDesktopComposeUiTest(width = 900, height = 600) {
        val coast = ReplyMedia("/coast.png", "Coast", isImage = true)
        val hills = ReplyMedia("/hills.png", "Hills", isImage = true)
        val green = png(16, 12, 0x00ff00)
        var available = false
        setContent {
            HermesTheme {
                CompositionLocalProvider(LocalMediaLoader provides {
                    delay(100)
                    if (it == coast.source && !available) null else green
                }) {
                    ReplyMediaList(listOf(coast, hills))
                }
            }
        }
        val retry = hasText("Coast", substring = true) and hasClickAction()
        val coastThumbnail = onNode(isSelectable() and hasContentDescription(coast.name))
        waitUntil { onAllNodes(retry).fetchSemanticsNodes().size == 1 }
        runOnIdle { available = true }
        onNode(retry).performClick()
        val preview = hasContentDescription(coast.name) and !isSelectable()
        waitUntil { onAllNodes(preview).fetchSemanticsNodes().size == 1 }
        waitUntil {
            val pixels = coastThumbnail.captureToImage().toPixelMap()
            pixels[pixels.width / 3, pixels.height / 3] == Color.Green
        }
    }

    @Test
    fun openingTheDefaultPictureKeepsItSelectedWhenAnEarlierPictureArrives() = runComposeUiTest {
        val coast = ReplyMedia("/coast.png", "Coast", isImage = true)
        val hills = ReplyMedia("/hills.png", "Hills", isImage = true)
        val dunes = ReplyMedia("/dunes.png", "Dunes", isImage = true, generated = true)
        val added = mutableStateOf(false)
        setContent {
            HermesTheme {
                CompositionLocalProvider(LocalMediaLoader provides { png }) {
                    val pictures = if (added.value) listOf(dunes, coast, hills) else listOf(coast, hills)
                    ReplyMediaList(pictures)
                }
            }
        }
        val preview = hasContentDescription(coast.name) and hasClickAction() and !isSelectable()
        waitUntil { onAllNodes(preview).fetchSemanticsNodes().size == 1 }
        onNode(preview).performClick()
        runOnIdle { added.value = true }
        onNode(isSelectable() and hasContentDescription(coast.name)).assertIsSelected()
    }

    @Test
    fun aWebThumbnailDoesNotLoadUntilThePreviewGetsConsent() = runComposeUiTest {
        val coast = ReplyMedia("/coast.png", "Coast", isImage = true)
        val web = ReplyMedia("https://example.com/hills.png", "Hills", isImage = true)
        val requests = mutableListOf<String>()
        setContent {
            HermesTheme {
                CompositionLocalProvider(LocalMediaLoader provides { source ->
                    requests.add(source)
                    delay(100)
                    png
                }) {
                    ReplyMediaList(listOf(coast, web))
                }
            }
        }
        val webThumbnail = onNode(isSelectable() and hasContentDescription(web.name))
        webThumbnail.performClick()
        runOnIdle { assertTrue(web.source !in requests) }
        onNodeWithText("example.com", substring = true).performClick()
        waitUntil { onAllNodes(hasContentDescription(web.name) and !isSelectable()).fetchSemanticsNodes().isNotEmpty() }
        runOnIdle { assertEquals(1, requests.count { it == web.source }) }
    }

    @Test
    fun fullScreenUsesTheSameSelectionAndTogglesBothOverlaysTogether() = runDesktopComposeUiTest(width = 900, height = 600) {
        val coast = ReplyMedia("/coast.png", "Coast", isImage = true)
        val hills = ReplyMedia("/hills.png", "Hills", isImage = true)
        setContent {
            HermesTheme {
                var request by remember { mutableStateOf<ViewerImage?>(null) }
                CompositionLocalProvider(LocalMediaLoader provides { png }, LocalOpenImage provides { request = it }) {
                    ReplyMediaList(listOf(coast, hills))
                    request?.let { ImageViewer(it) { request = null } }
                }
            }
        }

        val inDialog = hasAnyAncestor(isDialog())
        val coastPreview = hasContentDescription(coast.name) and hasClickAction() and !isSelectable()
        waitUntil { onAllNodes(coastPreview).fetchSemanticsNodes().size == 1 }
        onNode(coastPreview).performClick()
        val thumbnails = inDialog and isSelectable()
        val hillsInViewer = onNode(thumbnails and hasContentDescription(hills.name))
        val save = onNodeWithContentDescription("Save")
        hillsInViewer.performClick()
        hillsInViewer.assertIsSelected()
        val largeHills = inDialog and hasContentDescription(hills.name) and !isSelectable()
        waitUntil { onAllNodes(largeHills).fetchSemanticsNodes().isNotEmpty() }
        val picture = onNode(largeHills)
        picture.performMouseInput { click(center) }
        mainClock.advanceTimeBy(400)
        hillsInViewer.assertDoesNotExist()
        save.assertDoesNotExist()
        picture.performMouseInput { moveTo(center + Offset(30f, 0f)) }
        save.assertDoesNotExist()
        picture.performMouseInput { click(center) }
        mainClock.advanceTimeBy(400)
        hillsInViewer.assertIsSelected()
        save.assertExists()
        picture.performKeyInput { pressKey(Key.DirectionLeft) }
        onNode(thumbnails and hasContentDescription(coast.name)).assertIsSelected()
        hillsInViewer.performClick()
        onNodeWithContentDescription("Close").performClick()
        onNode(isSelectable() and hasContentDescription(hills.name)).assertIsSelected()
    }

    @Test
    fun aWebThumbnailInTheViewerAlsoNeedsConsentBeforeLoading() = runDesktopComposeUiTest(width = 900, height = 600) {
        val coast = ReplyMedia("/coast.png", "Coast", isImage = true)
        val web = ReplyMedia("https://example.com/hills.png", "Hills", isImage = true)
        val requests = mutableListOf<String>()
        setContent {
            HermesTheme {
                var request by remember { mutableStateOf<ViewerImage?>(null) }
                CompositionLocalProvider(
                    LocalMediaLoader provides { source -> requests.add(source); png },
                    LocalOpenImage provides { request = it },
                ) {
                    ReplyMediaList(listOf(coast, web))
                    request?.let { ImageViewer(it) { request = null } }
                }
            }
        }
        val coastPreview = hasContentDescription(coast.name) and hasClickAction() and !isSelectable()
        waitUntil { onAllNodes(coastPreview).fetchSemanticsNodes().size == 1 }
        onNode(coastPreview).performClick()
        val inDialog = hasAnyAncestor(isDialog())
        onNode(inDialog and isSelectable() and hasContentDescription(web.name)).performClick()
        runOnIdle { assertTrue(web.source !in requests) }
        onNodeWithContentDescription("Save").assertIsNotEnabled()
        onNode(inDialog and hasText("example.com", substring = true)).performClick()
        waitUntil { onAllNodes(inDialog and hasContentDescription(web.name) and !isSelectable()).fetchSemanticsNodes().isNotEmpty() }
        runOnIdle { assertTrue(web.source in requests) }
    }

    @Test
    fun chatGalleryKeepsItsPreviewAndBoundsWhileSwitchingAspectRatios() = runComposeUiTest {
        val coast = ReplyMedia("/coast.png", "Coast", isImage = true)
        val hills = ReplyMedia("/hills.png", "Hills", isImage = true)
        val next = CompletableDeferred<ByteArray>()
        setContent {
            HermesTheme {
                CompositionLocalProvider(LocalMediaLoader provides { if (it == coast.source) png else next.await() }) {
                    ReplyMediaList(listOf(coast, hills))
                }
            }
        }
        val coastPreview = hasContentDescription(coast.name) and !isSelectable()
        val hillsPreview = hasContentDescription(hills.name) and !isSelectable()
        waitUntil { onAllNodes(coastPreview).fetchSemanticsNodes().size == 1 }
        val before = onNode(coastPreview).fetchSemanticsNode().boundsInRoot
        onNode(isSelectable() and hasContentDescription(hills.name)).performClick()
        onNode(coastPreview).assertExists()
        onNode(hillsPreview).assertDoesNotExist()
        runOnIdle { next.complete(png(8, 20)) }
        waitUntil { onAllNodes(hillsPreview).fetchSemanticsNodes().size == 1 }
        assertEquals(before, onNode(hillsPreview).fetchSemanticsNode().boundsInRoot)
    }

    @Test
    fun tallGalleryPreviewDoesNotPaintOverTheReplyAboveIt() = runDesktopComposeUiTest(width = 900, height = 720) {
        val portrait = ReplyMedia("/portrait.png", "Portrait", isImage = true)
        val landscape = ReplyMedia("/landscape.png", "Landscape", isImage = true)
        val portraitBytes = png(8, 20)
        setContent {
            HermesTheme {
                CompositionLocalProvider(LocalMediaLoader provides { if (it == portrait.source) portraitBytes else png }) {
                    Column {
                        Box(Modifier.size(420.dp, 72.dp).background(Color.Magenta).testTag("reply above gallery")) {
                            Text("Here are the images.")
                        }
                        ReplyMediaList(listOf(portrait, landscape))
                    }
                }
            }
        }
        val preview = hasContentDescription(portrait.name) and !isSelectable()
        waitUntil { onAllNodes(preview).fetchSemanticsNodes().size == 1 }
        val reply = onNodeWithTag("reply above gallery").captureToImage().toPixelMap()
        assertEquals(Color.Magenta, reply[reply.width / 2, reply.height - 2])
    }

    @Test
    fun aPanoramaKeepsAUsablePreviewHitTarget() = runComposeUiTest {
        val panorama = ReplyMedia("/panorama.png", "Panorama", isImage = true)
        val landscape = ReplyMedia("/landscape.png", "Landscape", isImage = true)
        val panoramaBytes = png(1280, 1)
        setContent {
            HermesTheme {
                CompositionLocalProvider(LocalMediaLoader provides { if (it == panorama.source) panoramaBytes else png }) {
                    ReplyMediaList(listOf(panorama, landscape))
                }
            }
        }
        val preview = hasContentDescription(panorama.name) and !isSelectable()
        waitUntil { onAllNodes(preview).fetchSemanticsNodes().size == 1 }
        assertTrue(onNode(preview).fetchSemanticsNode().boundsInRoot.height >= 36f)
    }

    @Test
    fun inlineActionsWaitForTheSelectedImageToReplaceThePreviousImage() = runDesktopComposeUiTest(width = 900, height = 600) {
        val coast = ReplyMedia("/coast.png", "Coast", isImage = true)
        val hills = ReplyMedia("/hills.png", "Hills", isImage = true)
        val next = CompletableDeferred<ByteArray>()
        setContent {
            HermesTheme {
                CompositionLocalProvider(LocalMediaLoader provides { if (it == coast.source) png else next.await() }) {
                    ReplyMediaList(listOf(coast, hills))
                }
            }
        }
        val coastPicture = hasContentDescription(coast.name) and !isSelectable()
        waitUntil { onAllNodes(coastPicture).fetchSemanticsNodes().size == 1 }
        onNode(isSelectable() and hasContentDescription(hills.name)).performClick()
        onNode(coastPicture).performMouseInput { moveTo(center) }
        onNodeWithContentDescription("Save Hills").assertIsNotEnabled()
        onNodeWithContentDescription("Open in app: Hills").assertIsNotEnabled()
        runOnIdle { next.complete(png(8, 20)) }
        waitUntil { onAllNodes(hasContentDescription(hills.name) and !isSelectable()).fetchSemanticsNodes().size == 1 }
        onNodeWithContentDescription("Save Hills").assertIsEnabled()
        onNodeWithContentDescription("Open in app: Hills").assertIsEnabled()
    }

    @Test
    fun fullScreenKeepsThePreviousPictureButDisablesSaveUntilTheNextIsReady() = runDesktopComposeUiTest(width = 900, height = 600) {
        val coast = ReplyMedia("/coast.png", "Coast", isImage = true)
        val hills = ReplyMedia("/hills.png", "Hills", isImage = true)
        val next = CompletableDeferred<ByteArray>()
        val gallery = ViewerGallery(listOf(coast, hills), ReplyImageGalleryState())
        val request = ViewerImage(coast.name, coast.source, gallery = gallery)
        setContent {
            HermesTheme {
                CompositionLocalProvider(LocalMediaLoader provides { if (it == coast.source) png else next.await() }) {
                    ImageViewer(request, onDismiss = {})
                }
            }
        }
        val coastPicture = hasContentDescription(coast.name) and !isSelectable()
        waitUntil { onAllNodes(coastPicture).fetchSemanticsNodes().size == 1 }
        onNode(isSelectable() and hasContentDescription(hills.name)).performClick()
        onNode(coastPicture).assertExists()
        onNodeWithContentDescription("Save").assertIsNotEnabled()
        runOnIdle { next.complete(png(8, 20)) }
        waitUntil { onAllNodes(hasContentDescription(hills.name) and !isSelectable()).fetchSemanticsNodes().size == 1 }
        onNode(coastPicture).assertDoesNotExist()
    }

    @Test
    fun doubleClickZoomsTheNewPictureAfterWaitingForItToLoad() = runDesktopComposeUiTest(width = 900, height = 600) {
        val coast = ReplyMedia("/coast.png", "Coast", isImage = true)
        val hills = ReplyMedia("/hills.png", "Hills", isImage = true)
        val next = CompletableDeferred<ByteArray>()
        val gallery = ViewerGallery(listOf(coast, hills), ReplyImageGalleryState())
        val request = ViewerImage(coast.name, coast.source, gallery = gallery)
        setContent {
            HermesTheme {
                CompositionLocalProvider(LocalMediaLoader provides { if (it == coast.source) png else next.await() }) {
                    ImageViewer(request, onDismiss = {})
                }
            }
        }
        val coastPicture = onNode(hasContentDescription(coast.name) and !isSelectable())
        val hillsPicture = onNode(hasContentDescription(hills.name) and !isSelectable())
        waitUntil { onAllNodes(hasContentDescription(coast.name) and !isSelectable()).fetchSemanticsNodes().size == 1 }
        onNode(isSelectable() and hasContentDescription(hills.name)).performClick()
        coastPicture.performMouseInput { click(center) }
        runOnIdle { next.complete(png(8, 20, 0x00ff00)) }
        waitUntil { onAllNodes(hasContentDescription(hills.name) and !isSelectable()).fetchSemanticsNodes().size == 1 }
        val dialog = onNode(isDialog())
        fun picturePixel(): Color {
            val pixels = dialog.captureToImage().toPixelMap()
            return pixels[pixels.width / 4, pixels.height / 2]
        }
        assertEquals(Color.Black, picturePixel())
        hillsPicture.performMouseInput { doubleClick(center) }
        assertEquals(Color.Green, picturePixel())
    }

    @Test
    fun shrinkingToOneImageRestoresHiddenViewerToolbar() = runDesktopComposeUiTest(width = 900, height = 600) {
        val coast = ReplyMedia("/coast.png", "Coast", isImage = true)
        val hills = ReplyMedia("/hills.png", "Hills", isImage = true)
        val pictures = mutableStateOf(listOf(coast, hills))
        setContent {
            HermesTheme {
                var request by remember { mutableStateOf<ViewerImage?>(null) }
                CompositionLocalProvider(LocalMediaLoader provides { png }, LocalOpenImage provides { request = it }) {
                    ReplyMediaList(pictures.value)
                    request?.let { ImageViewer(it) { request = null } }
                }
            }
        }
        val inDialog = hasAnyAncestor(isDialog())
        val preview = hasContentDescription(coast.name) and hasClickAction() and !isSelectable()
        waitUntil { onAllNodes(preview).fetchSemanticsNodes().size == 1 }
        onNode(preview).performClick()
        val largeCoast = inDialog and hasContentDescription(coast.name) and !isSelectable()
        waitUntil { onAllNodes(largeCoast).fetchSemanticsNodes().size == 1 }
        onNode(largeCoast).performMouseInput { click(center) }
        mainClock.advanceTimeBy(400)
        onNodeWithContentDescription("Close").assertDoesNotExist()
        runOnIdle { pictures.value = listOf(coast) }
        onNodeWithContentDescription("Close").assertExists()
        onNodeWithContentDescription("Save").assertExists()
    }

    @Test
    fun keyboardFocusRevealsActionsForAnUndecodableInlineImage() = runDesktopComposeUiTest(width = 900, height = 600) {
        val diagram = ReplyMedia("/diagram.svg", "diagram.svg", isImage = true)
        setContent {
            HermesTheme {
                CompositionLocalProvider(LocalMediaLoader provides { "<svg/>".encodeToByteArray() }) {
                    ReplyMediaList(listOf(diagram))
                }
            }
        }
        waitUntil { onAllNodes(hasText("Couldn’t load diagram.svg")).fetchSemanticsNodes().size == 1 }
        val save = onNodeWithContentDescription("Save diagram.svg")
        save.assertDoesNotExist()
        onRoot().performKeyInput { pressKey(Key.Tab) }
        save.assertIsEnabled()
    }

    @Test
    fun undecodableGalleryImageStillAllowsSaving() = runDesktopComposeUiTest(width = 900, height = 600) {
        val coast = ReplyMedia("/coast.png", "Coast", isImage = true)
        val diagram = ReplyMedia("/diagram.svg", "diagram.svg", isImage = true)
        val gallery = ViewerGallery(listOf(coast, diagram), ReplyImageGalleryState())
        val request = ViewerImage(coast.name, coast.source, gallery = gallery)
        setContent {
            HermesTheme {
                CompositionLocalProvider(LocalMediaLoader provides {
                    if (it == coast.source) png else "<svg/>".encodeToByteArray()
                }) {
                    ImageViewer(request, onDismiss = {})
                }
            }
        }
        val coastPicture = hasContentDescription(coast.name) and !isSelectable()
        waitUntil { onAllNodes(coastPicture).fetchSemanticsNodes().size == 1 }
        onNode(isSelectable() and hasContentDescription(diagram.name)).performClick()
        waitUntil { onAllNodes(hasText("show this picture", substring = true)).fetchSemanticsNodes().isNotEmpty() }
        onNodeWithContentDescription("Save").assertIsEnabled()
    }

    @Test
    fun hoveringViewerToolbarKeepsControlsVisible() = runDesktopComposeUiTest(width = 900, height = 600) {
        val coast = ReplyMedia("/coast.png", "Coast", isImage = true)
        val hills = ReplyMedia("/hills.png", "Hills", isImage = true)
        val gallery = ViewerGallery(listOf(coast, hills), ReplyImageGalleryState())
        val request = ViewerImage(coast.name, coast.source, gallery = gallery)
        setContent {
            HermesTheme {
                CompositionLocalProvider(LocalMediaLoader provides { png }) {
                    ImageViewer(request, onDismiss = {})
                }
            }
        }
        val coastPicture = hasContentDescription(coast.name) and !isSelectable()
        waitUntil { onAllNodes(coastPicture).fetchSemanticsNodes().size == 1 }
        val save = onNodeWithContentDescription("Save")
        val saveCenter = save.fetchSemanticsNode().boundsInRoot.center
        // Hovering the toolbar keeps controls visible without flickering, while resting on the picture hides them.
        onNode(coastPicture).performMouseInput { enter(center) }
        mainClock.advanceTimeBy(2_500)
        waitForIdle()
        save.assertDoesNotExist()
        onNode(coastPicture).performMouseInput { moveTo(center + Offset(10f, 0f)) }
        waitForIdle()
        save.assertExists()
        onNode(coastPicture).performMouseInput { moveTo(saveCenter) }
        waitForIdle()
        mainClock.autoAdvance = false
        repeat(160) {
            mainClock.advanceTimeByFrame()
            save.assertExists()
        }
        mainClock.autoAdvance = true
        onNode(coastPicture).performMouseInput { moveTo(center + Offset(20f, 0f)) }
        mainClock.advanceTimeBy(2_500)
        waitForIdle()
        save.assertDoesNotExist()
    }

    @Test
    fun autoHideStaysHiddenAfterScrollWithoutPriorHover() = runDesktopComposeUiTest(width = 900, height = 600) {
        val coast = ReplyMedia("/coast.png", "Coast", isImage = true)
        val hills = ReplyMedia("/hills.png", "Hills", isImage = true)
        val gallery = ViewerGallery(listOf(coast, hills), ReplyImageGalleryState())
        val request = ViewerImage(coast.name, coast.source, gallery = gallery)
        setContent {
            HermesTheme {
                CompositionLocalProvider(LocalMediaLoader provides { png }) {
                    ImageViewer(request, onDismiss = {})
                }
            }
        }
        val coastPicture = hasContentDescription(coast.name) and !isSelectable()
        waitUntil { onAllNodes(coastPicture).fetchSemanticsNodes().size == 1 }
        val save = onNodeWithContentDescription("Save")
        // Scroll without any preceding Enter/Move: Compose 1.13 records the pointer position and later
        // dispatches a synthetic Move when auto-hide removes the toolbar.
        onNode(coastPicture).performMouseInput {
            updatePointerTo(center)
            scroll(1f)
        }
        mainClock.advanceTimeBy(2_500)
        waitForIdle()
        save.assertDoesNotExist()
        onNode(coastPicture).performMouseInput { moveTo(center + Offset(10f, 0f)) }
        waitForIdle()
        save.assertExists()
    }

    @Test
    fun webImageConsentUsesFullInlineFrameAndMarginsInFullScreen() = runDesktopComposeUiTest(width = 360, height = 600) {
        val coast = ReplyMedia("/coast.png", "Coast", isImage = true)
        val web = ReplyMedia("https://example.com/hills.png", "Hills", isImage = true)
        val requests = mutableListOf<String>()
        setContent {
            HermesTheme {
                var request by remember { mutableStateOf<ViewerImage?>(null) }
                CompositionLocalProvider(
                    LocalMediaLoader provides { source -> requests.add(source); png },
                    LocalOpenImage provides { request = it },
                ) {
                    ReplyMediaList(listOf(coast, web))
                    request?.let { ImageViewer(it) { request = null } }
                }
            }
        }
        val coastPreview = hasContentDescription(coast.name) and hasClickAction() and !isSelectable()
        waitUntil { onAllNodes(coastPreview).fetchSemanticsNodes().size == 1 }
        val frame = onNode(coastPreview).fetchSemanticsNode().boundsInRoot
        // Check full-screen viewer consent card has horizontal margins on a 360 dp viewport.
        onNode(coastPreview).performClick()
        val inDialog = hasAnyAncestor(isDialog())
        onNode(inDialog and isSelectable() and hasContentDescription(web.name)).performClick()
        val viewerConsent = onNode(inDialog and hasClickAction() and hasText("example.com", substring = true))
        val viewerBounds = viewerConsent.fetchSemanticsNode().boundsInRoot
        assertTrue(viewerBounds.left >= 16f, "Viewer consent touched left edge: ${viewerBounds.left}")
        assertTrue(viewerBounds.right <= 344f, "Viewer consent touched right edge: ${viewerBounds.right}")
        onNodeWithContentDescription("Close").performClick()

        // Inline consent fills the locked preview frame cleanly so tapping near the top of the frame also loads it.
        val inlineConsent = onNode(hasClickAction() and hasText("example.com", substring = true))
        val inlineBounds = inlineConsent.fetchSemanticsNode().boundsInRoot
        assertEquals(frame, inlineBounds)
        inlineConsent.performMouseInput { click(Offset(inlineBounds.width / 2f, 8f)) }
        waitUntil { onAllNodes(hasContentDescription(web.name) and !isSelectable()).fetchSemanticsNodes().isNotEmpty() }
        runOnIdle { assertTrue(web.source in requests) }
    }

    @Test
    fun overwritingASamePathImageAcrossMessagesAndRevisionsShowsTheUpdatedPixels() = runDesktopComposeUiTest(width = 480, height = 960) {
        val path = "/opt/data/cache/scratch/repro.png"
        val item = ReplyMedia(path, "repro.png", isImage = true)
        val redPng = png(64, 64, rgb = 0xFF0000)
        val bluePng = png(64, 64, rgb = 0x0000FF)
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
        var firstScope by mutableStateOf("m1#1")
        var showSecond by mutableStateOf(false)
        var showSecondVisible by mutableStateOf(true)
        var viewer by mutableStateOf<ViewerImage?>(null)

        setContent {
            HermesTheme {
                CompositionLocalProvider(
                    LocalMediaCache provides mediaCache,
                    LocalMediaLoader provides { mediaCache.load(it, null) },
                    LocalCachedMedia provides { mediaCache.cached(it, null) },
                    LocalOpenImage provides { viewer = it },
                ) {
                    Column {
                        Box(Modifier.testTag("msg1")) {
                            ReplyMediaList(listOf(item), messageKey = "m1", mediaScope = firstScope)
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

        val msg1Image = hasAnyAncestor(androidx.compose.ui.test.hasTestTag("msg1")) and hasContentDescription("repro.png") and !isSelectable()
        val msg2Image = hasAnyAncestor(androidx.compose.ui.test.hasTestTag("msg2")) and hasContentDescription("repro.png") and !isSelectable()
        waitUntil { onAllNodes(msg1Image).fetchSemanticsNodes().size == 1 }
        val firstColor = centerPixel(onNode(msg1Image).captureToImage().toPixelMap())
        assertTrue(firstColor.red > 0.8f && firstColor.blue < 0.2f, "Expected red for first message, got $firstColor")
        assertEquals(1, fetches)

        // Overwrite the file at the exact same path with the same dimensions (blue) and send a second message.
        runOnIdle {
            currentOnDisk = bluePng
            showSecond = true
        }
        waitUntil { onAllNodes(msg2Image).fetchSemanticsNodes().size == 1 }
        val msg1AfterSecond = centerPixel(onNode(msg1Image).captureToImage().toPixelMap())
        val msg2Color = centerPixel(onNode(msg2Image).captureToImage().toPixelMap())
        assertTrue(msg1AfterSecond.red > 0.8f && msg1AfterSecond.blue < 0.2f, "First message should preserve red, got $msg1AfterSecond")
        assertTrue(msg2Color.blue > 0.8f && msg2Color.red < 0.2f, "Second message should show updated blue, got $msg2Color")
        assertEquals(2, fetches)

        // Opening the second message in the full-screen ImageViewer shows the updated blue image from its scope cache.
        onNode(msg2Image).performClick()
        val viewerImage = hasAnyAncestor(isDialog()) and hasContentDescription("repro.png") and !isSelectable()
        waitUntil { onAllNodes(viewerImage).fetchSemanticsNodes().size == 1 }
        val viewerColor = centerPixel(onNode(viewerImage).captureToImage().toPixelMap())
        assertTrue(viewerColor.blue > 0.8f && viewerColor.red < 0.2f, "Viewer should show updated blue, got $viewerColor")
        assertEquals(2, fetches)
        onNodeWithContentDescription("Close").performClick()
        waitUntil { onAllNodes(isDialog()).fetchSemanticsNodes().isEmpty() }

        // Remounting message 2 (e.g. scrolling out of view and back) hits cache with zero extra downloads.
        runOnIdle { showSecondVisible = false }
        waitUntil { onAllNodes(msg2Image).fetchSemanticsNodes().isEmpty() }
        runOnIdle { showSecondVisible = true }
        waitUntil { onAllNodes(msg2Image).fetchSemanticsNodes().size == 1 }
        assertEquals(2, fetches)

        // Advancing message 1's tool revision (same-turn overwrite) refreshes it smoothly to blue.
        runOnIdle { firstScope = "m1#2" }
        waitUntil {
            val c = centerPixel(onNode(msg1Image).captureToImage().toPixelMap())
            c.blue > 0.8f && c.red < 0.2f
        }
        assertEquals(3, fetches)
    }

    @Test
    fun overwritingASamePathNonImageFileDownloadsUpdatedBytesOnDesktopOpen() = runDesktopComposeUiTest(width = 480, height = 240) {
        val path = "/opt/data/cache/scratch/report.txt"
        val item = ReplyMedia(path, "report.txt", isImage = false)
        var currentOnDisk = "version-1".encodeToByteArray()
        val opened = mutableListOf<String>()
        var downloads = 0
        val tempRoot = Files.createTempDirectory("reply-file-cache-test")
        val mediaCache = object : MediaCache {
            override fun cached(source: String, scope: String?): ByteArray? = "stale-cached".encodeToByteArray()
            override suspend fun load(source: String, scope: String?): ByteArray? = "stale-cached".encodeToByteArray()
            override suspend fun download(source: String): ByteArray? {
                downloads++
                return currentOnDisk
            }
        }
        stopKoin()
        startKoin {
            modules(module {
                single<DesktopFileOpener> {
                    object : DesktopFileOpener {
                        override val stagingDirectory: Path = tempRoot
                        override suspend fun open(file: File): FileOpenResult {
                            opened += file.readText()
                            return FileOpenResult.Cancelled
                        }
                    }
                }
            })
        }
        try {
            setContent {
                HermesTheme {
                    CompositionLocalProvider(
                        LocalMediaCache provides mediaCache,
                        LocalMediaLoader provides { mediaCache.load(it, null) },
                    ) {
                        ReplyMediaList(listOf(item), messageKey = "m1")
                    }
                }
            }
            val openMatcher = hasContentDescription("report.txt", substring = true) and hasContentDescription("Open", substring = true)
            onNode(openMatcher).performClick()
            waitUntil { opened.size == 1 }
            assertEquals("version-1", opened[0])
            assertEquals(1, downloads)

            currentOnDisk = "version-2".encodeToByteArray()
            waitUntil { onAllNodes(openMatcher).fetchSemanticsNodes().size == 1 }
            onNode(openMatcher).performClick()
            waitUntil { opened.size == 2 }
            assertEquals("version-2", opened[1])
            assertEquals(2, downloads)
        } finally {
            stopKoin()
            tempRoot.toFile().deleteRecursively()
        }
    }

    @Test
    fun unrelatedToolCompletionsDoNotRedownloadMediaOrReloadInlineWidget() = runDesktopComposeUiTest(width = 640, height = 960) {
        val genPath = "/opt/data/cache/generated/art.png"
        val chartPath = "/opt/data/cache/scratch/chart.png"
        val widgetPath = "/opt/data/cache/scratch/dash.html"
        val redPng = png(64, 64, rgb = 0xFF0000)
        val bluePng = png(64, 64, rgb = 0x0000FF)
        val greenPng = png(64, 64, rgb = 0x00FF00)
        var currentChart = redPng
        val mediaFetches = mutableListOf<Pair<String, String?>>()
        val widgetLoads = mutableListOf<GatewayFile>()
        val cacheMap = mutableMapOf<Pair<String?, String>, ByteArray>()
        val mediaCache = object : MediaCache {
            override fun cached(source: String, scope: String?): ByteArray? = cacheMap[scope to source]
            override suspend fun load(source: String, scope: String?): ByteArray? =
                cacheMap[scope to source] ?: run {
                    mediaFetches += source to scope
                    val bytes = if (source == genPath) greenPng else currentChart
                    bytes.also { cacheMap[scope to source] = it }
                }
            override suspend fun download(source: String): ByteArray? = currentChart
        }
        val widgetFiles = WidgetFiles(
            identity = "test-profile",
            load = { file ->
                widgetLoads += file
                FileLoad.Failed(FileProblem.WidgetNotLoaded)
            },
            download = { FileDownload.Failed(FileProblem.WidgetNotFetched) },
        )
        var message by mutableStateOf(
            ChatMessage.Assistant(
                key = "live-1",
                text = "Draft:\nMEDIA:$chartPath\n::preview{file=\"$widgetPath\"}",
                streaming = true,
                tools = listOf(
                    ToolActivity("t1", "image_generate", completed = true, generatedImage = GeneratedImage(genPath, listOf(genPath))),
                ),
            ),
        )

        setContent {
            HermesTheme {
                CompositionLocalProvider(
                    LocalMediaCache provides mediaCache,
                    LocalMediaLoader provides { mediaCache.load(it, null) },
                    LocalCachedMedia provides { mediaCache.cached(it, null) },
                    LocalWidgetFiles provides widgetFiles,
                ) {
                    AssistantReply(message, onBranch = null, onRegenerate = null, last = true)
                }
            }
        }

        val chartThumb = hasContentDescription("chart.png") and isSelectable()
        waitUntil { onAllNodes(chartThumb).fetchSemanticsNodes().size == 1 && mediaFetches.size == 2 && widgetLoads.size == 1 }
        assertEquals(1, mediaFetches.count { it.first == genPath })
        assertEquals(1, mediaFetches.count { it.first == chartPath })
        assertEquals(1, widgetLoads.size)

        // Complete 3 unrelated tools while streaming: neither images nor InlineWidget should reload.
        runOnIdle {
            currentChart = bluePng
            message = message.copy(
                tools = message.tools + listOf(
                    ToolActivity("t2", "read_file", completed = true),
                    ToolActivity("t3", "search_files", completed = true),
                    ToolActivity("t4", "terminal", completed = true),
                ),
            )
        }
        waitForIdle()
        assertEquals(1, mediaFetches.count { it.first == genPath }, "Generated image should not reload on unrelated tools")
        assertEquals(1, mediaFetches.count { it.first == chartPath }, "Interim MEDIA image should not storm-reload on unrelated tools")
        assertEquals(1, widgetLoads.size, "InlineWidget must not tear down and reload on unrelated tools")

        // When the turn finishes after tools ran, the gateway MEDIA image refreshes once while generated and widget stay put.
        runOnIdle { message = message.copy(streaming = false) }
        onNode(chartThumb).performClick()
        val chartPreview = hasContentDescription("chart.png") and !isSelectable()
        waitUntil {
            val nodes = onAllNodes(chartPreview).fetchSemanticsNodes()
            if (nodes.size != 1) return@waitUntil false
            val c = centerPixel(onNode(chartPreview).captureToImage().toPixelMap())
            c.blue > 0.8f && c.red < 0.2f
        }
        assertEquals(1, mediaFetches.count { it.first == genPath }, "Generated image should stay cached")
        assertEquals(2, mediaFetches.count { it.first == chartPath }, "Gateway MEDIA image should refresh once at turn end")
        assertEquals(1, widgetLoads.size, "InlineWidget must stay at 1 load")
    }

    @Test
    fun failedSameSourceRevisionRefreshKeepsExistingImageThumbnailAndActions() = runDesktopComposeUiTest(width = 560, height = 720) {
        val pathA = "/opt/data/cache/scratch/a.png"
        val pathB = "/opt/data/cache/scratch/b.png"
        val itemA = ReplyMedia(pathA, "a.png", isImage = true)
        val itemB = ReplyMedia(pathB, "b.png", isImage = true)
        val redPng = png(64, 64, rgb = 0xFF0000)
        val greenPng = png(64, 64, rgb = 0x00FF00)
        var failA = false
        val cacheMap = mutableMapOf<Pair<String?, String>, ByteArray>()
        val mediaCache = object : MediaCache {
            override fun cached(source: String, scope: String?): ByteArray? = cacheMap[scope to source]
            override suspend fun load(source: String, scope: String?): ByteArray? =
                cacheMap[scope to source] ?: when (source) {
                    pathA -> if (failA) null else redPng.also { cacheMap[scope to source] = it }
                    else -> greenPng.also { cacheMap[scope to source] = it }
                }
            override suspend fun download(source: String): ByteArray? = null
        }
        var scope by mutableStateOf("m1#1")
        var viewer by mutableStateOf<ViewerImage?>(null)

        setContent {
            HermesTheme {
                CompositionLocalProvider(
                    LocalMediaCache provides mediaCache,
                    LocalMediaLoader provides { mediaCache.load(it, null) },
                    LocalCachedMedia provides { mediaCache.cached(it, null) },
                    LocalOpenImage provides { viewer = it },
                ) {
                    ReplyMediaList(listOf(itemA, itemB), messageKey = "m1", mediaScope = scope)
                    viewer?.let { ImageViewer(it) { viewer = null } }
                }
            }
        }

        val previewA = hasContentDescription("a.png") and !isSelectable()
        val thumbA = hasContentDescription("a.png") and isSelectable()
        waitUntil {
            onAllNodes(previewA).fetchSemanticsNodes().size == 1 &&
                centerPixel(onNode(thumbA).captureToImage().toPixelMap()).red > 0.8f
        }

        // Simulate a cleanup tool deleting a.png before revision 2.
        runOnIdle {
            failA = true
            scope = "m1#2"
        }
        waitForIdle()
        // Both preview and thumbnail must retain the loaded red pixels instead of turning into an error state.
        val previewColor = centerPixel(onNode(previewA).captureToImage().toPixelMap())
        val thumbColor = centerPixel(onNode(thumbA).captureToImage().toPixelMap())
        assertTrue(previewColor.red > 0.8f && previewColor.blue < 0.2f, "Preview should keep red pixels, got $previewColor")
        assertTrue(thumbColor.red > 0.8f && thumbColor.blue < 0.2f, "Thumbnail should keep red pixels, got $thumbColor")
        onNodeWithText("Couldn't load a.png").assertDoesNotExist()

        // Opening the retained image in ImageViewer shows the cached red pixels with Save enabled.
        onNode(previewA).performClick()
        val viewerImage = hasAnyAncestor(isDialog()) and hasContentDescription("a.png") and !isSelectable()
        waitUntil { onAllNodes(viewerImage).fetchSemanticsNodes().size == 1 }
        val viewerColor = centerPixel(onNode(viewerImage).captureToImage().toPixelMap())
        assertTrue(viewerColor.red > 0.8f && viewerColor.blue < 0.2f, "Viewer should keep red pixels, got $viewerColor")
        onNode(hasAnyAncestor(isDialog()) and hasContentDescription("Save")).assertIsEnabled()

        // A further failed live refresh while ImageViewer is open keeps Save enabled too.
        runOnIdle { scope = "m1#3" }
        waitForIdle()
        onNode(hasAnyAncestor(isDialog()) and hasContentDescription("Save")).assertIsEnabled()
    }

    @Test
    fun sentAttachmentsReloadsWhenMessageScopeChangesAfterInitialLoad() = runDesktopComposeUiTest(width = 480, height = 320) {
        val path = "/opt/data/cache/scratch/sent.png"
        val redPng = png(64, 64, rgb = 0xFF0000)
        val bluePng = png(64, 64, rgb = 0x0000FF)
        var current = redPng
        val calls = mutableListOf<Pair<String, String?>>()
        val cacheMap = mutableMapOf<Pair<String?, String>, ByteArray>()
        val mediaCache = object : MediaCache {
            override fun cached(source: String, scope: String?): ByteArray? = cacheMap[scope to source]
            override suspend fun load(source: String, scope: String?): ByteArray? =
                cacheMap[scope to source] ?: run {
                    calls += source to scope
                    current.also { cacheMap[scope to source] = it }
                }
            override suspend fun download(source: String): ByteArray? = current
        }
        var messageKey by mutableStateOf("u1")
        val attachment = ShownAttachment("att-1", "sent.png", AttachmentKind.Image, gatewayPath = path)

        setContent {
            HermesTheme {
                CompositionLocalProvider(
                    LocalMediaCache provides mediaCache,
                    LocalMediaLoader provides { mediaCache.load(it, null) },
                ) {
                    Box(Modifier.testTag("sent")) {
                        SentAttachments(listOf(attachment), messageKey = messageKey)
                    }
                }
            }
        }

        waitUntil { calls.size == 1 }
        val redColor = centerPixel(onNodeWithTag("sent").captureToImage().toPixelMap())
        assertTrue(redColor.red > 0.8f && redColor.blue < 0.2f, "Expected red for u1, got $redColor")

        runOnIdle {
            current = bluePng
            messageKey = "u2"
        }
        waitUntil { calls.size == 2 }
        val blueColor = centerPixel(onNodeWithTag("sent").captureToImage().toPixelMap())
        assertTrue(blueColor.blue > 0.8f && blueColor.red < 0.2f, "Expected blue for u2, got $blueColor")
        assertEquals(listOf<Pair<String, String?>>(path to "u1", path to "u2"), calls)
    }

    private fun centerPixel(pixels: androidx.compose.ui.graphics.PixelMap): Color =
        pixels[pixels.width / 2, pixels.height / 2]

    private val png = png(16, 12)

    private fun png(width: Int, height: Int, rgb: Int = 0) = ByteArrayOutputStream().use { output ->
        val image = BufferedImage(width, height, BufferedImage.TYPE_INT_RGB)
        image.setRGB(0, 0, width, height, IntArray(width * height) { rgb }, 0, width)
        ImageIO.write(image, "png", output)
        output.toByteArray()
    }
}
