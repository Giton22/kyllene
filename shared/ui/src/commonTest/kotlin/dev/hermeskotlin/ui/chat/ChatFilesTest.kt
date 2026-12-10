package dev.hermeskotlin.ui.chat

import dev.hermeskotlin.core.chat.ReplyMedia
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ChatFilesTest {
    @Test
    fun previewsLiteralDeliveryPathsAndDecodesExplicitFileUris() {
        val path = "/shared/report%20draft.txt:42"
        val preview = deliveredFilePreview(path)
        assertEquals(path, preview?.path)
        assertNull(preview?.line)
        assertEquals("/shared/report draft.txt", deliveredFilePreview("file:///shared/report%20draft.txt")?.path)
        assertNull(deliveredFilePreview("https://example.invalid/report.txt"))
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
