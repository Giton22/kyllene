package dev.hermeskotlin.ui.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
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
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import com.composables.icons.lucide.ArrowLeft
import com.composables.icons.lucide.Lucide
import com.composeunstyled.theme.Theme
import dev.hermeskotlin.core.chat.ChatFilesHistory
import dev.hermeskotlin.core.chat.ChatFilesHistoryResult
import dev.hermeskotlin.core.chat.ChatMessage
import dev.hermeskotlin.core.chat.sharedChatMedia
import dev.hermeskotlin.core.chat.ReplyMedia
import dev.hermeskotlin.core.chat.SharedChatMedia
import dev.hermeskotlin.core.media.GatewayFile
import dev.hermeskotlin.designsystem.background
import dev.hermeskotlin.designsystem.colors
import dev.hermeskotlin.designsystem.components.IconButton
import dev.hermeskotlin.designsystem.components.SegmentedControl
import dev.hermeskotlin.designsystem.components.SheetHeader
import dev.hermeskotlin.designsystem.components.Toast
import dev.hermeskotlin.ui.DialogStatusBarAppearance
import dev.hermeskotlin.ui.clearOfWindowControls
import dev.hermeskotlin.ui.fullScreenDialogProperties
import dev.hermeskotlin.ui.resources.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.jetbrains.compose.resources.getString
import org.jetbrains.compose.resources.stringResource

internal enum class FilesTab { Images, OtherFiles }

private const val FILES_PER_PAGE = 24

@Composable
internal fun ChatFilesScreen(
    title: String,
    history: ChatFilesHistory,
    fallbackMessages: List<ChatMessage>,
    onDismiss: () -> Unit,
    loadThumbnail: suspend (String) -> ByteArray?,
    files: WidgetFiles,
) {
    var tab by rememberSaveable { mutableStateOf(FilesTab.Images) }
    var shownImages by rememberSaveable { mutableIntStateOf(FILES_PER_PAGE) }
    var shownFiles by rememberSaveable { mutableIntStateOf(FILES_PER_PAGE) }
    val images = tab == FilesTab.Images
    val requested = if (images) shownImages else shownFiles
    var snapshot by remember(history) { mutableStateOf<ChatFilesHistoryResult?>(null) }
    val historyLock = remember(history) { Mutex() }
    var loading by remember(history) { mutableStateOf(true) }
    var retry by remember { mutableIntStateOf(0) }
    // The pager owns its rows. A change here never updates the transcript or its viewport.
    LaunchedEffect(history, tab, requested, retry) {
        loading = true
        snapshot = withContext(Dispatchers.Default) {
            historyLock.withLock {
                history.loadThrough(requested, images) { local ->
                    withContext(Dispatchers.Main) { snapshot = local }
                }
            }
        }
        loading = false
    }
    val useFallback = snapshot?.failed == true
    val offlineMessages = if (useFallback) fallbackMessages else emptyList()
    val fallback by produceState<List<SharedChatMedia>>(emptyList(), offlineMessages) {
        value = withContext(Dispatchers.Default) { sharedChatMedia(offlineMessages) }
    }
    val matching = remember(snapshot, fallback, useFallback, tab) {
        val fromHistory = snapshot?.entries.orEmpty()
        val available = if (useFallback) (fromHistory + fallback).sortedByDescending { it.timestamp }
            .distinctBy { it.media.source } else fromHistory
        available.filter { it.media.isImage == images }
    }
    val streamed = remember(matching, requested) { matching.take(requested) }
    val hasBuffered = matching.size > streamed.size
    val hasMore = snapshot?.hasOlder != false || hasBuffered
    val retryOnly = snapshot?.failed == true && !hasBuffered

    val deviceFiles = rememberDeviceChatFiles()
    var opening by remember { mutableStateOf<Job?>(null) }
    var deviceRevision by remember { mutableIntStateOf(0) }
    val local by produceState<DeviceFilesResult?>(null, deviceFiles, deviceRevision) {
        value = try {
            DeviceFilesResult(deviceFiles())
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            DeviceFilesResult(null)
        }
    }
    val saved = remember(local, tab) { local?.files?.filter { it.isImage == images } }
    val imageState = remember(history) { ReplyImageGalleryState() }
    val thumbnails = remember(history) { ChatThumbnailCache() }
    val scope = rememberCoroutineScope()
    var viewing by remember(history) { mutableStateOf<ViewerImage?>(null) }
    var previewing by remember(history) { mutableStateOf<GatewayFile?>(null) }
    var notice by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(notice) {
        if (notice != null) {
            delay(2_500)
            notice = null
        }
    }
    val imageLabel = stringResource(Res.string.chat_shared_images)
    val filesLabel = stringResource(Res.string.chat_shared_other_files)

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
                    Modifier.fillMaxWidth().padding(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    IconButton(Lucide.ArrowLeft, contentDescription = stringResource(Res.string.common_back), onClick = onDismiss)
                    SheetHeader(stringResource(Res.string.chat_attach_files), title.takeIf { it.isNotBlank() })
                }
                SegmentedControl(
                    options = FilesTab.entries,
                    selected = tab,
                    onSelect = { tab = it },
                    optionLabel = { if (it == FilesTab.Images) imageLabel else filesLabel },
                    modifier = Modifier.padding(horizontal = 16.dp),
                )
                CompositionLocalProvider(LocalNotice provides {
                    notice = it
                    deviceRevision++
                }) {
                    key(tab) {
                        ChatFilesGrid(
                            tab = tab,
                            streamed = streamed,
                            saved = saved,
                            readingDevice = local == null,
                            loadingMore = loading,
                            hasMore = hasMore,
                            earlierFailed = snapshot?.failed == true,
                            retryOnly = retryOnly,
                            loadThumbnail = loadThumbnail,
                            thumbnails = thumbnails,
                            imageState = imageState,
                            downloadFile = files::downloadSharedFile,
                            onOpenImage = { viewing = it },
                            onOpenFile = { previewing = it },
                            onOpenDeviceFile = { file ->
                                if (opening?.isActive != true) opening = scope.launch {
                                    if (!file.open()) {
                                        notice = getString(Res.string.chat_file_open_failed, file.name)
                                        deviceRevision++
                                    }
                                }
                            },
                            onShowMore = {
                                if (!loading) {
                                    loading = true
                                    if (!retryOnly) {
                                        val nextCount = streamed.size + FILES_PER_PAGE
                                        if (tab == FilesTab.Images) shownImages = nextCount else shownFiles = nextCount
                                    }
                                    // At a sparse page boundary, Show more can ask for the same count.
                                    retry++
                                }
                            },
                        )
                    }
                }
            }
            notice?.let { Toast(it, Modifier.align(Alignment.BottomCenter).padding(16.dp), onDismiss = { notice = null }) }
        }
        fun closeViewer() {
            previewing = null
            viewing = null
            deviceRevision++
        }
        GatewayFileViewer(previewing, ::closeViewer, files.load, files::downloadSharedFile)
        viewing?.let { ImageViewer(it, ::closeViewer) }
    }
}

private class DeviceFilesResult(val files: List<DeviceChatFile>?)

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

/** The connection can drop before the download receives an HTTP response. */
internal suspend fun WidgetFiles.downloadSharedFile(file: GatewayFile): FileDownload = try {
    download(file)
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (_: Exception) {
    FileDownload.Failed(FileProblem.Unreachable)
}
