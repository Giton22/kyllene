package dev.hermeskotlin.ui.chat

import dev.hermeskotlin.ui.fullScreenDialogProperties
import dev.hermeskotlin.ui.clearOfWindowControls
import dev.hermeskotlin.ui.isDesktop
import dev.hermeskotlin.ui.resources.*
import org.jetbrains.compose.resources.getString
import org.jetbrains.compose.resources.stringResource
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusGroup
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
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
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
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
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
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** Loads a picture or file the chat shows by source (see `ChatViewModel.loadMedia`); null when unavailable. */
internal val LocalMediaLoader = staticCompositionLocalOf<suspend (String) -> ByteArray?> { { null } }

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
)

/** The pictures and files a reply delivered, under its text. */
@Composable
internal fun ReplyMediaList(
    media: List<ReplyMedia>,
    gallery: List<ReplyMedia> = remember(media) { replyGalleryImages(media) },
    showGallery: Boolean = true,
    imageState: ReplyImageGalleryState = remember { ReplyImageGalleryState() },
) {
    val gallerySources = remember(gallery) { gallery.map { it.source }.toSet() }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        // Keyed, so a picture's loaded bytes never show under another one when the list changes.
        media.forEach { item -> key(item.source) {
            val file = widgetFile(item)
            val files = LocalWidgetFiles.current
            when {
                file != null && files != null -> InlineWidget(item, file, files)
                item.isImage && item.source in gallerySources -> {
                    if (showGallery && item.source == gallery.first().source) ReplyImageGallery(gallery, imageState)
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

@Composable
internal fun ReplyImage(
    item: ReplyMedia,
    webImageAllowed: Boolean,
    onAllowWebImage: () -> Unit,
    viewerGallery: ViewerGallery? = null,
) {
    val load = LocalMediaLoader.current
    val open = LocalOpenImage.current
    val shape = RoundedCornerShape(Theme[radii][radiusMedium])
    // A picture from the web waits for a tap: fetching it tells that site you read the reply, and a
    // reply steered by something the agent read could put data in the address. A generated picture's
    // address came from the image tool, so it loads like on Desktop.
    val remoteHost = remember(item) { replyImageWebHost(item) }
    if (remoteHost != null && !webImageAllowed) {
        WebImageConsent(remoteHost, onAllowWebImage)
        return
    }
    // Bumped by a tap on a failed card, to ask again (a dropped link, a file not there yet).
    var attempt by remember(item.source) { mutableIntStateOf(0) }
    var failed by remember(item.source) { mutableStateOf(false) }
    val bytes by produceState<ByteArray?>(null, item.source, attempt) {
        failed = false
        // A gateway that won't hand the file over shouldn't leave a spinner forever.
        value = withTimeoutOrNull(20_000) { load(item.source) }
        if (value == null) failed = true
    }
    val picture = bytes?.let { rememberAttachmentPicture(it, maxEdge = INLINE_EDGE) }
    val painter = picture?.painter
    Box(
        Modifier
            .widthIn(max = 420.dp)
            .fillMaxWidth()
            .clip(shape)
            .border(1.dp, Theme[colors][stroke], shape)
            .background(Theme[colors][surface])
            .handCursor(painter != null || failed)
            .clickable(enabled = painter != null || failed) {
                if (painter != null) open(ViewerImage(item.name, source = item.source, gallery = viewerGallery)) else attempt++
            },
        contentAlignment = Alignment.Center,
    ) {
        when {
            painter != null -> {
                val size = painter.intrinsicSize
                val ratio = if (size.isSpecified && size.width > 0f && size.height > 0f) size.width / size.height else 1f
                Image(
                    painter = painter,
                    contentDescription = item.name,
                    contentScale = ContentScale.Fit,
                    modifier = Modifier.fillMaxWidth().aspectRatio(ratio).heightIn(max = 480.dp),
                )
            }
            failed || picture?.decoding == false -> Row(
                Modifier.padding(16.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                UnstyledIcon(Lucide.ImageOff, contentDescription = null, tint = Theme[colors][textTertiary], modifier = Modifier.size(18.dp))
                Column {
                    Text(stringResource(Res.string.chat_load_failed_named, item.name), style = Theme[typography][bodySmall], color = Theme[colors][textTertiary])
                    if (failed) Text(stringResource(if (isDesktop) Res.string.chat_retry_click else Res.string.chat_retry_tap), style = Theme[typography][caption], color = Theme[colors][textTertiary])
                }
            }
            else -> Box(Modifier.fillMaxWidth().height(200.dp), contentAlignment = Alignment.Center) { Spinner() }
        }
    }
}

@Composable
private fun WebImageConsent(remoteHost: String, onAllowWebImage: () -> Unit) {
    val shape = RoundedCornerShape(Theme[radii][radiusMedium])
    Row(
        Modifier
            .widthIn(max = 420.dp)
            .fillMaxWidth()
            .clip(shape)
            .border(1.dp, Theme[colors][stroke], shape)
            .background(Theme[colors][surface])
            .handCursor()
            .clickable(onClick = onAllowWebImage)
            .padding(horizontal = 14.dp, vertical = 12.dp),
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

/** A delivered file: its name, with Save and Share. */
@Composable
internal fun ReplyFile(item: ReplyMedia, download: (suspend () -> FileDownload)? = null) {
    val load = LocalMediaLoader.current
    val actions = rememberMediaActions()
    val notify = LocalNotice.current
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    val shape = RoundedCornerShape(Theme[radii][radiusMedium])

    fun withBytes(action: suspend (ByteArray) -> Unit) {
        if (busy) return
        busy = true
        scope.launch {
            try {
                if (download != null) {
                    when (val result = download()) {
                        is FileDownload.Ready -> action(result.bytes)
                        is FileDownload.Failed -> notify(fileProblemWords(result.problem))
                    }
                } else {
                    val bytes = load(item.source)
                    if (bytes == null) notify(getString(Res.string.chat_get_failed_named, item.name)) else action(bytes)
                }
            } finally {
                busy = false
            }
        }
    }

    Row(
        Modifier
            .widthIn(max = 420.dp)
            .fillMaxWidth()
            .clip(shape)
            .border(1.dp, Theme[colors][stroke], shape)
            .background(Theme[colors][surface])
            .padding(start = 14.dp, end = 4.dp, top = 6.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        UnstyledIcon(Lucide.File, contentDescription = null, tint = Theme[colors][textTertiary], modifier = Modifier.size(22.dp))
        Column(Modifier.weight(1f)) {
            Text(item.name, style = Theme[typography][label], color = Theme[colors][textColor], maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(item.name.substringAfterLast('.', stringResource(Res.string.chat_kind_file)).uppercase(), style = Theme[typography][caption], color = Theme[colors][textTertiary])
        }
        if (busy) {
            Box(Modifier.size(40.dp), contentAlignment = Alignment.Center) { Spinner(Modifier.size(18.dp)) }
        } else {
            IconButton(Lucide.Download, contentDescription = stringResource(Res.string.chat_save_named, item.name), onClick = { withBytes { notify(actions.save(it, item.name)) } })
            IconButton(shareIcon, contentDescription = shareNamed(item.name), onClick = { withBytes { actions.shareFailure(it, item.name)?.let(notify) } })
        }
    }
}

/** Shows a short message over the chat (a save result, a failed download). */
internal val LocalNotice = staticCompositionLocalOf<(String) -> Unit> { {} }

/** Full-screen picture with pinch-zoom (double-tap resets), Save and Share. */
@Composable
internal fun ImageViewer(request: ViewerImage, onDismiss: () -> Unit) = key(request) {
    val gallery = request.gallery
    val selected = gallery?.selected
    val image = remember(request, selected) { selected?.let { ViewerImage(it.name, source = it.source) } ?: request }
    val remoteHost = selected?.takeUnless { gallery.canLoad(it) }?.let(::replyImageWebHost)
    val load = if (gallery != null) rememberGalleryLoader() else LocalMediaLoader.current
    val actions = rememberMediaActions()
    val scope = rememberCoroutineScope()
    var failed by remember(image) { mutableStateOf<String?>(null) }
    val bytes = key(image, remoteHost) {
        val loaded by produceState(image.bytes) {
            if (value != null || remoteHost != null) return@produceState
            val fetch = image.fetch
            if (fetch != null) {
                when (val result = fetch()) {
                    is FileDownload.Ready -> value = result.bytes
                    is FileDownload.Failed -> failed = fileProblemWords(result.problem)
                }
            } else {
                value = image.source?.let { load(it) }
                if (value == null) failed = getString(Res.string.chat_picture_load_failed)
            }
        }
        loaded
    }
    var notice by remember(image) { mutableStateOf<String?>(null) }
    var opening by remember(image) { mutableStateOf(false) }
    LaunchedEffect(notice) {
        if (notice != null) {
            delay(2_500)
            notice = null
        }
    }
    var scale by remember(image) { mutableFloatStateOf(1f) }
    var offset by remember(image) { mutableStateOf(Offset.Zero) }
    val transform = rememberTransformableState { zoom, pan, _ ->
        scale = (scale * zoom).coerceIn(1f, 6f)
        offset = if (scale == 1f) Offset.Zero else offset + pan
    }

    val chrome = remember { ViewerChrome() }
    val stripHover = remember { MutableInteractionSource() }
    val stripHovered by stripHover.collectIsHoveredAsState()
    AutoHideViewerChrome(chrome, stripHovered, enabled = gallery != null)
    val compact = gallery != null

    Dialog(onDismissRequest = onDismiss, properties = fullScreenDialogProperties()) {
        val focus = remember { FocusRequester() }
        fun toggleControls() {
            chrome.toggle()
            if (isDesktop) focus.requestFocus()
        }
        Box(Modifier.fillMaxSize().background(Color.Black).viewerChromeInput(chrome, gallery, autoHide = compact, focus = focus)) {
            val toggle = if (gallery != null) {
                val label = stringResource(if (chrome.visible) Res.string.chat_picture_hide_controls else Res.string.chat_picture_show_controls)
                Modifier.semantics { onClick(label) { toggleControls(); true } }
            } else Modifier
            Box(
                Modifier.fillMaxSize().then(toggle).pointerInput(image, gallery) {
                    detectTapGestures(
                        onTap = if (gallery != null) ({ toggleControls() }) else null,
                        onDoubleTap = {
                            scale = if (scale > 1f) 1f else 2.5f
                            offset = Offset.Zero
                        },
                    )
                },
                contentAlignment = Alignment.Center,
            ) {
                val picture = bytes?.let { rememberAttachmentPicture(it, maxEdge = VIEWER_EDGE) }
                val painter = picture?.painter
                when {
                    remoteHost != null && selected != null -> WebImageConsent(remoteHost) { gallery.allow(selected) }
                    painter != null -> Image(
                        painter = painter,
                        contentDescription = image.name,
                        contentScale = ContentScale.Fit,
                        modifier = Modifier.fillMaxSize().transformable(transform)
                            .graphicsLayer(scaleX = scale, scaleY = scale, translationX = offset.x, translationY = offset.y),
                    )
                    else -> {
                        val error = failed ?: stringResource(Res.string.chat_picture_show_failed).takeIf { picture?.decoding == false }
                        if (error != null) {
                            Text(error, modifier = Modifier.padding(32.dp), style = Theme[typography][bodySmall], color = Color.White, textAlign = TextAlign.Center)
                        } else {
                            Spinner()
                        }
                    }
                }
            }
            val toolbar = if (compact) {
                Modifier.fillMaxWidth().clearOfWindowControls().windowInsetsPadding(WindowInsets.safeDrawing)
                    .wrapContentWidth(Alignment.Start).widthIn(max = 220.dp).fillMaxWidth()
                    .onFocusChanged { chrome.toolbarFocused = it.hasFocus }.focusGroup()
                    .background(Color.Black.copy(alpha = 0.72f), RoundedCornerShape(Theme[radii][radiusMedium]))
                    .padding(horizontal = 8.dp)
            } else {
                Modifier.fillMaxWidth().background(Color.Black.copy(alpha = 0.55f)).clearOfWindowControls()
                    .windowInsetsPadding(WindowInsets.safeDrawing).padding(horizontal = 8.dp, vertical = 4.dp)
            }
            if (chrome.visible) Row(
                toolbar,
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
                val ready = bytes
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
            }
            if (chrome.visible && gallery != null) {
                CompositionLocalProvider(LocalMediaLoader provides load) {
                    GalleryThumbnails(
                        gallery,
                        Modifier.align(Alignment.BottomCenter)
                            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal))
                            .padding(8.dp).widthIn(max = 420.dp)
                            .onFocusChanged { chrome.stripFocused = it.hasFocus }.focusGroup()
                            .hoverable(stripHover)
                            .background(Color.Black.copy(alpha = 0.72f), RoundedCornerShape(Theme[radii][radiusMedium]))
                            .padding(6.dp),
                    )
                }
            }
            notice?.let {
                Text(
                    it,
                    style = Theme[typography][bodySmall],
                    color = Color.White,
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .navigationBarsPadding()
                        .padding(bottom = if (gallery != null && chrome.visible) 96.dp else 24.dp, start = 24.dp, end = 24.dp)
                        .background(Color.White.copy(alpha = 0.16f), RoundedCornerShape(Theme[radii][radiusMedium]))
                        .padding(horizontal = 16.dp, vertical = 10.dp),
                )
            }
        }
    }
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
