package dev.hermeskotlin.ui.sessions

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.composeunstyled.Text
import com.composeunstyled.UnstyledIcon
import com.composeunstyled.theme.Theme
import com.composables.icons.lucide.ChevronRight
import com.composables.icons.lucide.CloudOff
import com.composables.icons.lucide.File
import com.composables.icons.lucide.Folder
import com.composables.icons.lucide.Lucide
import com.composables.icons.lucide.RefreshCw
import dev.hermeskotlin.core.gateway.SavedGateway
import dev.hermeskotlin.core.media.GatewayFile
import dev.hermeskotlin.core.media.MediaApi
import dev.hermeskotlin.core.projects.PathEntry
import dev.hermeskotlin.core.projects.Project
import dev.hermeskotlin.designsystem.accentText
import dev.hermeskotlin.designsystem.bodySmall
import dev.hermeskotlin.designsystem.colors
import dev.hermeskotlin.designsystem.components.Button
import dev.hermeskotlin.designsystem.components.ButtonVariant
import dev.hermeskotlin.designsystem.components.handCursor
import dev.hermeskotlin.designsystem.text as textColor
import dev.hermeskotlin.designsystem.textSecondary
import dev.hermeskotlin.designsystem.textTertiary
import dev.hermeskotlin.designsystem.typography
import dev.hermeskotlin.ui.PageRowHeight
import dev.hermeskotlin.ui.resources.*
import dev.hermeskotlin.ui.chat.GatewayFileViewer
import dev.hermeskotlin.ui.chat.fileDownload
import dev.hermeskotlin.ui.chat.fileLoad
import dev.hermeskotlin.ui.components.EmptyState
import dev.hermeskotlin.ui.components.ListSkeleton
import org.jetbrains.compose.resources.stringResource
import org.koin.compose.koinInject
import org.koin.compose.viewmodel.koinViewModel

/**
 * The files under a project's folder on the gateway, as a browser: open it at the project's root, step into a
 * folder, go back up one, and open a file in the viewer. Only what the gateway will list is shown; a file is
 * read through the project's profile, so another profile's file at the same path is not this one.
 */
@Composable
internal fun ProjectFilesPage(
    gateway: SavedGateway,
    profile: String?,
    project: Project,
    onBack: () -> Unit,
    viewModel: ProjectFilesViewModel = koinViewModel(),
) {
    LaunchedEffect(gateway, profile, project.id) { viewModel.bind(gateway, profile, project) }
    val state by viewModel.state.collectAsStateWithLifecycle()
    var viewing by remember { mutableStateOf<GatewayFile?>(null) }
    val media = koinInject<MediaApi>()

    Column(Modifier.fillMaxSize()) {
        SubpageHeader(
            project.label,
            onBack = { if (!viewModel.up()) onBack() },
            subtitle = state.relativePath.ifEmpty { state.root ?: project.path.orEmpty() }.ifEmpty { null },
        )
        Box(Modifier.weight(1f).fillMaxWidth()) {
            val contents = state.contents
            when {
                state.error != null && contents == null -> EmptyState(
                    Lucide.CloudOff,
                    stringResource(Res.string.sessions_files_failed),
                    state.error.orEmpty(),
                    error = true,
                ) {
                    Button(stringResource(Res.string.app_try_again), onClick = viewModel::retry, variant = ButtonVariant.Secondary, leadingIcon = Lucide.RefreshCw)
                }
                contents == null -> ListSkeleton()
                contents.entries.isEmpty() -> EmptyState(
                    Lucide.Folder,
                    stringResource(Res.string.sessions_files_empty),
                    stringResource(Res.string.sessions_files_empty_detail),
                )
                else -> LazyColumn(Modifier.fillMaxSize()) {
                    items(contents.entries, key = { (if (it.dir) "d:" else "f:") + it.name }) { entry ->
                        EntryRow(entry, onClick = {
                            if (entry.dir) {
                                viewModel.enter(entry.name)
                            } else {
                                val dir = state.dir.trimEnd('/')
                                viewing = GatewayFile((if (dir.isEmpty()) "" else "$dir/") + entry.name)
                            }
                        })
                    }
                    if (contents.more) {
                        item(key = "more") {
                            Text(
                                stringResource(Res.string.sessions_files_more),
                                style = Theme[typography][bodySmall].copy(fontSize = 12.5.sp),
                                color = Theme[colors][textTertiary],
                                modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp),
                            )
                        }
                    }
                }
            }
        }
    }

    val open = viewing
    if (open != null) {
        GatewayFileViewer(
            open,
            onDismiss = { viewing = null },
            load = { media.fileLoad(gateway.gatewayUrl, it, profile) },
            download = { media.fileDownload(gateway.gatewayUrl, it, profile) },
        )
    }
}

@Composable
private fun EntryRow(entry: PathEntry, onClick: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = PageRowHeight)
            .handCursor()
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        UnstyledIcon(
            if (entry.dir) Lucide.Folder else Lucide.File,
            contentDescription = null,
            tint = if (entry.dir) Theme[colors][accentText] else Theme[colors][textTertiary],
            modifier = Modifier.size(18.dp),
        )
        Text(
            entry.name,
            style = Theme[typography][bodySmall].copy(fontSize = 14.5.sp),
            color = Theme[colors][textColor],
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        if (entry.dir) {
            UnstyledIcon(Lucide.ChevronRight, contentDescription = null, tint = Theme[colors][textSecondary], modifier = Modifier.size(16.dp))
        }
    }
}
