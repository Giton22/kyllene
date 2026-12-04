package dev.hermeskotlin.ui.chat

import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.isSelectable
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runComposeUiTest
import dev.hermeskotlin.core.chat.ReplyMedia
import dev.hermeskotlin.designsystem.HermesTheme
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import javax.imageio.ImageIO
import kotlinx.coroutines.delay
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class ReplyImageGalleryTest {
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

    private val png = ByteArrayOutputStream().use { output ->
        ImageIO.write(BufferedImage(16, 12, BufferedImage.TYPE_INT_RGB), "png", output)
        output.toByteArray()
    }
}
