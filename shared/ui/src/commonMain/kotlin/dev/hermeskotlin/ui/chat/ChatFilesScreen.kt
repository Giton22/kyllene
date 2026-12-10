package dev.hermeskotlin.ui.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import com.composables.icons.lucide.ArrowLeft
import com.composables.icons.lucide.Lucide
import com.composeunstyled.Text
import com.composeunstyled.theme.Theme
import dev.hermeskotlin.core.chat.ChatState
import dev.hermeskotlin.core.chat.ReplyMedia
import dev.hermeskotlin.core.chat.SharedChatMedia
import dev.hermeskotlin.core.chat.sharedChatMedia
import dev.hermeskotlin.core.media.GatewayFile
import dev.hermeskotlin.designsystem.background
import dev.hermeskotlin.designsystem.bodySmall
import dev.hermeskotlin.designsystem.colors
import dev.hermeskotlin.designsystem.components.Button
import dev.hermeskotlin.designsystem.components.ButtonVariant
import dev.hermeskotlin.designsystem.components.IconButton
import dev.hermeskotlin.designsystem.components.SegmentedControl
import dev.hermeskotlin.designsystem.components.Spinner
import dev.hermeskotlin.designsystem.components.Toast
import dev.hermeskotlin.designsystem.text as textColor
import dev.hermeskotlin.designsystem.textSecondary
import dev.hermeskotlin.designsystem.title as titleStyle
import dev.hermeskotlin.designsystem.typography
import dev.hermeskotlin.ui.DialogStatusBarAppearance
import dev.hermeskotlin.ui.clearOfWindowControls
import dev.hermeskotlin.ui.components.fullMessageTime
import dev.hermeskotlin.ui.components.uses24HourClock
import dev.hermeskotlin.ui.fullScreenDialogProperties
import dev.hermeskotlin.ui.resources.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withContext
import org.jetbrains.compose.resources.stringResource

private enum class FilesTab { Images, OtherFiles }

@Composable
internal fun ChatFilesScreen(
    title: String,
    state: ChatState,
    onDismiss: () -> Unit,
    onLoadOlder: suspend () -> Boolean,
    loadThumbnail: suspend (String) -> ByteArray?,
    widgetFiles: WidgetFiles?,
    loadFile: suspend (GatewayFile) -> FileLoad,
    downloadFile: suspend (GatewayFile) -> FileDownload,
) {
    val messages = state.messages
    val media by produceState<List<SharedChatMedia>?>(null, messages) {
        value = withContext(Dispatchers.Default) { sharedChatMedia(messages) }
    }
    val images = remember(media) { chatFileImages(media.orEmpty().map { it.media }) }
    val documents = remember(media) { media.orEmpty().filter { !it.media.isImage || widgetFile(it.media) != null } }
    var tab by rememberSaveable { mutableStateOf(FilesTab.Images) }
    val imageState = remember { ReplyImageGalleryState() }
    val thumbnailSlots = remember { Semaphore(2) }
    val scope = rememberCoroutineScope()
    var requestingEarlier by remember { mutableStateOf(false) }
    var earlierFailed by remember { mutableStateOf(false) }
    var viewing by remember { mutableStateOf<ViewerImage?>(null) }
    var previewing by remember { mutableStateOf<GatewayFile?>(null) }
    var notice by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(notice) {
        if (notice != null) {
            delay(2_500)
            notice = null
        }
    }
    val imagesTab = tab == FilesTab.Images
    val use24Hour = uses24HourClock()
    val imageLabel = stringResource(Res.string.chat_shared_images)
    val filesLabel = stringResource(Res.string.chat_shared_other_files)
    val incomplete = state.olderMessages || !state.historyRead

    Dialog(onDismissRequest = onDismiss, properties = fullScreenDialogProperties()) {
        val surface = Theme[colors][background]
        DialogStatusBarAppearance(lightBackground = surface.luminance() > 0.5f)
        Box(
            Modifier.fillMaxSize().background(surface)
                .windowInsetsPadding(WindowInsets.safeDrawing).clearOfWindowControls(),
            contentAlignment = Alignment.TopCenter,
        ) {
            Column(Modifier.widthIn(max = 880.dp).fillMaxSize()) {
                Row(
                    Modifier.fillMaxWidth().padding(start = 8.dp, end = 16.dp, top = 8.dp, bottom = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    IconButton(Lucide.ArrowLeft, contentDescription = stringResource(Res.string.common_back), onClick = onDismiss)
                    Column {
                        Text(
                            stringResource(Res.string.chat_attach_files),
                            Modifier.semantics { heading() },
                            style = Theme[typography][titleStyle],
                            color = Theme[colors][textColor],
                        )
                        if (title.isNotBlank()) Text(
                            title, style = Theme[typography][bodySmall], color = Theme[colors][textSecondary],
                            maxLines = 1, overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                SegmentedControl(
                    options = FilesTab.entries,
                    selected = tab,
                    onSelect = { tab = it },
                    optionLabel = { if (it == FilesTab.Images) imageLabel else filesLabel },
                    modifier = Modifier.padding(horizontal = 16.dp),
                )
                CompositionLocalProvider(LocalNotice provides { notice = it }) {
                    key(tab) {
                        LazyVerticalGrid(
                            columns = GridCells.Adaptive(100.dp),
                            modifier = Modifier.fillMaxSize(),
                            contentPadding = PaddingValues(16.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            if (imagesTab) {
                                items(images, key = { it.source }) { image ->
                                    ChatImageThumbnail(image, imageState.isAllowed(image.source), loadThumbnail, thumbnailSlots) {
                                        imageState.chosenSource = image.source
                                        viewing = ViewerImage(image.name, source = image.source, gallery = ViewerGallery(images, imageState))
                                    }
                                }
                            } else {
                                items(documents, key = { it.media.source }, span = { GridItemSpan(maxLineSpan) }) { entry ->
                                    val widget = widgetFile(entry.media)
                                    val file = widget ?: deliveredFilePreview(entry.media.source)
                                    ReplyFile(
                                        entry.media,
                                        download = if (widget != null && widgetFiles != null) {
                                            { downloadWidget(widgetFiles, widget) }
                                        } else null,
                                        subtitle = entry.timestamp?.let { fullMessageTime(it, use24Hour) },
                                        onOpen = file?.let { { previewing = it } },
                                    )
                                }
                            }
                            if (if (imagesTab) images.isEmpty() else documents.isEmpty()) {
                                item(span = { GridItemSpan(maxLineSpan) }) {
                                    if (!state.historyLoaded || media == null) {
                                        Spinner(Modifier.size(20.dp))
                                    } else {
                                        val text = when {
                                            imagesTab && incomplete -> Res.string.chat_shared_no_images_yet
                                            imagesTab -> Res.string.chat_shared_no_images
                                            incomplete -> Res.string.chat_shared_no_files_yet
                                            else -> Res.string.chat_shared_no_files
                                        }
                                        FilesHint(stringResource(text))
                                    }
                                }
                            }
                            if (state.olderMessages || !state.historyRead || earlierFailed) {
                                item(span = { GridItemSpan(maxLineSpan) }) {
                                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                        if (!state.historyRead) FilesHint(stringResource(Res.string.chat_shared_history_unavailable))
                                        if (earlierFailed) FilesHint(stringResource(Res.string.chat_shared_earlier_failed))
                                        if (state.olderMessages) Button(
                                            stringResource(Res.string.chat_shared_load_earlier),
                                            variant = ButtonVariant.Secondary,
                                            enabled = !requestingEarlier && !state.loadingOlder,
                                            loading = requestingEarlier || state.loadingOlder,
                                            onClick = {
                                                requestingEarlier = true
                                                earlierFailed = false
                                                scope.launch {
                                                    try {
                                                        earlierFailed = !onLoadOlder()
                                                    } finally {
                                                        requestingEarlier = false
                                                    }
                                                }
                                            },
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
            notice?.let { Toast(it, Modifier.align(Alignment.BottomCenter).padding(16.dp), onDismiss = { notice = null }) }
        }
        GatewayFileViewer(previewing, onDismiss = { previewing = null }, load = loadFile, download = downloadFile)
        viewing?.let { image -> ImageViewer(image, onDismiss = { viewing = null }) }
    }
}

@Composable
private fun FilesHint(text: String) {
    Text(text, style = Theme[typography][bodySmall], color = Theme[colors][textSecondary])
}

/** Browsing the archive can reveal old tool output, so every external image waits for consent. */
internal fun chatFileImages(media: List<ReplyMedia>): List<ReplyMedia> =
    replyGalleryImages(media).map { item ->
        if (item.generated && webHost(item.source) != null) item.copy(generated = false) else item
    }

/** A delivery path names the file verbatim, including characters that a Markdown link would decode. */
internal fun deliveredFilePreview(source: String): GatewayFile? = when {
    source.startsWith("~/") || (source.startsWith("/") && !source.startsWith("//")) -> GatewayFile(source)
    else -> GatewayFile.fromLink(source)
}
