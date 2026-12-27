package dev.hermeskotlin.ui.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.composables.icons.lucide.File
import com.composables.icons.lucide.Lucide
import com.composeunstyled.Text
import com.composeunstyled.UnstyledIcon
import com.composeunstyled.theme.Theme
import dev.hermeskotlin.core.chat.SharedChatMedia
import dev.hermeskotlin.core.media.GatewayFile
import dev.hermeskotlin.designsystem.bodySmall
import dev.hermeskotlin.designsystem.caption
import dev.hermeskotlin.designsystem.colors
import dev.hermeskotlin.designsystem.components.Button
import dev.hermeskotlin.designsystem.components.ButtonVariant
import dev.hermeskotlin.designsystem.components.Spinner
import dev.hermeskotlin.designsystem.components.handCursor
import dev.hermeskotlin.designsystem.label
import dev.hermeskotlin.designsystem.surface
import dev.hermeskotlin.designsystem.text as textColor
import dev.hermeskotlin.designsystem.textSecondary
import dev.hermeskotlin.designsystem.typography
import dev.hermeskotlin.ui.components.fullMessageTime
import dev.hermeskotlin.ui.components.uses24HourClock
import dev.hermeskotlin.ui.resources.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jetbrains.compose.resources.stringResource

@Composable
internal fun ChatFilesGrid(
    tab: FilesTab,
    streamed: List<SharedChatMedia>,
    saved: List<DeviceChatFile>?,
    readingDevice: Boolean,
    loadingMore: Boolean,
    hasMore: Boolean,
    earlierFailed: Boolean,
    retryOnly: Boolean,
    loadThumbnail: suspend (String) -> ByteArray?,
    thumbnails: ChatThumbnailCache,
    imageState: ReplyImageGalleryState,
    downloadFile: suspend (GatewayFile) -> FileDownload,
    onOpenImage: (ViewerImage) -> Unit,
    onOpenFile: (GatewayFile) -> Unit,
    onOpenDeviceFile: (DeviceChatFile) -> Unit,
    onShowMore: () -> Unit,
) {
    val imagesTab = tab == FilesTab.Images
    val gallery = remember(streamed, imageState, thumbnails) {
        ViewerGallery(chatFileImages(streamed.map { it.media }), imageState, thumbnails)
    }
    val use24Hour = uses24HourClock()
    LazyVerticalGrid(
        columns = GridCells.Adaptive(100.dp),
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        item(key = "device", span = { GridItemSpan(maxLineSpan) }) {
            FilesSectionTitle(stringResource(Res.string.chat_shared_on_device))
        }
        if (saved.isNullOrEmpty()) {
            item(span = { GridItemSpan(maxLineSpan) }) {
                when {
                    readingDevice -> Spinner(Modifier.size(20.dp))
                    saved == null -> FilesHint(stringResource(Res.string.chat_shared_device_unavailable))
                    else -> FilesHint(stringResource(Res.string.chat_shared_no_device_files))
                }
            }
        } else if (imagesTab) {
            items(saved, key = { "saved:${it.id}" }) { file ->
                ChatImageThumbnail(
                    file.name, file.thumbnail,
                    cache = thumbnails, thumbnailKey = ChatThumbnailKey("saved:${file.id}", file.modifiedAt),
                ) {
                    onOpenDeviceFile(file)
                }
            }
        } else {
            items(saved, key = { "saved:${it.id}" }, span = { GridItemSpan(maxLineSpan) }) { file ->
                DeviceFileRow(file, use24Hour) { onOpenDeviceFile(file) }
            }
        }
        item(key = "chat", span = { GridItemSpan(maxLineSpan) }) {
            FilesSectionTitle(stringResource(Res.string.chat_shared_from_chat), Modifier.padding(top = 10.dp))
        }
        if (imagesTab) {
            items(gallery.images, key = { "reply:${it.source}" }) { image ->
                ChatImageThumbnail(
                    image.name,
                    load = {
                        val bytes = loadThumbnail(image.source)
                        bytes?.let { withContext(Dispatchers.Default) { decodeImageBitmap(it, THUMBNAIL_EDGE) } }
                    },
                    blocked = !gallery.canLoad(image),
                    cache = thumbnails, thumbnailKey = ChatThumbnailKey("reply:${image.source}"),
                ) {
                    gallery.select(image)
                    onOpenImage(ViewerImage(image.name, source = image.source, gallery = gallery))
                }
            }
        } else {
            items(streamed, key = { "reply:${it.media.source}" }, span = { GridItemSpan(maxLineSpan) }) { entry ->
                val file = widgetFile(entry.media) ?: GatewayFile.fromDelivery(entry.media.source)
                ReplyFile(
                    entry.media,
                    download = file?.let { { downloadFile(it) } },
                    subtitle = entry.timestamp?.let { fullMessageTime(it, use24Hour) },
                    onOpen = file?.let { { onOpenFile(it) } },
                )
            }
        }
        if (streamed.isEmpty() && !loadingMore && !earlierFailed) {
            item(span = { GridItemSpan(maxLineSpan) }) {
                val empty = when {
                    imagesTab && hasMore -> Res.string.chat_shared_no_images_yet
                    imagesTab -> Res.string.chat_shared_no_images
                    hasMore -> Res.string.chat_shared_no_files_yet
                    else -> Res.string.chat_shared_no_files
                }
                FilesHint(stringResource(empty))
            }
        }
        if (hasMore || earlierFailed || loadingMore) {
            item(key = "paging", span = { GridItemSpan(maxLineSpan) }) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (earlierFailed && !loadingMore) FilesHint(stringResource(Res.string.chat_shared_earlier_failed))
                    Button(
                        stringResource(if (retryOnly && !loadingMore) Res.string.chat_retry else Res.string.chat_shared_show_more),
                        variant = ButtonVariant.Secondary,
                        enabled = !loadingMore,
                        loading = loadingMore,
                        onClick = onShowMore,
                    )
                }
            }
        }
    }
}

@Composable
private fun FilesSectionTitle(text: String, modifier: Modifier = Modifier) {
    Text(text, modifier.semantics { heading() }, style = Theme[typography][label], color = Theme[colors][textColor])
}

@Composable
private fun FilesHint(text: String) {
    Text(text, style = Theme[typography][bodySmall], color = Theme[colors][textSecondary])
}

@Composable
private fun DeviceFileRow(file: DeviceChatFile, use24Hour: Boolean, onOpen: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 48.dp).clip(RoundedCornerShape(12.dp))
            .background(Theme[colors][surface]).handCursor().clickable(role = Role.Button, onClick = onOpen)
            .padding(horizontal = 14.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        UnstyledIcon(Lucide.File, contentDescription = null, tint = Theme[colors][textSecondary], modifier = Modifier.size(22.dp))
        Column(Modifier.weight(1f)) {
            Text(file.name, style = Theme[typography][label], color = Theme[colors][textColor], maxLines = 1, overflow = TextOverflow.Ellipsis)
            file.modifiedAt?.let {
                Text(fullMessageTime(it, use24Hour), style = Theme[typography][caption], color = Theme[colors][textSecondary])
            }
        }
    }
}
