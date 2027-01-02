package dev.hermeskotlin.ui.chat

import dev.hermeskotlin.ui.fullScreenDialogProperties
import dev.hermeskotlin.ui.isDesktop
import dev.hermeskotlin.ui.resources.*
import org.jetbrains.compose.resources.getString
import org.jetbrains.compose.resources.stringResource
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.focusable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.rememberTransformableState
import androidx.compose.foundation.gestures.transformable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.isSpecified
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.painter.BitmapPainter
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.layout
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.constrainHeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import com.composables.icons.lucide.Download
import com.composables.icons.lucide.File
import com.composables.icons.lucide.Image
import com.composables.icons.lucide.ImageOff
import com.composables.icons.lucide.Lucide
import dev.hermeskotlin.ui.shareIcon
import com.composables.icons.lucide.X
import com.composeunstyled.Text
import com.composeunstyled.UnstyledIcon
import com.composeunstyled.theme.Theme
import dev.hermeskotlin.core.chat.ReplyMedia
import dev.hermeskotlin.designsystem.bodySmall
import dev.hermeskotlin.designsystem.caption
import dev.hermeskotlin.designsystem.colors
import dev.hermeskotlin.designsystem.components.IconButton
import dev.hermeskotlin.designsystem.components.MinTouchTarget
import dev.hermeskotlin.designsystem.components.Spinner
import dev.hermeskotlin.designsystem.components.handCursor
import dev.hermeskotlin.designsystem.label
import dev.hermeskotlin.designsystem.radii
import dev.hermeskotlin.designsystem.radiusMedium
import dev.hermeskotlin.designsystem.stroke
import dev.hermeskotlin.designsystem.surface
import dev.hermeskotlin.designsystem.text as textColor
import dev.hermeskotlin.designsystem.textSecondary
import dev.hermeskotlin.designsystem.textTertiary
import dev.hermeskotlin.designsystem.typography
import kotlin.math.roundToInt
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** Loads a picture or file the chat shows by source (see `ChatViewModel.loadMedia`); null when unavailable. */
internal val LocalMediaLoader = staticCompositionLocalOf<suspend (String) -> ByteArray?> { { null } }

internal val LocalDeliveredFile = staticCompositionLocalOf<(suspend (String) -> ByteArray?)?> { null }
internal val LocalDeliveryScope = staticCompositionLocalOf<List<String?>> { emptyList() }

internal val LocalGalleryViewport = compositionLocalOf { 0.dp }

internal val LocalCachedMedia = staticCompositionLocalOf<(String) -> ByteArray?> { { null } }

/**
 * Scope-aware media cache and fresh file downloader provided by the live chat screen. Each message
 * and tool-completion revision supplies a scope so an overwritten same-path file never reads stale
 * cached bytes, while scrolling and recomposition within the same message still hit the cache.
 */
internal interface MediaCache {
    fun cached(source: String, scope: String?): ByteArray?
    suspend fun load(source: String, scope: String?): ByteArray?
    suspend fun download(source: String): ByteArray?
}

internal val LocalMediaCache = staticCompositionLocalOf<MediaCache?> { null }

/** The cache scope of the enclosing message or revision; null in isolated previews and tests. */
internal val LocalMediaScope = compositionLocalOf<String?> { null }

/**
 * Normalizes a message/revision scope for [source]: inline `data:` URLs are immutable, while
 * generated images and remote `http(s)://` URLs scope by message key without live tool revisions.
 */
internal fun effectiveMediaScope(source: String, scope: String?, generated: Boolean = false): String? = when {
    source.startsWith("data:") -> null
    generated || source.startsWith("http://") || source.startsWith("https://") ->
        scope?.substringBefore('#')?.ifEmpty { null }
    else -> scope?.ifEmpty { null }
}

/** Opens the full-screen viewer for a picture. */
internal val LocalOpenImage = staticCompositionLocalOf<(ViewerImage) -> Unit> { {} }

/**
 * What the viewer shows: bytes already at hand, a source to load them from, or its own [fetch] (a picture a
 * reply linked to, read through the chat's profile).
 */
internal class ViewerImage(
    val name: String,
    val source: String? = null,
    val bytes: ByteArray? = null,
    val fetch: (suspend () -> FileDownload)? = null,
    val gallery: ViewerGallery? = null,
    val mediaScope: String? = null,
)

private val ViewerImage.frameKey: Any get() = source?.let { it to mediaScope } ?: this

@OptIn(kotlin.uuid.ExperimentalUuidApi::class)
@Composable
internal fun rememberDeliveryToken(messageKey: String): String = rememberSaveable(messageKey) { kotlin.uuid.Uuid.random().toString() }

/** The pictures and files a reply delivered, under its text. */
@Composable
internal fun ReplyMediaList(
    media: List<ReplyMedia>,
    gallery: List<ReplyMedia> = remember(media) { replyGalleryImages(media) },
    showGallery: Boolean = true,
    imageState: ReplyImageGalleryState = remember { ReplyImageGalleryState() },
    messageKey: String = "",
    mediaScope: String = messageKey,
    deliveryId: String? = null,
    reveal: Modifier? = Modifier,
    modifier: Modifier = Modifier,
) {
    val gallerySources = remember(gallery) { gallery.map { it.source }.toSet() }
    val files = LocalWidgetFiles.current
    val hasContent = media.any { item ->
        (widgetFile(item) != null && files != null) ||
            !item.isImage ||
            item.source !in gallerySources ||
            (showGallery && reveal != null && item.source == gallery.firstOrNull()?.source)
    }
    if (!hasContent) return
    val cache = LocalMediaCache.current
    val fallbackLoad = LocalMediaLoader.current
    val fallbackCached = LocalCachedMedia.current
    val scopeKey = mediaScope.ifEmpty { null }
    val generatedSources = remember(gallery, media) {
        (gallery + media).filter { it.generated }.mapTo(hashSetOf()) { it.source }
    }
    val scopedLoad = remember<suspend (String) -> ByteArray?>(cache, fallbackLoad, scopeKey, generatedSources) {
        if (cache != null) ({ source ->
            cache.load(source, effectiveMediaScope(source, scopeKey, source in generatedSources))
        }) else fallbackLoad
    }
    val scopedCached = remember<(String) -> ByteArray?>(cache, fallbackCached, scopeKey, generatedSources) {
        if (cache != null) ({ source ->
            cache.cached(source, effectiveMediaScope(source, scopeKey, source in generatedSources))
        }) else fallbackCached
    }
    val owner = LocalDeliveryScope.current
    // Never share a live counter between sessions when the gateway supplied no row identity.
    val delivery = deliveryId ?: rememberDeliveryToken(messageKey)
    CompositionLocalProvider(
        LocalMediaLoader provides scopedLoad,
        LocalCachedMedia provides scopedCached,
        LocalMediaScope provides scopeKey,
        LocalDeliveryScope provides (owner + delivery),
    ) {
        Column(modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
            // Keyed, so a picture's loaded bytes never show under another one when the list changes.
            media.forEach { item -> key(item.source) {
                val file = widgetFile(item)
                when {
                    file != null && files != null -> InlineWidget(item.copy(name = file.name), file, files, messageKey)
                    item.isImage && item.source in gallerySources -> {
                        if (showGallery && reveal != null && item.source == gallery.first().source) {
                            Box(reveal.fillMaxWidth(), contentAlignment = Alignment.TopCenter) {
                                imageState.content(gallery)
                            }
                        }
                    }
                    item.isImage -> ReplyImage(
                        item,
                        webImageAllowed = imageState.isAllowed(item.source),
                        onAllowWebImage = { imageState.allow(item.source) },
                    )
                    else -> ReplyFile(item)
                }
            } }
        }
    }
}

@Composable
internal fun ReplyImage(
    item: ReplyMedia,
    webImageAllowed: Boolean,
    onAllowWebImage: () -> Unit,
    viewerGallery: ViewerGallery? = null,
    stablePreview: Boolean = false,
    onRetry: () -> Unit = {},
    thumbnails: (@Composable () -> Unit)? = null,
) {
    val open = LocalOpenImage.current
    val mediaScope = effectiveMediaScope(item.source, LocalMediaScope.current, item.generated)
    val shape = RoundedCornerShape(Theme[radii][radiusMedium])
    val request = remember(item, viewerGallery, mediaScope) {
        ViewerImage(item.name, source = item.source, gallery = viewerGallery, mediaScope = mediaScope)
    }
    // An external image waits for consent even if it is a thumbnail selection.
    val consentHost = replyImageWebHost(item).takeUnless { webImageAllowed }
    val (selected, shown) = rememberPictureTransition(
        request, INLINE_EDGE, canLoad = consentHost == null, retainPrevious = stablePreview,
    )
    var galleryRatio by remember { mutableStateOf<Float?>(null) }
    val pictureRatio = shown?.painter?.let { painter ->
        val size = painter.intrinsicSize
        if (size.isSpecified && size.width > 0f && size.height > 0f) size.width / size.height else 1f
    }
    if (stablePreview && galleryRatio == null && pictureRatio != null) {
        SideEffect { galleryRatio = pictureRatio }
    }
    val ratio = if (stablePreview) galleryRatio ?: pictureRatio else null
    val gallerySize = ratio?.let { aspect ->
        val showStatus = consentHost != null || (selected?.loading == false && shown?.painter == null)
        // Budget the whole gallery, keeping a usable picture even in a short landscape window.
        val viewport = LocalGalleryViewport.current
        val controls = MinTouchTarget + 1.dp + if (thumbnails == null) 0.dp else GalleryThumbnailHeight + 12.dp
        val limit = if (viewport > 0.dp) viewport * 0.6f - controls else 480.dp
        Modifier.heightIn(min = 160.dp, max = 480.dp).layout { measurable, constraints ->
            val height = constraints.constrainHeight(minOf((constraints.maxWidth / aspect).roundToInt(), limit.roundToPx()))
            val frame = measurable.measure(
                constraints.copy(minHeight = height, maxHeight = if (showStatus) constraints.maxHeight else height),
            )
            layout(frame.width, frame.height) { frame.placeRelative(0, 0) }
        }
    } ?: Modifier
    val previewWidth = Modifier.widthIn(max = if (stablePreview) 560.dp else 420.dp).fillMaxWidth()
    if (consentHost != null && ratio == null) {
        Column(previewWidth, verticalArrangement = Arrangement.spacedBy(8.dp)) {
            WebImageConsent(consentHost, onAllowWebImage, Modifier.fillMaxWidth().gallerySwipe(viewerGallery))
            thumbnails?.invoke()
        }
        return
    }
    val canAllowWeb = consentHost != null
    val sameSourceShown = shown?.takeIf { it.image.source == item.source }
    val canOpen = !canAllowWeb && (selected?.painter != null || sameSourceShown?.painter != null)
    val canRetry = !canAllowWeb && sameSourceShown?.painter == null && selected?.loadFailed == true
    val readyImageBytes = selected?.takeUnless { it.loading }?.data?.bytes
        ?: sameSourceShown?.takeUnless { it.loading }?.data?.bytes
    val hover = remember { MutableInteractionSource() }
    val hovered by hover.collectIsHoveredAsState()
    var focused by remember { mutableStateOf(false) }
    Column(
        previewWidth
            .clip(shape).border(1.dp, Theme[colors][stroke], shape).background(Theme[colors][surface])
            .then(if (isDesktop) Modifier.hoverable(hover).onFocusChanged { focused = it.hasFocus }.focusGroup() else Modifier),
    ) {
        Box(
            Modifier
                .fillMaxWidth()
                .then(gallerySize)
                .handCursor(canAllowWeb || canOpen || canRetry)
                .gallerySwipe(viewerGallery)
                // A file that cannot be displayed can still be saved from the keyboard.
                .then(if (isDesktop && !canOpen && readyImageBytes != null) Modifier.focusable() else Modifier)
                .clickable(enabled = canAllowWeb || canOpen || canRetry) {
                    when {
                        canAllowWeb -> onAllowWebImage()
                        canOpen -> {
                            viewerGallery?.select(item)
                            open(if (selected?.painter != null) request else sameSourceShown?.image ?: request)
                        }
                        else -> {
                            selected?.retry?.invoke()
                            onRetry()
                        }
                    }
                },
            contentAlignment = Alignment.Center,
        ) {
            val painter = shown?.painter
            when {
                consentHost != null -> WebImageConsent(consentHost, onAllowWebImage, framed = false)
                painter != null -> Image(
                    painter = painter,
                    contentDescription = shown.image.name,
                    contentScale = ContentScale.Fit,
                    modifier = if (ratio != null) Modifier.fillMaxSize() else
                        Modifier.fillMaxWidth().aspectRatio(pictureRatio ?: 1f).heightIn(max = 480.dp),
                )
                selected?.loading == false -> Row(
                    Modifier.padding(16.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    UnstyledIcon(Lucide.ImageOff, contentDescription = null, tint = Theme[colors][textTertiary], modifier = Modifier.size(18.dp))
                    Column {
                        Text(stringResource(Res.string.chat_load_failed_named, item.name), style = Theme[typography][bodySmall], color = Theme[colors][textTertiary])
                        if (canRetry) Text(stringResource(if (isDesktop) Res.string.chat_retry_click else Res.string.chat_retry_tap), style = Theme[typography][caption], color = Theme[colors][textTertiary])
                    }
                }
                else -> Box(Modifier.fillMaxWidth().height(200.dp), contentAlignment = Alignment.Center) { Spinner() }
            }
        }
        if (thumbnails != null) {
            Box(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp)) {
                thumbnails()
            }
        }
        if (!canAllowWeb) {
            Spacer(Modifier.fillMaxWidth().height(1.dp).background(Theme[colors][stroke]))
            ReplyFile(
                item,
                insidePreview = true,
                imageBytes = readyImageBytes,
                visible = !isDesktop || hovered || focused,
            )
        } else {
            Spacer(Modifier.height(MinTouchTarget + 1.dp))
        }
    }
}

@Composable
private fun WebImageConsent(
    remoteHost: String,
    onAllowWebImage: () -> Unit,
    modifier: Modifier = Modifier,
    framed: Boolean = true,
) {
    val shape = RoundedCornerShape(Theme[radii][radiusMedium])
    val container = if (framed) {
        modifier
            .widthIn(max = 420.dp)
            .fillMaxWidth()
            .clip(shape)
            .border(1.dp, Theme[colors][stroke], shape)
            .background(Theme[colors][surface])
            .handCursor()
            .clickable(onClick = onAllowWebImage)
    } else {
        modifier.fillMaxWidth()
    }
    Row(
        container.padding(horizontal = 14.dp, vertical = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        UnstyledIcon(Lucide.Image, contentDescription = null, tint = Theme[colors][textTertiary], modifier = Modifier.size(18.dp))
        Column(Modifier.weight(1f)) {
            Text(
                if (remoteHost.isEmpty()) stringResource(Res.string.chat_picture_from_web) else stringResource(Res.string.chat_picture_from, remoteHost),
                style = Theme[typography][bodySmall],
                color = Theme[colors][textSecondary],
            )
            Text(stringResource(if (isDesktop) Res.string.chat_picture_load_click else Res.string.chat_picture_load_tap), style = Theme[typography][caption], color = Theme[colors][textTertiary])
        }
    }
}

internal fun replyImageWebHost(item: ReplyMedia): String? = webHost(item.source).takeUnless { item.generated }

/**
 * The site an `http(s)://` picture would be fetched from, empty when the link names none; null for the gateway's
 * own files and inline data.
 */
internal fun webHost(source: String): String? {
    if (!source.startsWith("http://") && !source.startsWith("https://")) return null
    return source.substringAfter("://").substringBefore('/').substringBefore('?').substringBefore('#').substringAfterLast('@')
}

/** The shared frame and file actions for a preview rendered in the chat. */
@Composable
internal fun InlineFilePreviewFrame(
    item: ReplyMedia,
    maxWidth: Dp,
    download: (suspend () -> FileDownload)?,
    content: @Composable () -> Unit,
) {
    val shape = RoundedCornerShape(Theme[radii][radiusMedium])
    Column(
        Modifier.widthIn(max = maxWidth).fillMaxWidth()
            .clip(shape).border(1.dp, Theme[colors][stroke], shape).background(Theme[colors][surface]),
    ) {
        ReplyFile(item, download = download, insidePreview = true)
        Spacer(Modifier.fillMaxWidth().height(1.dp).background(Theme[colors][stroke]))
        content()
    }
}

/** Lengths keep names and paths containing punctuation distinct across accounts and replies. */
internal fun deliveryKey(owner: List<String?>, source: String): String =
    (owner + source).joinToString("") { if (it == null) "-" else "${it.length}:$it" }

/** A delivered file: its name, with Save and Share. */
@Composable
internal fun ReplyFile(
    item: ReplyMedia,
    download: (suspend () -> FileDownload)? = null,
    insidePreview: Boolean = false,
    imageBytes: ByteArray? = null,
    visible: Boolean = true,
    subtitle: String? = null,
    onOpen: (() -> Unit)? = null,
) {
    val load = LocalDeliveredFile.current ?: LocalMediaLoader.current
    val cache = LocalMediaCache.current
    val actions = rememberMediaActions()
    val notify = LocalNotice.current
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var preview by remember(item) { mutableStateOf<ChatPreview?>(null) }
    // Asked when the chat opens, not remembered, so a copy deleted from Files gets Save back.
    val owner = LocalDeliveryScope.current
    val delivery = remember(owner, item) { deliveryKey(owner, item.source) }
    var onPhone by remember(delivery) { mutableStateOf(false) }
    LaunchedEffect(delivery) { onPhone = actions.onPhone(delivery) }
    val shape = RoundedCornerShape(Theme[radii][radiusMedium])
    val imageActions = insidePreview && item.isImage
    val enabled = !imageActions || imageBytes != null
    val openNamed = stringResource(Res.string.chat_open_named, item.name)

    fun withBytes(action: suspend (ByteArray, String) -> Unit) {
        if (busy || !enabled) return
        busy = true
        scope.launch {
            try {
                when {
                    imageActions -> imageBytes?.let { action(it, item.name.withImageExtension(it)) }
                    download != null -> when (val result = download()) {
                        is FileDownload.Ready -> action(result.bytes, item.name)
                        is FileDownload.Failed -> notify(fileProblemWords(result.problem))
                    }
                    else -> {
                        val bytes = if (cache != null) cache.download(item.source) else load(item.source)
                        if (bytes == null) notify(getString(Res.string.chat_get_failed_named, item.name))
                        else action(bytes, item.name)
                    }
                }
            } finally {
                busy = false
            }
        }
    }

    // Keep an in-flight file action alive when the pointer leaves the image.
    if (!visible) {
        Spacer(Modifier.height(MinTouchTarget))
        return
    }
    val container = if (insidePreview) Modifier.fillMaxWidth() else Modifier
        .widthIn(max = 420.dp)
        .fillMaxWidth()
        .clip(shape)
        .border(1.dp, Theme[colors][stroke], shape)
        .background(Theme[colors][surface])
    val verticalPadding = if (insidePreview) 0.dp else 6.dp
    // A widget owns its interactive surface. Opening its source as a static page can leave it blank.
    val row = if (insidePreview && item.preview) container else container.clickable(
        enabled = enabled && !busy, onClickLabel = openNamed,
    ) { withBytes { bytes, name -> preview = ChatPreview(name, bytes) } }
    Row(
        row.padding(start = 14.dp, end = 4.dp, top = verticalPadding, bottom = verticalPadding),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(if (insidePreview) 0.dp else 10.dp),
    ) {
        if (!insidePreview) {
            UnstyledIcon(Lucide.File, contentDescription = null, tint = Theme[colors][textTertiary], modifier = Modifier.size(22.dp))
        }
        if (imageActions) {
            Spacer(Modifier.weight(1f))
        } else Column(
            Modifier.weight(1f).then(
                if (onOpen == null) Modifier else Modifier.handCursor().clickable(role = Role.Button, onClick = onOpen),
            ),
        ) {
            Text(item.name, style = Theme[typography][label], color = Theme[colors][textColor], maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (!insidePreview) {
                Text(subtitle ?: item.name.substringAfterLast('.', stringResource(Res.string.chat_kind_file)).uppercase(), style = Theme[typography][caption], color = Theme[colors][textTertiary])
            }
        }
        if (busy) {
            val slot = if (insidePreview) Modifier.size(MinTouchTarget * 2, MinTouchTarget) else Modifier.size(40.dp)
            Box(slot, contentAlignment = Alignment.Center) { Spinner(Modifier.size(18.dp)) }
        } else {
            if (!onPhone) {
                IconButton(
                    Lucide.Download, contentDescription = stringResource(Res.string.chat_save_named, item.name), enabled = enabled,
                    onClick = {
                        withBytes { bytes, name ->
                            notify(actions.save(bytes, name, delivery))
                            onPhone = actions.onPhone(delivery)
                        }
                    },
                )
            }
            IconButton(
                shareIcon, contentDescription = shareNamed(item.name), enabled = enabled,
                onClick = { withBytes { bytes, name -> actions.shareFailure(bytes, name)?.let(notify) } },
            )
        }
    }
    preview?.let { ChatFilePreview(it, onDismiss = { preview = null }) }
}

/** Shows a short message over the chat (a save result, a failed download). */
internal val LocalNotice = staticCompositionLocalOf<(String) -> Unit> { {} }

/** Full-screen picture with pinch-zoom (double-tap resets), Save and Share. */
@Composable
internal fun ImageViewer(request: ViewerImage, onDismiss: () -> Unit) = key(request) {
    val cache = LocalMediaCache.current
    val fallbackLoad = LocalMediaLoader.current
    val fallbackCached = LocalCachedMedia.current
    val liveGallery = request.gallery
    val galleryScope = liveGallery?.mediaScope ?: request.mediaScope
    val generatedSources = remember(liveGallery?.images) {
        liveGallery?.images?.filter { it.generated }?.mapTo(hashSetOf()) { it.source }.orEmpty()
    }
    fun resolveScope(source: String): String? {
        val effective = effectiveMediaScope(source, galleryScope, source in generatedSources)
        if (source == request.source && request.mediaScope != null && request.mediaScope != effective &&
            cache?.cached(source, effective) == null && cache?.cached(source, request.mediaScope) != null
        ) {
            return request.mediaScope
        }
        return effective
    }
    val scopedLoad = remember<suspend (String) -> ByteArray?>(cache, fallbackLoad, galleryScope, generatedSources, request) {
        if (cache != null) ({ source -> cache.load(source, resolveScope(source)) }) else fallbackLoad
    }
    val scopedCached = remember<(String) -> ByteArray?>(cache, fallbackCached, galleryScope, generatedSources, request) {
        if (cache != null) ({ source -> cache.cached(source, resolveScope(source)) }) else fallbackCached
    }
    CompositionLocalProvider(
        LocalMediaLoader provides scopedLoad,
        LocalCachedMedia provides scopedCached,
        LocalMediaScope provides galleryScope,
    ) {
        ImageViewerContent(request, ::resolveScope, onDismiss)
    }
}

@Composable
private fun ImageViewerContent(request: ViewerImage, resolveScope: (String) -> String?, onDismiss: () -> Unit) {
    val liveGallery = request.gallery
    val gallery = liveGallery?.takeIf { it.images.size > 1 }
    val selected = liveGallery?.selected
    val resolvedScope = selected?.let { resolveScope(it.source) }
    val image = remember(request, selected, resolvedScope) {
        selected?.let {
            ViewerImage(it.name, source = it.source, mediaScope = resolvedScope)
        } ?: request
    }
    val remoteHost = selected?.takeUnless { liveGallery.canLoad(it) }?.let(::replyImageWebHost)
    val load = if (liveGallery != null) rememberGalleryLoader() else LocalMediaLoader.current
    val actions = rememberMediaActions()
    val scope = rememberCoroutineScope()
    val (selectedPicture, shownPicture) = rememberPictureTransition(
        image, VIEWER_EDGE, canLoad = remoteHost == null, retainPrevious = gallery != null, load = load,
    )
    var notice by remember { mutableStateOf<String?>(null) }
    var opening by remember { mutableStateOf(false) }
    LaunchedEffect(notice) {
        if (notice != null) {
            delay(2_500)
            notice = null
        }
    }
    val shownImage = shownPicture?.image ?: image
    val canZoom = shownPicture?.painter != null
    val zoomKey = shownImage.source ?: shownImage
    var scale by remember(zoomKey) { mutableFloatStateOf(1f) }
    var offset by remember(zoomKey) { mutableStateOf(Offset.Zero) }
    // The displayed picture can change while the detector is deciding between a tap and a double tap.
    val zoomOnDoubleTap by rememberUpdatedState<() -> Unit> {
        if (canZoom) {
            scale = if (scale > 1f) 1f else 2.5f
            offset = Offset.Zero
        }
    }
    // Treat small residual zoom as fit for gallery navigation.
    val fitZoom = if (!isDesktop && gallery != null) 1.05f else 1f
    val transform = rememberTransformableState { zoom, pan, _ ->
        scale = (scale * zoom).coerceIn(1f, 6f)
        offset = if (scale <= fitZoom) Offset.Zero else offset + pan
    }

    val chrome = remember { ViewerChrome() }
    val toolbarHover = remember { MutableInteractionSource() }
    val toolbarHovered by toolbarHover.collectIsHoveredAsState()
    val stripHover = remember { MutableInteractionSource() }
    val stripHovered by stripHover.collectIsHoveredAsState()
    LaunchedEffect(gallery == null) { if (gallery == null) chrome.show() }
    AutoHideViewerChrome(chrome, toolbarHovered || stripHovered, enabled = true)

    Dialog(onDismissRequest = onDismiss, properties = fullScreenDialogProperties()) {
        val focus = remember { FocusRequester() }
        fun toggleControls() {
            chrome.toggle()
            if (isDesktop) focus.requestFocus()
        }
        Column(Modifier.fillMaxSize().background(Color.Black).viewerChromeInput(chrome, gallery, autoHide = true, focus = focus)) {
            val toggleLabel = stringResource(if (chrome.visible) Res.string.chat_picture_hide_controls else Res.string.chat_picture_show_controls)
            val toggle = Modifier.semantics { onClick(toggleLabel) { toggleControls(); true } }
            val gestures = Modifier.pointerInput(gallery) {
                detectTapGestures(onTap = { toggleControls() }, onDoubleTap = { zoomOnDoubleTap() })
            }
            Box(
                Modifier.weight(1f).fillMaxWidth().clipToBounds().then(toggle).then(gestures)
                    .gallerySwipe(gallery, consumeMoves = remoteHost != null) { scale <= fitZoom },
                contentAlignment = Alignment.Center,
            ) {
                val painter = shownPicture?.painter
                when {
                    remoteHost != null && selected != null -> WebImageConsent(
                        remoteHost,
                        { liveGallery.allow(selected) },
                        Modifier.windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))
                            .padding(horizontal = 16.dp),
                    )
                    painter != null -> Image(
                        painter = painter,
                        contentDescription = shownPicture.image.name,
                        contentScale = ContentScale.Fit,
                        modifier = Modifier.fillMaxSize()
                            .transformable(transform, canPan = { isDesktop || gallery == null || scale > fitZoom })
                            .graphicsLayer(scaleX = scale, scaleY = scale, translationX = offset.x, translationY = offset.y),
                    )
                    else -> {
                        val error = when {
                            selectedPicture?.loadFailed == true ->
                                selectedPicture.data?.reason ?: stringResource(Res.string.chat_picture_load_failed)
                            selectedPicture?.loading == false -> stringResource(Res.string.chat_picture_show_failed)
                            else -> null
                        }
                        if (error != null) {
                            Text(error, modifier = Modifier.padding(32.dp), style = Theme[typography][bodySmall], color = Color.White, textAlign = TextAlign.Center)
                        } else {
                            Spinner()
                        }
                    }
                }
                notice?.let {
                    Text(
                        it,
                        style = Theme[typography][bodySmall],
                        color = Color.White,
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .padding(bottom = 12.dp, start = 24.dp, end = 24.dp)
                            .background(Color.White.copy(alpha = 0.16f), RoundedCornerShape(Theme[radii][radiusMedium]))
                            .padding(horizontal = 16.dp, vertical = 10.dp),
                    )
                }
            }
            // Reserve the control area even when hidden so a tap never refits the picture.
            Column(
                Modifier.fillMaxWidth().windowInsetsPadding(
                    WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal),
                ),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                if (gallery != null) {
                    Box(
                        Modifier.fillMaxWidth().height(GalleryThumbnailHeight + 12.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        if (chrome.visible) {
                            CompositionLocalProvider(LocalMediaLoader provides load) {
                                GalleryThumbnails(
                                    gallery,
                                    Modifier.padding(horizontal = 8.dp).widthIn(max = 420.dp)
                                        .onFocusChanged { chrome.stripFocused = it.hasFocus }.focusGroup()
                                        .hoverable(stripHover),
                                )
                            }
                        }
                    }
                }
                if (chrome.visible) Row(
                    Modifier.fillMaxWidth().background(Color(0xFF181818)).padding(horizontal = 8.dp)
                        .hoverable(toolbarHover)
                        .onFocusChanged { chrome.toolbarFocused = it.hasFocus }.focusGroup(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    IconButton(Lucide.X, contentDescription = stringResource(Res.string.chat_close), onClick = onDismiss, tint = Color.White)
                    Text(
                        image.name,
                        style = Theme[typography][label],
                        color = Color.White,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f).padding(horizontal = 8.dp),
                    )
                    val sameSourceShown = shownPicture?.takeIf { it.image.source == image.source }
                    val ready = selectedPicture?.data?.bytes?.takeIf { gallery == null || !selectedPicture.loading }
                        ?: sameSourceShown?.takeUnless { it.loading }?.data?.bytes
                    IconButton(
                        Lucide.Download,
                        contentDescription = stringResource(Res.string.chat_save),
                        onClick = { ready?.let { scope.launch { notice = actions.save(it, image.name.withImageExtension(it)) } } },
                        enabled = ready != null,
                        tint = Color.White,
                    )
                    IconButton(
                        shareIcon,
                        contentDescription = shareText(),
                        onClick = {
                            if (ready != null && !opening) {
                                notice = null
                                opening = true
                                scope.launch {
                                    try {
                                        notice = actions.shareFailure(ready, image.name.withImageExtension(ready))
                                    } finally {
                                        opening = false
                                    }
                                }
                            }
                        },
                        enabled = ready != null && !opening,
                        tint = Color.White,
                    )
                } else Spacer(Modifier.height(MinTouchTarget))
            }
        }
    }
}

private data class LoadedBytes(val bytes: ByteArray?, val reason: String? = null)

private class PictureFrame(
    val image: ViewerImage,
    val data: LoadedBytes?,
    private val picture: AttachmentPicture?,
    val retry: () -> Unit,
) {
    val painter: Painter? get() = picture?.painter
    val loadFailed: Boolean get() = data != null && data.bytes == null
    val loading: Boolean get() = data == null || picture?.decoding == true
}

@Composable
private fun rememberPictureFrame(image: ViewerImage, maxEdge: Int, load: suspend (String) -> ByteArray?): PictureFrame {
    var attempt by remember { mutableIntStateOf(0) }
    val initial = image.bytes ?: if (attempt == 0 && image.gallery != null && maxEdge == INLINE_EDGE && image.fetch == null) {
        val cached = LocalCachedMedia.current
        remember(cached, image.source) { image.source?.let(cached) }
    } else null
    val data by produceState<LoadedBytes?>(initial?.let(::LoadedBytes), attempt) {
        if (initial != null) return@produceState
        value = null
        val fetch = image.fetch
        value = if (fetch != null) {
            when (val result = fetch()) {
                is FileDownload.Ready -> LoadedBytes(result.bytes)
                is FileDownload.Failed -> LoadedBytes(null, fileProblemWords(result.problem))
            }
        } else {
            val bytes = if (maxEdge == INLINE_EDGE) withTimeoutOrNull(INLINE_IMAGE_LOAD_TIMEOUT) { image.source?.let { load(it) } }
                else image.source?.let { load(it) }
            LoadedBytes(bytes)
        }
    }
    val picture = data?.bytes?.let { rememberAttachmentPicture(it, maxEdge) }
    return PictureFrame(image, data, picture) { attempt++ }
}

/** Keep the displayed decoder alive until the next gallery image is ready, including animated images. */
@Composable
private fun rememberPictureTransition(
    image: ViewerImage,
    maxEdge: Int,
    canLoad: Boolean,
    retainPrevious: Boolean,
    load: suspend (String) -> ByteArray? = LocalMediaLoader.current,
): Pair<PictureFrame?, PictureFrame?> {
    var presented by remember { mutableStateOf<ViewerImage?>(null) }
    val sameSourceRefresh = presented != null && presented?.source != null &&
        presented?.source == image.source && presented?.frameKey != image.frameKey
    val keepPrevious = retainPrevious || sameSourceRefresh
    val previous = presented?.takeIf { keepPrevious && canLoad && it.frameKey != image.frameKey }
    var selected: PictureFrame? = null
    var fallback: PictureFrame? = null
    if (canLoad) {
        for (request in listOfNotNull(previous, image)) {
            val frame = key(request.frameKey) { rememberPictureFrame(request, maxEdge, load) }
            if (request === image) selected = frame else fallback = frame
        }
    }
    if (selected?.loading != true) {
        if (selected?.painter != null) {
            if (retainPrevious || image.source != null) SideEffect { presented = image }
        } else if (!sameSourceRefresh || fallback?.painter == null) {
            if (retainPrevious || presented != null) SideEffect { presented = null }
        }
    }
    val useFallback = fallback?.painter != null &&
        (selected?.loading == true || (sameSourceRefresh && selected?.painter == null))
    return selected to if (useFallback) fallback else selected
}

internal class AttachmentPicture(val painter: Painter?, val decoding: Boolean)

@Composable
private fun rememberAttachmentPicture(bytes: ByteArray, maxEdge: Int): AttachmentPicture {
    rememberGifPicture(bytes, maxEdge)?.let { return it }
    val decoded = rememberDecodedImage(bytes, maxEdge)
    val painter = decoded.bitmap?.let { bitmap -> remember(bitmap) { BitmapPainter(bitmap) } }
    return AttachmentPicture(painter, decoded.decoding)
}

@Composable
internal expect fun rememberGifPicture(bytes: ByteArray, maxEdge: Int): AttachmentPicture?

/** History and replies don't always carry an extension ("Image"); sniff one so other apps open the file. */
private fun String.withImageExtension(bytes: ByteArray): String {
    if ('.' in this) return this
    val ext = when {
        bytes.size > 3 && bytes[0] == 0x89.toByte() && bytes[1] == 'P'.code.toByte() -> "png"
        bytes.size > 3 && bytes[0] == 'G'.code.toByte() && bytes[1] == 'I'.code.toByte() -> "gif"
        bytes.size > 11 && bytes[8] == 'W'.code.toByte() && bytes[9] == 'E'.code.toByte() -> "webp"
        else -> "jpg"
    }
    return "$this.$ext"
}

/** Long edge of a reply's inline picture: sharp on a phone, light on memory. */
private const val INLINE_EDGE = 1280

/** Long edge in the viewer, enough to zoom into text. */
private const val VIEWER_EDGE = 3072
