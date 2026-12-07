package dev.hermeskotlin.ui.sessions

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.composables.icons.lucide.FolderInput
import com.composables.icons.lucide.Lucide
import com.composeunstyled.Text
import com.composeunstyled.theme.Theme
import dev.hermeskotlin.core.projects.Project
import dev.hermeskotlin.core.projects.moveTargetsFor
import dev.hermeskotlin.core.sessions.SessionSummary
import dev.hermeskotlin.designsystem.LocalDesktopLayout
import dev.hermeskotlin.designsystem.body
import dev.hermeskotlin.designsystem.colors
import dev.hermeskotlin.designsystem.components.ActionSheet
import dev.hermeskotlin.designsystem.components.SheetAction
import dev.hermeskotlin.designsystem.components.SheetHeader
import dev.hermeskotlin.designsystem.components.verticalScrollWithBar
import dev.hermeskotlin.designsystem.textSecondary
import dev.hermeskotlin.designsystem.typography
import dev.hermeskotlin.ui.resources.*
import org.jetbrains.compose.resources.stringResource

/**
 * Where a chat can be moved to: the projects with a folder, other than the one it is in. Picking one re-homes the chat
 * on the gateway (`session.mutate` `workspace` on a session authority, `session.workspace.move` on legacy gateways),
 * which is what changes its project; nothing about the transcript moves.
 */
@Composable
internal fun MoveToProjectSheet(
    session: SessionSummary?,
    projects: List<Project>,
    onMove: (SessionSummary, Project) -> Unit,
    onDismiss: () -> Unit,
) {
    // Keep the last target while the sheet animates out.
    var shown by remember { mutableStateOf(session) }
    if (session != null) shown = session
    val desktop = LocalDesktopLayout.current
    ActionSheet(visible = session != null, onDismiss = onDismiss) {
        val chat = shown ?: return@ActionSheet
        SheetHeader(stringResource(Res.string.sessions_move_to_project), chat.displayTitle)
        val targets = projects.moveTargetsFor(chat)
        val pick: (Project) -> () -> Unit = { project ->
            {
                if (session != null) {
                    onDismiss()
                    onMove(chat, project)
                }
            }
        }
        if (targets.isEmpty()) {
            Text(
                stringResource(Res.string.sessions_move_no_targets),
                style = Theme[typography][body],
                color = Theme[colors][textSecondary],
                modifier = Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 10.dp),
            )
        } else if (desktop) {
            // Desktop's MenuPanel already caps its height and scrolls; nesting a second scroll container duplicates bars.
            targets.forEach { project ->
                SheetAction(project.label, Lucide.FolderInput, onClick = pick(project))
            }
        } else {
            Column(Modifier.fillMaxWidth().weight(1f, fill = false).verticalScrollWithBar()) {
                targets.forEach { project ->
                    SheetAction(project.label, Lucide.FolderInput, onClick = pick(project))
                }
            }
        }
    }
}
