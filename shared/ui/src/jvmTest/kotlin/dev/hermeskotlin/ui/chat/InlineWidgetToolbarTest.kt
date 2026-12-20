package dev.hermeskotlin.ui.chat

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import dev.hermeskotlin.core.chat.ReplyMedia
import dev.hermeskotlin.core.chat.extractReplyMedia
import dev.hermeskotlin.core.media.GatewayFile
import dev.hermeskotlin.designsystem.HermesTheme
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class InlineWidgetToolbarTest {
    @Test
    fun missingDesktopBrowserShowsSourceWithTextControls() = runComposeUiTest {
        val app = org.koin.dsl.koinApplication { }
        setContent {
            org.koin.compose.KoinIsolatedContext(app) {
                HermesTheme {
                    FileViewerPage(
                        file = GatewayFile("file.html"), onDismiss = {},
                        load = { error("preset") }, download = { error("unexpected download") },
                        preset = FileLoad.Ready(dev.hermeskotlin.core.media.FileText("<p>Hi</p>", 9, false, false)),
                    )
                }
            }
        }
        onNodeWithContentDescription("Copy the text").assertIsDisplayed()
        onNodeWithContentDescription("Wrap lines").assertIsDisplayed()
    }

    @Test
    fun toolbarSpansTheWidgetAndKeepsBothFileActionsOnPreviewFailure() = runComposeUiTest {
        val file = GatewayFile("/tmp/checklist.html")
        val downloads = mutableListOf<GatewayFile>()
        setContent {
            HermesTheme {
                Box(Modifier.size(700.dp, 400.dp)) {
                    InlineWidget(
                        ReplyMedia(file.path, file.name, isImage = false, preview = true),
                        file,
                        WidgetFiles(
                            identity = "test-profile",
                            load = { FileLoad.Failed(FileProblem.WidgetNotLoaded) },
                            download = {
                                downloads.add(it)
                                FileDownload.Failed(FileProblem.WidgetNotFetched)
                            },
                        ),
                        messageKey = "reply",
                    )
                }
            }
        }

        val filename = onNodeWithText(file.name)
        val save = onNodeWithContentDescription("Save ${file.name}")
        val open = onNodeWithContentDescription("Open in app: ${file.name}")
        val retry = onNodeWithText("Click to retry.", substring = true)
        val toolbarRight = open.fetchSemanticsNode().boundsInRoot.right
        val frameRight = retry.fetchSemanticsNode().boundsInRoot.right
        assertTrue(toolbarRight > frameRight * 0.9f && toolbarRight <= frameRight)
        assertTrue(filename.fetchSemanticsNode().boundsInRoot.center.y in
            save.fetchSemanticsNode().boundsInRoot.let { it.top..it.bottom })
        filename.assertHasNoClickAction()
        save.performClick()
        waitForIdle()
        open.performClick()
        waitForIdle()
        runOnIdle { assertEquals(listOf(file, file), downloads) }
    }

    @Test
    fun windowsDrivePreviewRendersAsInlineWidgetNotFileCard() = runComposeUiTest {
        val item = ReplyMedia("E:/work/chart.html", "chart.html", isImage = false, preview = true)
        val expected = GatewayFile("E:/work/chart.html")
        val loads = mutableListOf<GatewayFile>()
        val downloads = mutableListOf<GatewayFile>()
        val mediaLoads = mutableListOf<String>()
        setContent {
            HermesTheme {
                CompositionLocalProvider(
                    LocalMediaLoader provides { source -> mediaLoads.add(source); null },
                    LocalWidgetFiles provides WidgetFiles(
                        identity = "test-profile",
                        load = {
                            loads.add(it)
                            FileLoad.Failed(FileProblem.WidgetNotLoaded)
                        },
                        download = {
                            downloads.add(it)
                            FileDownload.Failed(FileProblem.WidgetNotFetched)
                        },
                    ),
                ) {
                    Box(Modifier.size(700.dp, 400.dp)) {
                        ReplyMediaList(listOf(item), messageKey = "reply")
                    }
                }
            }
        }

        // InlineWidget shows the retry footer and uses WidgetFiles; a standalone ReplyFile card shows "HTML" and uses LocalMediaLoader.
        onNodeWithText("Click to retry.", substring = true).assertIsDisplayed()
        onNodeWithText("HTML").assertDoesNotExist()
        onNodeWithContentDescription("Save ${item.name}").performClick()
        waitForIdle()
        runOnIdle {
            assertEquals(listOf(expected), loads)
            assertEquals(listOf(expected), downloads)
            assertTrue(mediaLoads.isEmpty())
        }
    }

    @Test
    fun backslashPreviewDirectiveUsesNormalizedFileNameInWidgetToolbar() = runComposeUiTest {
        val (_, media) = extractReplyMedia("::preview{file=\"E:\\work\\chart.html\"}")
        val expected = GatewayFile("E:/work/chart.html")
        val loads = mutableListOf<GatewayFile>()
        val downloads = mutableListOf<GatewayFile>()
        setContent {
            HermesTheme {
                CompositionLocalProvider(
                    LocalWidgetFiles provides WidgetFiles(
                        identity = "test-profile",
                        load = {
                            loads.add(it)
                            FileLoad.Failed(FileProblem.WidgetNotLoaded)
                        },
                        download = {
                            downloads.add(it)
                            FileDownload.Failed(FileProblem.WidgetNotFetched)
                        },
                    ),
                ) {
                    Box(Modifier.size(700.dp, 400.dp)) {
                        ReplyMediaList(media, messageKey = "reply")
                    }
                }
            }
        }

        onNodeWithText("chart.html").assertIsDisplayed()
        onNodeWithText("E:\\work\\chart.html").assertDoesNotExist()
        onNodeWithContentDescription("Save chart.html").performClick()
        waitForIdle()
        runOnIdle {
            assertEquals(listOf(expected), loads)
            assertEquals(listOf(expected), downloads)
        }
    }

    @Test
    fun remoteImageToolbarFollowsHoverAfterOptInAndImageStillOpens() = runComposeUiTest {
        val item = ReplyMedia("https://example.com/chart.png", "chart.png", isImage = true)
        val bytes = ByteArrayOutputStream().use { output ->
            ImageIO.write(BufferedImage(16, 8, BufferedImage.TYPE_INT_RGB), "png", output)
            output.toByteArray()
        }
        val requests = mutableListOf<String>()
        var opened: ViewerImage? = null
        setContent {
            HermesTheme {
                CompositionLocalProvider(
                    LocalMediaLoader provides { source -> requests.add(source); bytes },
                    LocalOpenImage provides { opened = it },
                ) {
                    Box(Modifier.size(700.dp, 400.dp).testTag("chat")) {
                        ReplyMediaList(listOf(item), messageKey = "reply")
                    }
                }
            }
        }

        val save = onNodeWithContentDescription("Save ${item.name}")
        val openInApp = onNodeWithContentDescription("Open in app: ${item.name}")
        save.assertDoesNotExist()
        openInApp.assertDoesNotExist()
        runOnIdle { assertTrue(requests.isEmpty()) }

        onNodeWithText("example.com", substring = true).performClick()
        waitUntil { onAllNodes(hasContentDescription(item.name)).fetchSemanticsNodes().size == 1 }
        val image = onNodeWithContentDescription(item.name)
        val chat = onNodeWithTag("chat")
        val unhoveredBounds = image.fetchSemanticsNode().boundsInRoot
        chat.performMouseInput { moveTo(Offset(right - 5, bottom - 5)) }
        save.assertDoesNotExist()
        image.performMouseInput { moveTo(center) }
        save.assertIsDisplayed()
        openInApp.assertIsDisplayed()
        val imageBottom = image.fetchSemanticsNode().boundsInRoot.bottom
        assertTrue(save.fetchSemanticsNode().boundsInRoot.top >= imageBottom)
        assertTrue(openInApp.fetchSemanticsNode().boundsInRoot.top >= imageBottom)
        assertEquals(unhoveredBounds, image.fetchSemanticsNode().boundsInRoot)
        openInApp.performMouseInput { moveTo(center) }
        save.assertIsDisplayed()
        chat.performMouseInput { moveTo(Offset(right - 5, bottom - 5)) }
        save.assertDoesNotExist()
        image.performClick()
        runOnIdle {
            assertEquals(listOf(item.source), requests)
            assertEquals(item.source, opened?.source)
        }
    }
}
