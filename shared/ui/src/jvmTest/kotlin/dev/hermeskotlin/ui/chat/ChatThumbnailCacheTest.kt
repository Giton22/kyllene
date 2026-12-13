package dev.hermeskotlin.ui.chat

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asComposeImageBitmap
import dev.hermeskotlin.core.chat.ReplyMedia
import kotlinx.coroutines.test.runTest
import org.jetbrains.skia.Bitmap
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertSame

class ChatThumbnailCacheTest {
    @Test
    fun revisitingAThumbnailReusesTheBitmapAcrossTwoPages() = runTest {
        val cache = ChatThumbnailCache()
        val key = ChatThumbnailKey("reply:first")
        val first = bitmap(2)
        assertSame(first, cache.load(key) { first })

        repeat(47) { index ->
            cache.load(ChatThumbnailKey("reply:$index")) { bitmap(2) }
        }

        assertSame(first, cache.load(key) { error("Revisiting the first page read the image again") })
    }

    @Test
    fun viewerStripReusesGridThumbnailOnlyAfterConsent() = runTest {
        val cache = ChatThumbnailCache()
        val item = ReplyMedia("https://example.invalid/photo.png", "photo.png", true)
        val picture = bitmap(2)
        cache.load(ChatThumbnailKey("reply:${item.source}")) { picture }
        val viewer = ViewerGallery(listOf(item), ReplyImageGalleryState(), cache)
        assertNull(viewer.thumbnail(item))
        viewer.allow(item)
        assertSame(picture, viewer.thumbnail(item))
    }

    @Test
    fun changedSavedFileMissesTheCache() = runTest {
        val cache = ChatThumbnailCache()
        val old = bitmap(2)
        val current = bitmap(3)
        cache.load(ChatThumbnailKey("saved:file", 1.0)) { old }
        assertSame(current, cache.load(ChatThumbnailKey("saved:file", 2.0)) { current })
    }

    @Test
    fun failedLoadCanBeRetried() = runTest {
        val cache = ChatThumbnailCache()
        val key = ChatThumbnailKey("reply:retry")
        assertNull(cache.load(key) { null })
        val image = bitmap(2)
        assertSame(image, cache.load(key) { image })
    }

    @Test
    fun fullCacheEvictsTheLeastRecentlyViewedThumbnail() = runTest {
        val cache = ChatThumbnailCache(capacity = 2)
        val first = ChatThumbnailKey("reply:first")
        val second = ChatThumbnailKey("reply:second")
        val image = bitmap(2)
        cache.load(first) { image }
        cache.load(second) { image }
        cache.load(first) { error("First thumbnail should still be cached") }
        cache.load(ChatThumbnailKey("reply:third")) { image }

        assertSame(image, cache.load(first) { error("Recently viewed thumbnail was evicted") })
        assertEquals(3, cache.load(second) { bitmap(3) }?.width)
    }
}

private fun bitmap(edge: Int): ImageBitmap = Bitmap().apply {
    check(allocN32Pixels(edge, edge))
}.asComposeImageBitmap()
