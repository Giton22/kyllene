package dev.hermeskotlin.ui.chat

import dev.hermeskotlin.core.chat.ReplyMedia
import dev.hermeskotlin.core.chat.extractReplyMedia
import dev.hermeskotlin.core.gateway.GatewayUrl
import dev.hermeskotlin.core.media.GatewayFile
import dev.hermeskotlin.core.media.MediaApi
import dev.hermeskotlin.core.network.createHttpClient
import io.ktor.client.engine.mock.MockEngine
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ChatFilesTest {
    @Test
    fun deliveredWindowsNamesAreLiteralWhileLinksStillDecode() {
        val paths = listOf(
            "E:/reports/a%20b.txt", "E:/reports/a.txt#L12", """\\server\share\a%20b.txt""",
            """E:\reports\a%20b.txt""", "/reports/a%20b.txt", "file:///E:/reports/a%20b.txt",
        )
        val files = paths.map { path ->
            val item = extractReplyMedia("MEDIA:$path").second.single()
            GatewayFile.fromDelivery(item.source)
        }
        assertEquals(
            listOf(
                GatewayFile("E:/reports/a%20b.txt"), GatewayFile("E:/reports/a.txt#L12"),
                GatewayFile("//server/share/a%20b.txt"), GatewayFile("E:/reports/a%20b.txt"),
                GatewayFile("/reports/a%20b.txt"), GatewayFile("E:/reports/a b.txt"),
            ),
            files,
        )
        assertEquals(GatewayFile("E:/reports/a b.txt", 12), GatewayFile.fromLink("E:/reports/a%20b.txt#L12"))
    }

    @Test
    fun previewsLiteralDeliveryPathsAndDecodesExplicitFileUris() {
        val path = "/shared/report%20draft.txt:42"
        val preview = GatewayFile.fromDelivery(path)
        assertEquals(path, preview?.path)
        assertNull(preview?.line)
        assertEquals("/shared/report draft.txt", GatewayFile.fromDelivery("file:///shared/report%20draft.txt")?.path)
        assertNull(GatewayFile.fromDelivery("https://example.invalid/report.txt"))
    }

    @Test
    fun saveUsesPreviewPathAndProfileAndHandlesConnectionLoss() = runTest {
        val file = requireNotNull(GatewayFile.fromDelivery("file:///shared/a%20b.pdf"))
        val client = createHttpClient(MockEngine { request ->
            assertEquals("/shared/a b.pdf", request.url.parameters["path"])
            assertEquals("writer", request.url.parameters["profile"])
            error("Disconnected before response")
        })
        try {
            val gateway = GatewayUrl.parse("https://example.org")
            val files = WidgetFiles(gateway, { error("No preview") }, { MediaApi(client).fileDownload(gateway, it, "writer") })
            assertEquals(FileDownload.Failed(FileProblem.Unreachable), files.downloadSharedFile(file))
        } finally {
            client.close()
        }
    }

    @Test
    fun requiresConsentForWebImagesEvenWhenAnImageToolReturnedTheUrl() {
        val toolUrl = ReplyMedia("https://example.invalid/art.png", "art.png", isImage = true, generated = true)
        val toolFile = ReplyMedia("/shared/art.png", "art.png", isImage = true, generated = true)
        val images = chatFileImages(listOf(toolUrl, toolFile))
        val state = ReplyImageGalleryState()
        val viewer = ViewerGallery(images, state)

        assertFalse(viewer.canLoad(images[0]))
        assertTrue(viewer.canLoad(images[1]))
        viewer.allow(images[0])
        assertTrue(viewer.canLoad(images[0]))
    }
}
