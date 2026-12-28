package dev.hermeskotlin.ui.chat

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.movableContentOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.composables.icons.lucide.Image
import com.composables.icons.lucide.Lucide
import com.composeunstyled.UnstyledIcon
import com.composeunstyled.theme.Theme
import dev.hermeskotlin.core.chat.ReplyMedia
import dev.hermeskotlin.designsystem.accent
import dev.hermeskotlin.designsystem.colors
import dev.hermeskotlin.designsystem.components.handCursor
import dev.hermeskotlin.designsystem.radii
import dev.hermeskotlin.designsystem.radiusMedium
import dev.hermeskotlin.designsystem.stroke
import dev.hermeskotlin.designsystem.surface
import dev.hermeskotlin.designsystem.textTertiary
import dev.hermeskotlin.ui.isDesktop
import kotlin.math.abs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

internal fun replyGalleryImages(media: List<ReplyMedia>): List<ReplyMedia> =
    media.filter { it.isImage && widgetFile(it) == null }.distinctBy { it.source }

/** Belongs to one reply, even when a newly delivered image moves the gallery above the text. */
internal class ReplyImageGalleryState {
    var chosenSource by mutableStateOf<String?>(null)
    private var allowedSources by mutableStateOf(emptySet<String>())
    private val retries = mutableStateMapOf<String, Int>()

    // A tool result can move the gallery to the earlier media slot in the same reply.
    val content = movableContentOf { images: List<ReplyMedia> -> ReplyImageGallery(images, this) }

    @Composable
    fun reveal(hasImages: Boolean, atEnd: Boolean, onFrame: () -> Unit): Modifier? {
        // Rows opening from history start at full height. Only a new gallery fades in.
        var shown by remember(this) { mutableStateOf(hasImages) }
        if (!hasImages) {
            SideEffect { shown = false }
            return null
        }
        val height = remember(this) { Animatable(if (shown) -1f else 0f) }
        var entering by remember(this) { mutableStateOf(!shown) }
        val fromTop = remember(this) { atEnd }
        val anchor by rememberUpdatedState(onFrame)
        val scope = rememberCoroutineScope()
        if (!shown) {
            // Anchor before inserting the gallery, including the space between reply elements.
            LaunchedEffect(this) {
                anchor()
                shown = true
            }
            return null
        }
        return Modifier.clipToBounds().layout { measurable, constraints ->
            val child = measurable.measure(constraints)
            val visible = if (height.value < 0f) child.height else height.value.toInt()
            layout(child.width, visible) {
                child.placeRelativeWithLayer(0, if (fromTop) 0 else visible - child.height) {
                    if (entering && child.height > 0) alpha = (height.value / child.height).coerceIn(0f, 1f)
                }
            }
        }.onSizeChanged { size ->
            // The decoded photo's proportions and the thumbnail strip can arrive separately.
            scope.launch {
                val target = size.height.toFloat()
                if (height.targetValue == target) return@launch
                if (height.value < 0f) height.snapTo(target)
                else height.animateTo(target, tween(if (entering) 440 else 220)) { anchor() }
                entering = false
            }
        }
    }

    fun loadAttempt(source: String): Int = retries[source] ?: 0

    fun retry(source: String) {
        retries[source] = loadAttempt(source) + 1
    }

    fun isAllowed(source: String): Boolean = source in allowedSources

    fun allow(source: String) {
        allowedSources = allowedSources + source
    }
}

internal class ViewerGallery(
    images: List<ReplyMedia>,
    private val state: ReplyImageGalleryState,
    private val thumbnails: ChatThumbnailCache? = null,
) {
    fun thumbnail(item: ReplyMedia) = if (canLoad(item)) thumbnails?.peek(ChatThumbnailKey("reply:${item.source}")) else null

    var images by mutableStateOf(images)
        private set

    var mediaScope by mutableStateOf<String?>(null)
        private set

    fun updateImages(images: List<ReplyMedia>) {
        this.images = images
    }

    fun updateMediaScope(scope: String?) {
        mediaScope = scope
    }

    val selected: ReplyMedia
        get() = images.firstOrNull { it.source == state.chosenSource } ?: images.first()

    fun select(item: ReplyMedia) {
        state.chosenSource = item.source
    }

    fun move(direction: Int) {
        select(images[(images.indexOf(selected) + direction).coerceIn(images.indices)])
    }

    fun loadAttempt(item: ReplyMedia): Int = state.loadAttempt(item.source)

    fun retry(item: ReplyMedia) = state.retry(item.source)

    fun canLoad(item: ReplyMedia): Boolean = replyImageWebHost(item) == null || state.isAllowed(item.source)

    fun allow(item: ReplyMedia) = state.allow(item.source)
}

/** Leave vertical drags to chat and multi-touch gestures to the viewer. */
@Composable
internal fun Modifier.gallerySwipe(
    gallery: ViewerGallery?,
    consumeMoves: Boolean = true,
    enabled: () -> Boolean = { true },
): Modifier {
    if (isDesktop || gallery == null || gallery.images.size < 2) return this
    val canSwipe by rememberUpdatedState(enabled)
    val leftSwipeStep = if (LocalLayoutDirection.current == LayoutDirection.Ltr) 1 else -1
    return pointerInput(gallery, leftSwipeStep, consumeMoves) {
        val swipeDistance = 48.dp.toPx()
        val flickDistance = 24.dp.toPx()
        val flickSpeed = 800.dp.toPx() // dp per second
        // The viewer leaves moves available for a second finger. Claim its release before child click handlers.
        val pass = if (consumeMoves) PointerEventPass.Main else PointerEventPass.Initial
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false, pass = pass)
            if (!canSwipe() || down.type != PointerType.Touch) return@awaitEachGesture
            val velocityTracker = VelocityTracker()
            velocityTracker.addPosition(down.uptimeMillis, down.position)
            var horizontal = false
            while (true) {
                val change = awaitPointerEvent(pass).changes.singleOrNull() ?: break
                if (change.id != down.id || change.isConsumed || !canSwipe()) break
                val distance = change.position - down.position
                velocityTracker.addPosition(change.uptimeMillis, change.position)
                if (!change.pressed) {
                    if (horizontal) {
                        change.consume()
                        val speed = velocityTracker.calculateVelocity()
                        val isFlick = abs(distance.x) >= flickDistance &&
                            abs(speed.x) >= flickSpeed && abs(speed.x) > abs(speed.y) && speed.x * distance.x > 0f
                        if (abs(distance.x) >= swipeDistance || isFlick) {
                            gallery.move(if (distance.x < 0f) leftSwipeStep else -leftSwipeStep)
                        }
                    }
                    break
                }
                if (!horizontal && distance.getDistance() >= viewConfiguration.touchSlop) {
                    if (abs(distance.x) <= abs(distance.y)) break
                    horizontal = true
                }
                if (horizontal && consumeMoves) change.consume()
            }
        }
    }
}

@Composable
private fun ReplyImageGallery(images: List<ReplyMedia>, state: ReplyImageGalleryState) {
    val gallery = remember(state) { ViewerGallery(images, state) }
    val mediaScope = LocalMediaScope.current
    SideEffect {
        gallery.updateImages(images)
        gallery.updateMediaScope(mediaScope)
    }
    val selected = gallery.selected
    if (state.chosenSource == null) SideEffect { gallery.select(selected) }
    val hasThumbnails = gallery.images.size > 1
    val load = rememberGalleryLoader(timeout = INLINE_IMAGE_LOAD_TIMEOUT)

    CompositionLocalProvider(LocalMediaLoader provides load) {
        ReplyImage(
            selected,
            webImageAllowed = gallery.canLoad(selected),
            onAllowWebImage = { gallery.allow(selected) },
            viewerGallery = gallery,
            stablePreview = true,
            onRetry = { gallery.retry(selected) },
            thumbnails = if (hasThumbnails) ({ GalleryThumbnails(gallery, Modifier.fillMaxWidth()) }) else null,
        )
    }
}

internal val GalleryThumbnailHeight = 58.dp

@Composable
internal fun GalleryThumbnails(gallery: ViewerGallery, modifier: Modifier = Modifier) {
    val selected = gallery.selected
    val list = rememberLazyListState()
    val index = gallery.images.indexOf(selected)
    LaunchedEffect(selected.source, index) {
        val layout = list.layoutInfo
        if (layout.visibleItemsInfo.none { it.index == index && it.offset >= layout.viewportStartOffset &&
                it.offset + it.size <= layout.viewportEndOffset }) {
            list.scrollToItem(index)
        }
    }
    LazyRow(
        modifier.selectableGroup(),
        state = list,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        items(gallery.images, key = { it.source }, contentType = { "image" }) { item ->
            GalleryThumbnail(item, gallery)
        }
    }
}

internal const val INLINE_IMAGE_LOAD_TIMEOUT = 20_000L

/** The preview and its thumbnail may request the same bytes before the chat's cache has them. */
@Composable
internal fun rememberGalleryLoader(timeout: Long? = null): suspend (String) -> ByteArray? {
    val load = LocalMediaLoader.current
    val scope = rememberCoroutineScope()
    return remember(load, scope, timeout) {
        val inFlight = mutableMapOf<String, Deferred<ByteArray?>>()
        val sharedLoad: suspend (String) -> ByteArray? = { source ->
            inFlight.getOrPut(source) {
                scope.async(start = CoroutineStart.LAZY) {
                    try {
                        if (timeout == null) load(source) else withTimeoutOrNull(timeout) { load(source) }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        // A failed picture should not cancel loads for the rest of the reply.
                        null
                    } finally {
                        inFlight.remove(source)
                    }
                }
            }.await()
        }
        sharedLoad
    }
}

@Composable
private fun GalleryThumbnail(item: ReplyMedia, gallery: ViewerGallery) {
    val selected = item.source == gallery.selected.source
    val load = LocalMediaLoader.current
    val bitmap = gallery.thumbnail(item) ?: if (gallery.canLoad(item)) {
        val cache = LocalCachedMedia.current
        val mediaScope = effectiveMediaScope(item.source, LocalMediaScope.current, item.generated)
        val cached = remember(cache, item.source, mediaScope) { cache(item.source) }
        val bytes by produceState<ByteArray?>(cached, item.source, gallery.loadAttempt(item), mediaScope) {
            if (cached != null) {
                value = cached
            } else if (value == null || mediaScope != null) {
                val loaded = withTimeoutOrNull(INLINE_IMAGE_LOAD_TIMEOUT) { load(item.source) }
                if (loaded != null || value == null) value = loaded
            }
        }
        bytes?.let { rememberDecodedImage(it, maxEdge = 240).bitmap }
    } else null
    val shape = RoundedCornerShape(Theme[radii][radiusMedium])
    Box(
        Modifier.size(width = 72.dp, height = GalleryThumbnailHeight)
            .clip(shape)
            .background(Theme[colors][surface])
            .border(if (selected) 2.dp else 1.dp, Theme[colors][if (selected) accent else stroke], shape)
            .handCursor()
            .selectable(selected = selected, role = Role.RadioButton, onClick = { gallery.select(item) })
            .semantics { contentDescription = item.name }
            .padding(3.dp),
        contentAlignment = Alignment.Center,
    ) {
        if (bitmap != null) {
            Image(bitmap, null, Modifier.fillMaxSize().clip(shape), contentScale = ContentScale.Crop)
        } else {
            UnstyledIcon(Lucide.Image, contentDescription = null, tint = Theme[colors][textTertiary], modifier = Modifier.size(18.dp))
        }
    }
}
