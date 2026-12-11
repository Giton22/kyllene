package dev.hermeskotlin.ui.chat

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.composables.icons.lucide.Image
import com.composables.icons.lucide.Lucide
import com.composeunstyled.Text
import com.composeunstyled.UnstyledIcon
import com.composeunstyled.theme.Theme
import dev.hermeskotlin.core.chat.ReplyMedia
import dev.hermeskotlin.designsystem.caption
import dev.hermeskotlin.designsystem.colors
import dev.hermeskotlin.designsystem.components.Spinner
import dev.hermeskotlin.designsystem.components.handCursor
import dev.hermeskotlin.designsystem.radii
import dev.hermeskotlin.designsystem.radiusMedium
import dev.hermeskotlin.designsystem.stroke
import dev.hermeskotlin.designsystem.surface
import dev.hermeskotlin.designsystem.textSecondary
import dev.hermeskotlin.designsystem.typography
import dev.hermeskotlin.ui.resources.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.jetbrains.compose.resources.stringResource

@Composable
internal fun ChatImageThumbnail(
    image: ReplyMedia,
    allowed: Boolean,
    load: suspend (String) -> ByteArray?,
    cache: ChatThumbnailCache,
    thumbnailKey: ChatThumbnailKey,
    onOpen: () -> Unit,
) {
    val blocked = replyImageWebHost(image) != null && !allowed
    val result by key(cache, thumbnailKey, blocked) {
        val cached = if (blocked) null else cache.peek(thumbnailKey)?.let(::Thumbnail)
        produceState(cached) {
            if (!blocked) {
                value = Thumbnail(cache.load(thumbnailKey) {
                    try {
                        val bytes = withTimeoutOrNull(INLINE_IMAGE_LOAD_TIMEOUT) { load(image.source) }
                        bytes?.let { withContext(Dispatchers.Default) { decodeImageBitmap(it, maxEdge = 360) } }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        null
                    }
                })
            }
        }
    }
    val bitmap = result?.bitmap
    val shape = RoundedCornerShape(Theme[radii][radiusMedium])
    Box(
        Modifier.fillMaxWidth().aspectRatio(1f).clip(shape)
            .background(Theme[colors][surface]).border(1.dp, Theme[colors][stroke], shape)
            .handCursor().clickable(role = Role.Button, onClick = onOpen)
            .semantics { contentDescription = image.name },
        contentAlignment = Alignment.Center,
    ) {
        when {
            bitmap != null -> Image(bitmap, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
            !blocked && result == null -> Spinner(Modifier.size(18.dp))
            else -> Column(
                Modifier.padding(6.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                UnstyledIcon(Lucide.Image, contentDescription = null, tint = Theme[colors][textSecondary], modifier = Modifier.size(18.dp))
                Text(
                    stringResource(if (blocked) Res.string.chat_shared_web_image else Res.string.chat_shared_unavailable),
                    style = Theme[typography][caption], color = Theme[colors][textSecondary], textAlign = TextAlign.Center,
                )
            }
        }
    }
}

private class Thumbnail(val bitmap: ImageBitmap?)

internal data class ChatThumbnailKey(val source: String, val modifiedAt: Double? = null)

/** Keeps scaled bitmaps across grid cells for one Files dialog. Originals stay outside the cache. */
internal class ChatThumbnailCache(private val capacity: Int = 64) {
    private val recent = LinkedHashMap<ChatThumbnailKey, ImageBitmap>()
    private val slots = Semaphore(2)

    fun peek(key: ChatThumbnailKey): ImageBitmap? = recent[key]

    suspend fun load(key: ChatThumbnailKey, read: suspend () -> ImageBitmap?): ImageBitmap? =
        reuse(key) ?: slots.withPermit {
            reuse(key) ?: read()?.also { bitmap ->
                recent.remove(key)
                recent[key] = bitmap
                if (recent.size > capacity) recent.remove(recent.keys.first())
            }
        }

    private fun reuse(key: ChatThumbnailKey): ImageBitmap? =
        recent.remove(key)?.also { recent[key] = it }
}
