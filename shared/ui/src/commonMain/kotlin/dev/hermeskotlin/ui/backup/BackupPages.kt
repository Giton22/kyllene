package dev.hermeskotlin.ui.backup

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.coerceIn
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.composables.icons.lucide.Lucide
import com.composables.icons.lucide.Trash2
import com.composeunstyled.Text
import com.composeunstyled.theme.Theme
import dev.hermeskotlin.core.backup.BACKUP_MIN_PASSPHRASE
import dev.hermeskotlin.core.backup.BackupError
import dev.hermeskotlin.core.backup.BackupHeader
import dev.hermeskotlin.core.backup.GatewayBackupEntry
import dev.hermeskotlin.core.backup.GatewaysSection
import dev.hermeskotlin.core.backup.SettingsSection
import dev.hermeskotlin.core.backup.SkipReason
import dev.hermeskotlin.core.backup.SkippedItem
import dev.hermeskotlin.core.backup.TurnBackOn
import dev.hermeskotlin.core.backup.WallpaperSection
import dev.hermeskotlin.designsystem.background
import dev.hermeskotlin.designsystem.body
import dev.hermeskotlin.designsystem.bodySmall
import dev.hermeskotlin.designsystem.code
import dev.hermeskotlin.designsystem.colors
import dev.hermeskotlin.designsystem.components.Button
import dev.hermeskotlin.designsystem.components.ButtonSize
import dev.hermeskotlin.designsystem.components.ButtonVariant
import dev.hermeskotlin.designsystem.components.Dialog
import dev.hermeskotlin.designsystem.components.DropdownMenu
import dev.hermeskotlin.designsystem.components.MenuAction
import dev.hermeskotlin.designsystem.components.SectionLabel
import dev.hermeskotlin.designsystem.components.Spinner
import dev.hermeskotlin.designsystem.components.Surface
import dev.hermeskotlin.designsystem.components.TextField
import dev.hermeskotlin.designsystem.components.halo
import dev.hermeskotlin.designsystem.components.handCursor
import dev.hermeskotlin.designsystem.components.verticalScrollWithBar
import dev.hermeskotlin.designsystem.danger
import dev.hermeskotlin.designsystem.rememberHoverIndication
import dev.hermeskotlin.designsystem.text
import dev.hermeskotlin.designsystem.textSecondary
import dev.hermeskotlin.designsystem.textTertiary
import dev.hermeskotlin.designsystem.typography
import dev.hermeskotlin.designsystem.warning
import dev.hermeskotlin.ui.CopyableOnDesktop
import dev.hermeskotlin.ui.PlatformBackHandler
import dev.hermeskotlin.ui.chat.formatBytes
import dev.hermeskotlin.ui.components.uses24HourClock
import dev.hermeskotlin.ui.isDesktop
import dev.hermeskotlin.ui.resources.*
import dev.hermeskotlin.ui.sessions.RowContextMenu
import dev.hermeskotlin.ui.sessions.RowMenuItem
import dev.hermeskotlin.ui.sessions.SubpageHeader
import dev.hermeskotlin.ui.sessions.onSecondaryPress
import dev.hermeskotlin.ui.settings.Divider
import dev.hermeskotlin.ui.settings.InfoRow
import dev.hermeskotlin.ui.settings.SwitchRow
import org.jetbrains.compose.resources.pluralStringResource
import org.jetbrains.compose.resources.stringResource

/**
 * The backup pages over the screen that opened them: the export form, the restore preview and summary, and the
 * gateway's backups. A dialog on the desktop, a full page on the phone. Draws nothing while none is open.
 */
@Composable
fun BackupPages(
    viewModel: BackupViewModel,
    /** What the gateway in use is called; null where there's none (the connect page). */
    gatewayName: String? = null,
    /** Notifications anywhere can be set up on this device. */
    pushAvailable: Boolean = !isDesktop,
    /**
     * Sets up something the restore left off, over the summary, which stays open under it: a switch turns on in
     * place, and a page or a question the caller opens is drawn over it. Null where Settings can't be opened yet.
     */
    onTurnBackOn: ((TurnBackOn) -> Unit)? = null,
    /** What of that is on by now (see [turnedBackOn]), which the summary shows as done. */
    turnedOn: Set<TurnBackOn> = emptySet(),
    /** The summary of a restore that wasn't undone was closed. */
    onRestored: () -> Unit = {},
) {
    val step by viewModel.step.collectAsStateWithLifecycle()
    val canUndo by viewModel.canUndo.collectAsStateWithLifecycle()
    val saveName by viewModel.saveName.collectAsStateWithLifecycle()
    val save = rememberBackupFileSaver(viewModel::pendingBytes, viewModel::saveEnded)
    // Once per backup: a rotation while the Save dialog is open doesn't open a second one.
    LaunchedEffect(saveName) { saveName?.let { name -> if (viewModel.beginSave()) save(name) } }
    val notifications = rememberNotificationAccess()
    // Notifications were restored on and Android hasn't been asked to allow them: asked once, as the restore ends.
    LaunchedEffect(step) { if (viewModel.claimNotificationAsk() && !notifications.allowed) notifications.ask() }
    val restored by rememberUpdatedState(onRestored)
    val close = {
        val applied = (step as? BackupStep.Summary)?.undone == false
        viewModel.close()
        if (applied) restored()
    }
    BackupPageView(
        step = step,
        fields = remember(viewModel) { BackupFields(viewModel.passphrase, viewModel.confirm, viewModel.opening) },
        actions = BackupPageActions(
                onBack = { if (step is BackupStep.Summary) close() else viewModel.back() },
                onClose = close,
                onToggleExport = viewModel::toggleExportSection,
                onEncrypt = viewModel::setEncrypt,
                onExport = viewModel::export,
                onSubmitPassphrase = viewModel::submitPassphrase,
                onToggleRestore = viewModel::toggleRestoreSection,
                onRestore = viewModel::restore,
                onUndo = viewModel::undo,
                onOpenEntry = viewModel::openEntry,
                onDelete = viewModel::delete,
                onReload = viewModel::reloadGatewayList,
                onTurnBackOn = onTurnBackOn,
                onNotificationSettings = notifications.openSettings,
        ),
        gatewayName = gatewayName,
        pushAvailable = pushAvailable,
        canUndo = canUndo,
        notificationsAllowed = notifications.allowed,
        turnedOn = turnedOn,
    )
}

/** The text fields the pages type into, which outlive a rotation in the view model. */
internal class BackupFields(
    val passphrase: TextFieldState = TextFieldState(),
    val confirm: TextFieldState = TextFieldState(),
    val opening: TextFieldState = TextFieldState(),
)

/** What the pages' buttons do. */
internal class BackupPageActions(
    val onBack: () -> Unit = {},
    val onClose: () -> Unit = {},
    val onToggleExport: (String) -> Unit = {},
    val onEncrypt: (Boolean) -> Unit = {},
    val onExport: () -> Unit = {},
    val onSubmitPassphrase: () -> Unit = {},
    val onToggleRestore: (String) -> Unit = {},
    val onRestore: () -> Unit = {},
    val onUndo: () -> Unit = {},
    val onOpenEntry: (GatewayBackupEntry) -> Unit = {},
    val onDelete: (GatewayBackupEntry) -> Unit = {},
    val onReload: () -> Unit = {},
    val onTurnBackOn: ((TurnBackOn) -> Unit)? = null,
    val onNotificationSettings: () -> Unit = {},
)

/** The page for [step], stateless so previews can draw it. */
@Composable
internal fun BackupPageView(
    step: BackupStep,
    fields: BackupFields,
    actions: BackupPageActions,
    gatewayName: String? = null,
    pushAvailable: Boolean = !isDesktop,
    canUndo: Boolean = false,
    notificationsAllowed: Boolean = true,
    turnedOn: Set<TurnBackOn> = emptySet(),
) {
    when (step) {
        BackupStep.Closed -> Unit
        is BackupStep.Export -> ExportPage(step, fields, actions, gatewayName)
        is BackupStep.Exported -> BackupPage(
            title = exportTitle(step.target),
            onBack = actions.onClose,
            actions = { Button(stringResource(Res.string.app_done), onClick = actions.onClose, size = ButtonSize.Small) },
        ) {
            Note(
                if (step.target == BackupTarget.Gateway && gatewayName != null) stringResource(Res.string.backup_saved_gateway, gatewayName)
                else stringResource(Res.string.backup_saved),
            )
        }
        BackupStep.Opening -> BackupPage(
            title = stringResource(Res.string.backup_restore_title),
            onBack = actions.onBack,
            actions = { Button(stringResource(Res.string.common_cancel), onClick = actions.onBack, variant = ButtonVariant.Ghost, size = ButtonSize.Small) },
        ) { Waiting(stringResource(Res.string.backup_reading)) }
        is BackupStep.Failed -> BackupPage(
            title = stringResource(Res.string.backup_restore_title),
            onBack = actions.onBack,
            actions = { Button(stringResource(Res.string.chat_close), onClick = actions.onBack, size = ButtonSize.Small) },
        ) { Problem(backupFailureText(step.failure)) }
        is BackupStep.Passphrase -> PassphrasePage(step, fields.opening, actions)
        is BackupStep.Preview -> PreviewPage(step, actions)
        is BackupStep.Summary -> SummaryPage(step, actions, pushAvailable, canUndo, notificationsAllowed, turnedOn)
        is BackupStep.Gateway -> GatewayPage(step, actions)
    }
}

@Composable
private fun exportTitle(target: BackupTarget): String =
    stringResource(if (target == BackupTarget.Gateway) Res.string.backup_to_gateway else Res.string.backup_export_title)

@Composable
private fun ExportPage(form: BackupStep.Export, fields: BackupFields, actions: BackupPageActions, gatewayName: String?) {
    val typed = fields.passphrase.text.toString()
    val repeated = fields.confirm.text.toString()
    val problem = exportProblem(form.include, form.encrypt, typed, repeated)
    val toGateway = form.target == BackupTarget.Gateway
    BackupPage(
        title = exportTitle(form.target),
        onBack = actions.onClose,
        actions = {
            Button(stringResource(Res.string.common_cancel), onClick = actions.onClose, variant = ButtonVariant.Ghost, size = ButtonSize.Small)
            Button(
                stringResource(if (toGateway) Res.string.backup_back_up else Res.string.backup_save),
                onClick = actions.onExport,
                size = ButtonSize.Small,
                enabled = problem == null,
                loading = form.busy,
            )
        },
    ) {
        Note(
            if (toGateway && gatewayName != null) stringResource(Res.string.backup_to_gateway_what, gatewayName)
            else stringResource(Res.string.backup_export_what),
        )
        Surface(Modifier.fillMaxWidth()) {
            Column {
                form.sections.forEachIndexed { index, id ->
                    if (index > 0) Divider()
                    SwitchRow(
                        title = sectionName(id),
                        detail = sectionDetail(id),
                        checked = id in form.include,
                        onCheckedChange = { actions.onToggleExport(id) },
                        enabled = !form.busy,
                    )
                }
            }
        }
        if (problem == ExportProblem.NothingChosen) Problem(stringResource(Res.string.backup_nothing_chosen))
        Surface(Modifier.fillMaxWidth()) {
            SwitchRow(
                title = stringResource(Res.string.backup_encrypt),
                detail = null,
                checked = form.encrypt,
                onCheckedChange = actions.onEncrypt,
                enabled = !form.busy,
            )
        }
        if (form.encrypt) {
            Note(stringResource(Res.string.backup_encrypt_on_detail))
            TextField(
                state = fields.passphrase,
                label = stringResource(Res.string.backup_passphrase),
                password = true,
                enabled = !form.busy,
                supportingText = stringResource(Res.string.backup_passphrase_min, BACKUP_MIN_PASSPHRASE),
                // Said once something is typed: an empty field isn't a mistake yet.
                error = stringResource(Res.string.backup_passphrase_min, BACKUP_MIN_PASSPHRASE)
                    .takeIf { typed.isNotEmpty() && typed.length < BACKUP_MIN_PASSPHRASE },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Next),
            )
            TextField(
                state = fields.confirm,
                label = stringResource(Res.string.backup_passphrase_repeat),
                password = true,
                enabled = !form.busy,
                error = stringResource(Res.string.backup_passphrase_mismatch).takeIf { repeated.isNotEmpty() && repeated != typed },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done),
                onKeyboardAction = { closeKeyboard -> if (isDesktop) actions.onExport() else closeKeyboard() },
            )
        } else {
            // On a gateway the agent's own tools reach the folder, so a plain backup there is said to be readable.
            val plain = stringResource(Res.string.backup_encrypt_off_detail)
            Note(if (toGateway) plain + " " + stringResource(Res.string.backup_encrypt_off_gateway) else plain, Theme[colors][warning])
        }
        form.failure?.let { Problem(backupFailureText(it)) }
    }
}

@Composable
private fun PassphrasePage(step: BackupStep.Passphrase, field: TextFieldState, actions: BackupPageActions) {
    BackupPage(
        title = stringResource(Res.string.backup_restore_title),
        onBack = actions.onBack,
        actions = {
            Button(stringResource(Res.string.common_cancel), onClick = actions.onBack, variant = ButtonVariant.Ghost, size = ButtonSize.Small)
            Button(
                stringResource(Res.string.sessions_open),
                onClick = actions.onSubmitPassphrase,
                size = ButtonSize.Small,
                enabled = field.text.isNotEmpty(),
                loading = step.busy,
            )
        },
    ) {
        HeaderFacts(step.header)
        Note(stringResource(Res.string.backup_encrypted_ask))
        TextField(
            state = field,
            label = stringResource(Res.string.backup_passphrase),
            password = true,
            enabled = !step.busy,
            autofocus = true,
            error = stringResource(Res.string.backup_wrong_passphrase).takeIf { step.wrong },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Go),
            onKeyboardAction = { actions.onSubmitPassphrase() },
        )
    }
}

@Composable
private fun PreviewPage(step: BackupStep.Preview, actions: BackupPageActions) {
    val preview = step.preview
    BackupPage(
        title = stringResource(Res.string.backup_restore_title),
        onBack = actions.onBack,
        actions = {
            Button(stringResource(Res.string.common_cancel), onClick = actions.onBack, variant = ButtonVariant.Ghost, size = ButtonSize.Small)
            Button(
                stringResource(Res.string.backup_restore),
                onClick = actions.onRestore,
                size = ButtonSize.Small,
                enabled = step.chosen.isNotEmpty(),
                loading = step.busy,
            )
        },
    ) {
        HeaderFacts(preview.header)
        Note(stringResource(Res.string.backup_restore_what))
        Surface(Modifier.fillMaxWidth()) {
            Column {
                previewLines(preview).forEachIndexed { index, line ->
                    if (index > 0) Divider()
                    SwitchRow(
                        title = sectionName(line.section),
                        detail = previewDetail(line),
                        checked = line.readable && line.section in step.chosen,
                        onCheckedChange = { actions.onToggleRestore(line.section) },
                        enabled = line.readable && !step.busy,
                    )
                    // Each address a restore would add, in full, before anything is added.
                    if (line.hosts.isNotEmpty()) {
                        Column(Modifier.padding(start = 14.dp, end = 14.dp, bottom = 12.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            line.hosts.forEach { host ->
                                CopyableOnDesktop { Text(host, style = Theme[typography][code], color = Theme[colors][textSecondary]) }
                            }
                        }
                    }
                }
            }
        }
        NewerVersionNotes(unknownKeyCount(preview), preview.unknownSections)
    }
}

@Composable
private fun previewDetail(line: PreviewLine): String = when {
    !line.readable -> stringResource(Res.string.backup_section_unreadable)
    line.section == SettingsSection.ID ->
        if (line.changes == 0) stringResource(Res.string.backup_settings_same)
        else pluralStringResource(Res.plurals.backup_settings_differ, line.changes, line.changes)
    line.section == GatewaysSection.ID ->
        if (line.changes == 0) stringResource(Res.string.backup_gateways_none_new)
        else pluralStringResource(Res.plurals.backup_gateways_to_add, line.changes, line.changes)
    line.section == WallpaperSection.ID ->
        stringResource(if (line.changes == 0) Res.string.backup_wallpaper_same else Res.string.backup_wallpaper_differs)
    else -> ""
}

/** What a newer version wrote that this one leaves out: its settings by count, its sections by name. */
@Composable
private fun NewerVersionNotes(unknownKeys: Int, unknownSections: List<String>) {
    if (unknownKeys > 0) Note(pluralStringResource(Res.plurals.backup_newer_keys, unknownKeys, unknownKeys))
    if (unknownSections.isNotEmpty()) Note(stringResource(Res.string.backup_newer_sections, unknownSections.joinToString()))
}

@Composable
private fun SummaryPage(
    step: BackupStep.Summary,
    actions: BackupPageActions,
    pushAvailable: Boolean,
    canUndo: Boolean,
    notificationsAllowed: Boolean,
    turnedOn: Set<TurnBackOn>,
) {
    val lists = summaryLists(step.summary, phone = !isDesktop, pushAvailable = pushAvailable)
    BackupPage(
        title = stringResource(Res.string.backup_summary_title),
        onBack = actions.onClose,
        actions = {
            if (!step.undone && canUndo) {
                Button(stringResource(Res.string.sessions_undo), onClick = actions.onUndo, variant = ButtonVariant.Ghost, size = ButtonSize.Small, loading = step.busy)
            }
            Button(stringResource(Res.string.app_done), onClick = actions.onClose, size = ButtonSize.Small)
        },
    ) {
        if (step.undone) {
            Note(stringResource(Res.string.backup_undone))
            return@BackupPage
        }
        Surface(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                lists.applied.forEach { (section, count) -> Line(appliedText(section, count)) }
                if (lists.applied.isEmpty()) Line(stringResource(Res.string.backup_nothing_restored))
            }
        }
        if (lists.skipped.isNotEmpty()) {
            SectionLabel(stringResource(Res.string.backup_skipped), Modifier.padding(start = 6.dp).semantics { heading() })
            Surface(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    lists.skipped.forEach { Line(skippedText(it)) }
                }
            }
        }
        NewerVersionNotes(lists.unknownKeys, lists.unknownSections)
        if (step.summary.notificationPermissionWanted && !notificationsAllowed) {
            // The button under the line, not beside it: its label is long in some languages.
            Surface(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Line(stringResource(Res.string.backup_notifications_off))
                    Button(
                        stringResource(Res.string.backup_notification_settings),
                        onClick = actions.onNotificationSettings,
                        variant = ButtonVariant.Secondary,
                        size = ButtonSize.Small,
                    )
                }
            }
        }
        if (lists.turnBackOn.isNotEmpty()) {
            SectionLabel(stringResource(Res.string.backup_turn_back_on), Modifier.padding(start = 6.dp).semantics { heading() })
            val open = actions.onTurnBackOn
            Note(stringResource(if (open != null) Res.string.backup_turn_back_on_detail else Res.string.backup_turn_back_on_later))
            Surface(Modifier.fillMaxWidth()) {
                Column {
                    lists.turnBackOn.forEachIndexed { index, item ->
                        if (index > 0) Divider()
                        val name = stringResource(
                            when (item) {
                                TurnBackOn.PhoneTools -> Res.string.settings_phone_tools
                                TurnBackOn.PushAnywhere -> Res.string.settings_notifications_anywhere
                                TurnBackOn.LiveUpdates -> Res.string.settings_live_updates
                            },
                        )
                        // Phone tools has a page of its own to set up; the other two are switches, and say so once on.
                        val label = stringResource(if (item == TurnBackOn.PhoneTools) Res.string.sessions_open else Res.string.common_turn_on)
                        ButtonLine(
                            name,
                            button = label.takeIf { open != null && item !in turnedOn },
                            done = stringResource(Res.string.config_on).takeIf { item in turnedOn },
                        ) { open?.invoke(item) }
                    }
                }
            }
        }
    }
}

@Composable
private fun appliedText(section: String, count: Int): String = when (section) {
    SettingsSection.ID ->
        if (count == 0) stringResource(Res.string.backup_settings_unchanged)
        else pluralStringResource(Res.plurals.backup_settings_restored, count, count)
    GatewaysSection.ID ->
        if (count == 0) stringResource(Res.string.backup_gateways_none_added)
        else pluralStringResource(Res.plurals.backup_gateways_added, count, count)
    WallpaperSection.ID -> stringResource(if (count == 0) Res.string.backup_wallpaper_unchanged else Res.string.backup_wallpaper_restored)
    else -> section
}

/** Why [item] was left as it is here, in the user's terms. */
@Composable
private fun skippedText(item: SkippedItem): String {
    val key = item.key
    return when {
        item.reason == SkipReason.NoScreenLock -> stringResource(Res.string.backup_skip_no_screen_lock)
        item.reason == SkipReason.SectionFailed || key == null -> stringResource(Res.string.backup_skip_section, sectionName(item.section))
        else -> stringResource(Res.string.backup_skip_unreadable, key)
    }
}

@Composable
private fun GatewayPage(step: BackupStep.Gateway, actions: BackupPageActions) {
    // Asked on the page itself, not in a dialog over a dialog.
    var asking by remember { mutableStateOf<GatewayBackupEntry?>(null) }
    val entries = step.entries
    val toDelete = asking?.takeIf { asked -> entries?.any { it.path == asked.path } == true }
    if (toDelete != null) {
        BackupPage(
            title = stringResource(Res.string.backup_delete_title),
            onBack = { asking = null },
            actions = {
                Button(stringResource(Res.string.common_cancel), onClick = { asking = null }, variant = ButtonVariant.Ghost, size = ButtonSize.Small)
                Button(
                    stringResource(Res.string.sessions_delete),
                    onClick = {
                        asking = null
                        actions.onDelete(toDelete)
                    },
                    variant = ButtonVariant.Danger,
                    size = ButtonSize.Small,
                )
            },
        ) {
            val day = backupDay(toDelete.madeAtMillis())
            Note(
                if (day.isEmpty()) stringResource(Res.string.backup_delete_detail_undated, toDelete.deviceLabel())
                else stringResource(Res.string.backup_delete_detail, toDelete.deviceLabel(), day),
                Theme[colors][textSecondary],
            )
        }
        return
    }
    BackupPage(
        title = stringResource(Res.string.backup_from_gateway_title),
        onBack = actions.onClose,
        actions = {
            if (step.failure != null && step.deleting == null) {
                Button(stringResource(Res.string.app_try_again), onClick = actions.onReload, variant = ButtonVariant.Ghost, size = ButtonSize.Small)
            }
            Button(stringResource(Res.string.chat_close), onClick = actions.onClose, size = ButtonSize.Small)
        },
    ) {
        step.failure?.let { Problem(backupFailureText(it)) }
        when {
            entries == null -> Waiting(stringResource(Res.string.backup_gateway_loading))
            entries.isEmpty() -> if (step.failure == null) Note(stringResource(Res.string.backup_gateway_empty))
            else -> Surface(Modifier.fillMaxWidth()) {
                Column {
                    entries.forEachIndexed { index, entry ->
                        if (index > 0) Divider()
                        EntryRow(
                            entry,
                            deleting = step.deleting == entry.path,
                            enabled = step.deleting == null,
                            onOpen = { actions.onOpenEntry(entry) },
                            onDelete = { asking = entry },
                        )
                    }
                }
            }
        }
    }
}

/** One backup on the gateway: the device it's from, when and how large. A long press or a right-click deletes it. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun EntryRow(entry: GatewayBackupEntry, deleting: Boolean, enabled: Boolean, onOpen: () -> Unit, onDelete: () -> Unit) {
    val haptics = LocalHapticFeedback.current
    var menuOpen by remember { mutableStateOf(false) }
    var contextMenuOpen by remember { mutableStateOf(false) }
    val device = entry.deviceLabel()
    val delete = stringResource(Res.string.backup_delete)
    val use24Hour = uses24HourClock()
    DropdownMenu(
        expanded = menuOpen,
        onExpandedChange = { menuOpen = it },
        items = {
            MenuAction(delete, Lucide.Trash2) {
                menuOpen = false
                onDelete()
            }
        },
    ) {
        Row(
            Modifier
                .fillMaxWidth()
                .heightIn(min = 56.dp)
                .handCursor(enabled)
                .combinedClickable(
                    enabled = enabled,
                    onClick = onOpen,
                    onLongClick = {
                        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                        menuOpen = true
                    },
                    onLongClickLabel = stringResource(Res.string.backup_actions_of, device),
                    interactionSource = null,
                    indication = rememberHoverIndication(Theme[colors][text]),
                )
                .then(if (isDesktop && enabled) Modifier.onSecondaryPress { contextMenuOpen = true } else Modifier)
                .padding(horizontal = 14.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                Text(device, style = Theme[typography][body], color = Theme[colors][text], maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(
                    listOf(backupMoment(entry.madeAtMillis(), use24Hour), formatBytes(entry.size)).filter { it.isNotEmpty() }.joinToString(" · "),
                    style = Theme[typography][bodySmall],
                    color = Theme[colors][textTertiary],
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (deleting) Spinner(Modifier.size(16.dp))
        }
        // A desktop's way to the same action: a right-click, with the menu at the pointer.
        RowContextMenu(contextMenuOpen, onDismiss = { contextMenuOpen = false }) {
            listOf(RowMenuItem(delete, Lucide.Trash2, destructive = true, run = onDelete))
        }
    }
}

/** Where a backup is from: the device and its platform, the day it was made and the app's version then. */
@Composable
private fun HeaderFacts(header: BackupHeader) {
    Surface(Modifier.fillMaxWidth()) {
        Column {
            InfoRow(stringResource(Res.string.backup_from), listOf(header.device, platformName(header.platform)).filter { it.isNotBlank() }.joinToString(" · "))
            Divider()
            InfoRow(stringResource(Res.string.backup_made), backupDay(header.madeAtMillis()).ifEmpty { header.createdAt })
            Divider()
            InfoRow(stringResource(Res.string.settings_app_version), header.appVersion)
        }
    }
}

/** A platform as its maker writes it; one this version doesn't know as the backup has it. */
internal fun platformName(platform: String): String = when (platform) {
    "android" -> "Android"
    "linux" -> "Linux"
    "macos" -> "macOS"
    "windows" -> "Windows"
    else -> platform
}

/** A section as Settings names what it holds. */
@Composable
internal fun sectionName(id: String): String = when (id) {
    SettingsSection.ID -> stringResource(Res.string.common_settings)
    GatewaysSection.ID -> stringResource(Res.string.gateways_title)
    WallpaperSection.ID -> stringResource(Res.string.settings_chat_background)
    else -> id
}

@Composable
private fun sectionDetail(id: String): String? = when (id) {
    SettingsSection.ID -> stringResource(Res.string.backup_section_settings_detail)
    GatewaysSection.ID -> stringResource(Res.string.backup_section_gateways_detail)
    else -> null
}

/** Why a backup step stopped, in the user's terms; the gateway's or the error's own words where it has some. */
@Composable
internal fun backupFailureText(failure: BackupFailure): String = when (failure) {
    is BackupFailure.Engine -> when (val error = failure.error) {
        BackupError.NotABackup -> stringResource(Res.string.backup_error_not_a_backup)
        BackupError.TooLarge -> stringResource(Res.string.backup_error_too_large)
        is BackupError.NewerVersion -> stringResource(Res.string.backup_error_newer)
        BackupError.PassphraseNeeded, BackupError.WrongPassphraseOrDamaged -> stringResource(Res.string.backup_wrong_passphrase)
        BackupError.PassphraseTooShort -> stringResource(Res.string.backup_passphrase_min, BACKUP_MIN_PASSPHRASE)
        BackupError.FilesNotForwarded -> stringResource(Res.string.backup_error_proxy)
        BackupError.TooLargeForGateway -> stringResource(Res.string.backup_error_too_large_gateway)
        is BackupError.Gateway -> error.message.takeIf { it.isNotBlank() }?.let { stringResource(Res.string.backup_error_gateway_said, it) }
            ?: stringResource(Res.string.backup_error_gateway)
    }
    is BackupFailure.File -> stringResource(
        when (failure.problem) {
            BackupFileProblem.DialogFailed -> Res.string.wallpaper_dialog_failed
            BackupFileProblem.TooLarge -> Res.string.backup_error_too_large
            BackupFileProblem.ReadFailed -> Res.string.backup_error_read
            BackupFileProblem.WriteFailed -> Res.string.backup_error_write
        },
    )
    is BackupFailure.Unexpected -> failure.message?.takeIf { it.isNotBlank() } ?: stringResource(Res.string.backup_error_unexpected)
}

@Composable
private fun Note(message: String, color: Color = Theme[colors][textTertiary]) {
    Text(message, style = Theme[typography][bodySmall], color = color, modifier = Modifier.padding(horizontal = 4.dp))
}

@Composable
private fun Line(message: String) {
    Text(message, style = Theme[typography][body], color = Theme[colors][text])
}

@Composable
private fun Problem(message: String) {
    CopyableOnDesktop { Text(message, style = Theme[typography][bodySmall], color = Theme[colors][danger], modifier = Modifier.padding(horizontal = 4.dp)) }
}

@Composable
private fun Waiting(message: String) {
    Row(Modifier.fillMaxWidth().padding(vertical = 12.dp), horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
        Spinner()
        Text(message, style = Theme[typography][body], color = Theme[colors][textSecondary])
    }
}

/**
 * A line with a button at its end, when there's something to open ([button] null: only the line), or with [done]
 * there once it needs nothing more.
 */
@Composable
private fun ButtonLine(message: String, button: String?, done: String? = null, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(horizontal = 14.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(message, style = Theme[typography][body], color = Theme[colors][text], modifier = Modifier.weight(1f))
        if (button != null) Button(button, onClick = onClick, variant = ButtonVariant.Secondary, size = ButtonSize.Small)
        if (done != null) Text(done, style = Theme[typography][bodySmall], color = Theme[colors][textSecondary])
    }
}

/**
 * A backup page's frame: a dialog on the desktop, a full page with a back arrow on the phone, as the other
 * settings pages are. Either way the [content] scrolls and the [actions] stay in view under it.
 */
@Composable
private fun BackupPage(title: String, onBack: () -> Unit, actions: @Composable RowScope.() -> Unit, content: @Composable ColumnScope.() -> Unit) {
    if (isDesktop) {
        Dialog(visible = true, onDismissRequest = onBack, title = title, actions = actions) {
            // As tall as its content up to what a short window has room for, then it scrolls.
            val window = with(LocalDensity.current) { LocalWindowInfo.current.containerSize.height.toDp() }
            Column(
                Modifier.fillMaxWidth().heightIn(max = (window - DIALOG_CHROME).coerceIn(DIALOG_MIN_BODY, DIALOG_MAX_BODY)).verticalScrollWithBar(),
                verticalArrangement = Arrangement.spacedBy(12.dp),
                content = content,
            )
        }
        return
    }
    PlatformBackHandler(enabled = true, onBack = onBack)
    Box(
        Modifier
            .fillMaxSize()
            .background(Theme[colors][background])
            .halo()
            .windowInsetsPadding(WindowInsets.safeDrawing)
            .imePadding(),
        contentAlignment = Alignment.TopCenter,
    ) {
        Column(Modifier.widthIn(max = 640.dp).fillMaxSize()) {
            SubpageHeader(title, onBack = onBack)
            Column(
                Modifier.weight(1f).verticalScrollWithBar().padding(start = 14.dp, end = 14.dp, bottom = 16.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
                content = content,
            )
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                verticalAlignment = Alignment.CenterVertically,
                content = actions,
            )
        }
    }
}

/** What a dialog has around its body: the margins, the title and the buttons. */
private val DIALOG_CHROME = 200.dp
private val DIALOG_MIN_BODY = 120.dp
private val DIALOG_MAX_BODY = 460.dp
