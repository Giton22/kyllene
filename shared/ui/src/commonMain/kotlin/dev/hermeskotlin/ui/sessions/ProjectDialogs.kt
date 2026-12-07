package dev.hermeskotlin.ui.sessions

import dev.hermeskotlin.ui.CopyableOnDesktop
import androidx.compose.ui.geometry.Rect

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.ui.platform.LocalInputModeManager
import dev.hermeskotlin.designsystem.components.verticalScrollWithBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import com.composables.icons.lucide.Folder
import com.composables.icons.lucide.FolderOpen
import com.composables.icons.lucide.FolderPlus
import com.composables.icons.lucide.FolderUp
import com.composables.icons.lucide.House
import com.composables.icons.lucide.Lucide
import com.composables.icons.lucide.Pencil
import com.composables.icons.lucide.Search
import com.composables.icons.lucide.Trash2
import com.composeunstyled.Text
import com.composeunstyled.theme.Theme
import dev.hermeskotlin.core.projects.FolderListing
import dev.hermeskotlin.core.projects.Project
import dev.hermeskotlin.designsystem.bodySmall
import dev.hermeskotlin.designsystem.colors
import dev.hermeskotlin.designsystem.components.ActionSheet
import dev.hermeskotlin.designsystem.components.Button
import dev.hermeskotlin.designsystem.components.ButtonSize
import dev.hermeskotlin.designsystem.components.ButtonVariant
import dev.hermeskotlin.designsystem.components.Dialog
import dev.hermeskotlin.designsystem.components.IconButton
import dev.hermeskotlin.designsystem.components.SheetAction
import dev.hermeskotlin.designsystem.components.SheetHeader
import dev.hermeskotlin.designsystem.components.Spinner
import dev.hermeskotlin.designsystem.components.TextField
import dev.hermeskotlin.designsystem.danger
import dev.hermeskotlin.designsystem.textSecondary
import dev.hermeskotlin.designsystem.typography
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.coroutines.cancellation.CancellationException
import dev.hermeskotlin.ui.resources.*
import org.jetbrains.compose.resources.stringResource

/** What a new project starts with: blank, or a folder the gateway grouped chats by, to keep as a project. */
internal data class ProjectDraft(val name: String = "", val folder: String = "")

/**
 * A project's actions: its folder's files, for any project that has one; one the user made can be renamed or
 * deleted; a folder the gateway only grouped chats by can be saved as a project, which keeps it (and its name)
 * even when its chats go.
 */
@Composable
internal fun ProjectActionsSheet(
    project: Project?,
    onDismiss: () -> Unit,
    onRename: (Project) -> Unit,
    onDelete: (Project) -> Unit,
    onSave: (Project) -> Unit,
    /** Looks at the project's folder on the gateway; null leaves the action out. */
    onOpenFiles: ((Project) -> Unit)? = null,
    /** Whether the gateway keeps projects, so an auto grouping can be saved; false hides that action. */
    canSave: Boolean = true,
    /** The options button it opened from, on the desktop; null opens it at the pointer. */
    anchor: Rect? = null,
) {
    var shown by remember { mutableStateOf(project) }
    if (project != null) shown = project
    val p = shown ?: return
    ActionSheet(visible = project != null, onDismiss = onDismiss, anchor = anchor) {
        SheetHeader(p.label, subtitle = p.path)
        val act = { action: (Project) -> Unit -> { onDismiss(); action(p) } }
        if (p.path != null && onOpenFiles != null) {
            SheetAction(stringResource(Res.string.sessions_files), Lucide.FolderOpen, act(onOpenFiles))
        }
        if (p.isUserMade) {
            SheetAction(stringResource(Res.string.sessions_rename), Lucide.Pencil, act(onRename))
            SheetAction(stringResource(Res.string.sessions_delete_project), Lucide.Trash2, act(onDelete), destructive = true)
        } else if (p.path != null && canSave) {
            SheetAction(stringResource(Res.string.sessions_save_as_project), Lucide.FolderPlus, act(onSave))
        }
    }
}

/**
 * Makes a project. [draft] opens it (null closes it); [busy] while the gateway is asked, and [error] is why the
 * last try didn't go through, so the form stays open to fix it. [listFolders] lists a folder's subfolders on the
 * gateway's machine, so the folder can be picked instead of typed; [makeFolder], when the gateway can, makes a new
 * one in the folder being looked through and answers why it couldn't, or null.
 */
@Composable
internal fun NewProjectDialog(
    draft: ProjectDraft?,
    busy: Boolean,
    error: Said?,
    onDismiss: () -> Unit,
    onCreate: (name: String, folder: String) -> Unit,
    listFolders: suspend (dir: String, prefix: String) -> FolderListing,
    makeFolder: (suspend (dir: String, name: String) -> Said?)? = null,
) {
    var shown by remember { mutableStateOf(draft) }
    if (draft != null) shown = draft
    val d = shown ?: return
    val name = rememberTextFieldState(d.name)
    val folder = rememberTextFieldState(d.folder)
    // The folder being looked through, while the picker shows instead of the form.
    var browsing by remember { mutableStateOf<String?>(null) }
    // On every open, not only a different draft: a blank one equals the last, whose text would stay.
    LaunchedEffect(draft != null, d) {
        if (draft == null) return@LaunchedEffect
        name.edit { replace(0, length, d.name) }
        folder.edit { replace(0, length, d.folder) }
        browsing = null
    }
    val nameText = name.text.toString().trim()
    val submit = { if (nameText.isNotEmpty() && !busy) onCreate(nameText, folder.text.toString().trim()) }
    val dir = browsing
    // One dialog for both, so going to the picker and back doesn't play the dialog's entrance again.
    Dialog(
        visible = draft != null,
        onDismissRequest = { if (dir != null) browsing = null else if (!busy) onDismiss() },
        title = stringResource(if (dir != null) Res.string.sessions_choose_folder else Res.string.sessions_new_project),
        message = if (dir != null) null else stringResource(Res.string.sessions_new_project_detail),
        actions = {
            if (dir != null) {
                Button(stringResource(Res.string.common_back), onClick = { browsing = null }, variant = ButtonVariant.Ghost, size = ButtonSize.Small)
                Button(
                    stringResource(Res.string.sessions_use_this_folder),
                    onClick = {
                        folder.edit { replace(0, length, FolderPath.picked(dir)) }
                        if (nameText.isEmpty()) FolderPath.name(dir)?.let { n -> name.edit { replace(0, length, n) } }
                        browsing = null
                    },
                    size = ButtonSize.Small,
                )
            } else {
                Button(stringResource(Res.string.common_cancel), onClick = onDismiss, variant = ButtonVariant.Ghost, size = ButtonSize.Small, enabled = !busy)
                Button(stringResource(Res.string.sessions_create), onClick = submit, size = ButtonSize.Small, enabled = nameText.isNotEmpty(), loading = busy)
            }
        },
    ) {
        if (dir != null) {
            FolderPicker(dir, onOpen = { browsing = it }, listFolders = listFolders, makeFolder = makeFolder)
            return@Dialog
        }
        TextField(state = name, label = stringResource(Res.string.sessions_project_name), placeholder = "Kyllene", enabled = !busy, autofocus = true)
        TextField(
            state = folder,
            label = stringResource(Res.string.sessions_project_folder),
            placeholder = "/home/you/projects/herald",
            supportingText = stringResource(Res.string.sessions_project_folder_hint),
            enabled = !busy,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
            onKeyboardAction = { submit() },
        )
        Button(
            stringResource(Res.string.sessions_browse_folders),
            onClick = { browsing = FolderPath.dirOf(folder.text.toString()) },
            variant = ButtonVariant.Outline,
            size = ButtonSize.Small,
            enabled = !busy,
            leadingIcon = Lucide.FolderOpen,
        )
        error?.let { Text(it.text(), style = Theme[typography][bodySmall], color = Theme[colors][danger]) }
    }
}

/**
 * The subfolders of [dir] on the gateway's machine: tap one to go in, Up and Home to move about, and a filter
 * that narrows by name (the gateway lists only a page of entries per folder). Dot-folders show only when the
 * filter starts with a dot. New folder, with [makeFolder], makes one here and goes into it.
 */
@Composable
private fun FolderPicker(
    dir: String,
    onOpen: (String) -> Unit,
    listFolders: suspend (dir: String, prefix: String) -> FolderListing,
    makeFolder: (suspend (dir: String, name: String) -> Said?)?,
) {
    val filter = rememberTextFieldState()
    val newName = rememberTextFieldState()
    var naming by remember(dir) { mutableStateOf(false) }
    var making by remember(dir) { mutableStateOf(false) }
    // Which Create is the field's own; closing the field moves it on, so a Create still waiting is dropped.
    var makeTry by remember(dir) { mutableIntStateOf(0) }
    var relist by remember(dir) { mutableIntStateOf(0) }
    var makeError by remember(dir) { mutableStateOf<Said?>(null) }
    val scope = rememberCoroutineScope()
    val current by rememberUpdatedState(dir)
    // The gateway makes folders by absolute path only; a relative one is the cwd's when listed.
    val canMake = makeFolder != null && FolderPath.isAbsolute(dir)
    LaunchedEffect(dir) {
        filter.edit { replace(0, length, "") }
        newName.edit { replace(0, length, "") }
    }
    val prefix = filter.text.toString()
    var listing by remember(dir) { mutableStateOf<FolderListing?>(null) }
    var failed by remember(dir) { mutableStateOf<Said?>(null) }
    LaunchedEffect(dir, prefix, relist) {
        if (prefix.isNotEmpty()) delay(250)
        try {
            listing = listFolders(dir, prefix)
            failed = null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            failed = saidOr(e.message, said(Res.string.sessions_folder_list_failed))
        }
    }
    val secondary = Theme[colors][textSecondary]
    Text(dir, style = Theme[typography][bodySmall], color = secondary)
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        val up = FolderPath.parent(dir)
        IconButton(Lucide.FolderUp, contentDescription = stringResource(Res.string.sessions_folder_up), onClick = { up?.let(onOpen) }, enabled = up != null)
        IconButton(
            Lucide.House,
            contentDescription = stringResource(Res.string.sessions_folder_home),
            onClick = { onOpen(FolderPath.HOME) },
            enabled = dir != FolderPath.HOME,
        )
        if (canMake) {
            IconButton(Lucide.FolderPlus, contentDescription = stringResource(Res.string.sessions_folder_new), onClick = {
                naming = !naming
                makeError = null
                if (!naming) {
                    // Closed: reopened, it starts empty, and a Create still waiting doesn't open its folder.
                    newName.edit { replace(0, length, "") }
                    makeTry++
                    making = false
                }
            })
        }
        TextField(state = filter, modifier = Modifier.weight(1f), placeholder = stringResource(Res.string.sessions_folder_filter), leadingIcon = Lucide.Search)
    }
    if (naming && canMake && makeFolder != null) {
        val name = newName.text.toString().trim()
        val valid = FolderPath.isName(name)
        val make: () -> Unit = {
            if (valid && !making) {
                // Set before the launch, so Done and Create in the same frame make it once.
                making = true
                val asked = dir
                val thisTry = ++makeTry
                scope.launch {
                    val error = makeFolder(asked, name)
                    if (thisTry != makeTry) {
                        // The field was closed while the gateway was asked, but it may have made the folder.
                        if (error == null && current == asked) relist++
                        return@launch
                    }
                    makeError = error
                    making = false
                    // Not if Up, Home or a folder moved the picker on while the gateway was asked.
                    if (error == null && current == asked) onOpen(FolderPath.child(asked, name))
                }
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TextField(
                state = newName,
                modifier = Modifier.weight(1f),
                placeholder = stringResource(Res.string.sessions_folder_new_name),
                enabled = !making,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                onKeyboardAction = { make() },
            )
            Button(stringResource(Res.string.sessions_create), onClick = make, size = ButtonSize.Small, enabled = valid, loading = making)
        }
        makeError?.let { Text(it.text(), style = Theme[typography][bodySmall], color = Theme[colors][danger]) }
    }
    Column(Modifier.fillMaxWidth().heightIn(max = 280.dp).verticalScrollWithBar()) {
        // Narrowed here too, so the last answer matches the filter while the gateway is asked again.
        val folders = listing?.folders.orEmpty()
            .filter { it.startsWith(prefix, ignoreCase = true) && (!it.startsWith(".") || prefix.startsWith(".")) }
        when {
            failed != null -> {
                val reason = failed?.text().orEmpty()
                CopyableOnDesktop { Text(reason, style = Theme[typography][bodySmall], color = Theme[colors][danger]) }
            }
            listing == null -> Spinner(Modifier.padding(12.dp).size(20.dp))
            folders.isEmpty() -> Text(stringResource(Res.string.sessions_folder_empty), style = Theme[typography][bodySmall], color = secondary)
            else -> folders.forEach { SheetAction(it, Lucide.Folder, onClick = { onOpen(FolderPath.child(dir, it)) }) }
        }
        if (failed == null && listing?.more == true) {
            Text(
                stringResource(Res.string.sessions_folder_more),
                style = Theme[typography][bodySmall],
                color = secondary,
                modifier = Modifier.padding(top = 8.dp),
            )
        }
    }
}

/** Folder paths as the gateway's `complete.path` takes them: `~/` or absolute, `/`-separated, ending in `/`. */
internal object FolderPath {
    const val HOME = "~/"

    /** The folder to start browsing at for what the field holds: home when it's blank. */
    fun dirOf(text: String): String {
        val path = text.trim().replace('\\', '/')
        return when {
            path.isEmpty() -> HOME
            path.endsWith("/") -> path
            else -> "$path/"
        }
    }

    fun child(dir: String, name: String): String = "$dir$name/"

    /** Whether [name] can be a folder's own name: not blank, no separator, not `.` or `..`. */
    fun isName(name: String): Boolean = name.isNotBlank() && '/' !in name && '\\' !in name && name != "." && name != ".."

    /** Whether [dir] starts at a root or home (`/`, `C:/`, `~/`) rather than wherever the gateway runs. */
    fun isAbsolute(dir: String): Boolean = dir.startsWith("/") || dir.startsWith(HOME) || ROOT.matches(dir.take(3))

    /** The folder above [dir], or null at a root (`/`, `C:/`). Above home is `/`. */
    fun parent(dir: String): String? {
        if (dir == HOME) return "/"
        val path = dir.removeSuffix("/")
        val cut = path.lastIndexOf('/')
        return if (cut < 0) null else path.substring(0, cut + 1)
    }

    /** What the folder field gets for [dir]: no trailing `/`, except on a root. */
    fun picked(dir: String): String = if (dir == "/" || ROOT.matches(dir)) dir else dir.removeSuffix("/")

    /** [dir]'s own name, to name a project after; null for home or a root. */
    fun name(dir: String): String? =
        picked(dir).substringAfterLast('/').takeUnless { it.isEmpty() || it == "~" || it.endsWith(":") }

    /** A Windows drive's root, like `C:/`. */
    private val ROOT = Regex("[A-Za-z]:/")
}

@Composable
internal fun RenameProjectDialog(project: Project?, onDismiss: () -> Unit, onRename: (Project, String) -> Unit) {
    var shown by remember { mutableStateOf(project) }
    if (project != null) shown = project
    val p = shown ?: return
    val name = rememberTextFieldState(p.label)
    // On every open, so a cancelled edit doesn't come back.
    val inputMode = LocalInputModeManager.current
    LaunchedEffect(project != null, p.id) { if (project != null) name.resetTo(p.label, inputMode) }
    val nameText = name.text.toString().trim()
    val submit = {
        if (nameText.isNotEmpty()) {
            onDismiss()
            if (nameText != p.label) onRename(p, nameText)
        }
    }
    Dialog(
        visible = project != null,
        onDismissRequest = onDismiss,
        title = stringResource(Res.string.sessions_rename_project),
        actions = {
            Button(stringResource(Res.string.common_cancel), onClick = onDismiss, variant = ButtonVariant.Ghost, size = ButtonSize.Small)
            Button(stringResource(Res.string.sessions_save), onClick = submit, size = ButtonSize.Small, enabled = nameText.isNotEmpty())
        },
    ) {
        TextField(
            state = name,
            placeholder = p.label,
            autofocus = true,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
            onKeyboardAction = { submit() },
        )
    }
}

@Composable
internal fun DeleteProjectDialog(project: Project?, onDismiss: () -> Unit, onDelete: (Project) -> Unit) {
    var shown by remember { mutableStateOf(project) }
    if (project != null) shown = project
    val p = shown ?: return
    Dialog(
        visible = project != null,
        onDismissRequest = onDismiss,
        title = stringResource(Res.string.sessions_delete_project_title),
        message = stringResource(Res.string.sessions_delete_project_detail, p.label),
        actions = {
            Button(stringResource(Res.string.common_cancel), onClick = onDismiss, variant = ButtonVariant.Ghost, size = ButtonSize.Small)
            Button(stringResource(Res.string.sessions_delete), onClick = { onDismiss(); onDelete(p) }, variant = ButtonVariant.Danger, size = ButtonSize.Small)
        },
    )
}
