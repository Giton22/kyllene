package dev.hermeskotlin.ui.chat

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.window.Dialog
import dev.hermeskotlin.core.media.FileText
import dev.hermeskotlin.core.media.GatewayFile
import dev.hermeskotlin.core.media.GatewayFileKind
import dev.hermeskotlin.ui.fullScreenDialogProperties
import dev.hermeskotlin.ui.resources.*
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.stringResource

/** A delivered file's bytes, and the name to show them under. */
internal class ChatPreview(val name: String, val bytes: ByteArray)

/**
 * A delivered file in the viewer its kind is shown in, with Open in another app in place of Save: the bytes
 * came from the reply, so nothing here reaches the gateway and a link inside the file stays inert. A kind
 * the app cannot draw (an archive, an installer) skips the preview for the phone's chooser.
 */
@Composable
internal fun ChatFilePreview(preview: ChatPreview, onDismiss: () -> Unit) {
    val actions = rememberMediaActions()
    val notify = LocalNotice.current
    val scope = rememberCoroutineScope()
    val kind = GatewayFileKind.of(preview.name)
    // A cache write, so it happens off the click.
    val openElsewhere = {
        scope.launch {
            actions.open(preview.bytes, preview.name)?.let {
                onDismiss()
                notify(it)
            }
        }
        Unit
    }

    when {
        kind == GatewayFileKind.Image -> ImageViewer(ViewerImage(preview.name, bytes = preview.bytes), onDismiss)

        !kind.previewable -> LaunchedEffect(preview) {
            // Awaited here, not through [openElsewhere]: dismissing this preview cancels its scope.
            actions.open(preview.bytes, preview.name)?.let(notify)
            onDismiss()
        }

        else -> {
            // A PDF's pages come from its whole bytes, so it must load rather than be handed a text preset.
            val text = if (kind == GatewayFileKind.Pdf) null else remember(preview) { preview.text() }
            Dialog(onDismissRequest = onDismiss, properties = fullScreenDialogProperties()) {
                FileViewerPage(
                    file = GatewayFile(preview.name),
                    onDismiss = onDismiss,
                    // Not reached: a text page is handed its preset, and a PDF's pages come from download.
                    load = { FileLoad.Loading },
                    download = { FileDownload.Ready(preview.bytes) },
                    preset = text?.let { FileLoad.Ready(it) },
                    subtitle = stringResource(Res.string.chat_file_preview_subtitle),
                    onOpenExternal = openElsewhere,
                )
            }
        }
    }
}

/** The bytes as the text the viewer draws; an unknown extension is tried as text, and a NUL makes it binary. */
internal fun ChatPreview.text(): FileText {
    var end = minOf(bytes.size, 512 * 1024)
    // If the next byte continues a UTF-8 character, omit that incomplete character.
    while (end in 1 until bytes.size && bytes[end].toInt() and 0xc0 == 0x80) end--
    val binary = (0 until end).any { bytes[it] == 0.toByte() }
    return FileText(
        text = if (binary) "" else bytes.decodeToString(endIndex = end),
        byteSize = bytes.size.toLong(),
        truncated = end < bytes.size,
        binary = binary,
    )
}
