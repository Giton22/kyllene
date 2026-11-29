package dev.hermeskotlin.ui.settings

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.composeunstyled.theme.Theme
import dev.hermeskotlin.designsystem.colors
import dev.hermeskotlin.designsystem.components.Button
import dev.hermeskotlin.designsystem.components.ButtonSize
import dev.hermeskotlin.designsystem.components.ButtonVariant
import dev.hermeskotlin.designsystem.components.Dialog
import dev.hermeskotlin.designsystem.textSecondary
import dev.hermeskotlin.core.phone.PhoneTool
import dev.hermeskotlin.core.phone.enabledPhoneTools
import dev.hermeskotlin.core.phone.requiresPhoneToolPermission
import dev.hermeskotlin.core.settings.AppSettings
import dev.hermeskotlin.ui.resources.*
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource

/** The parent grants tool access; its companion controls whether existing write actions must ask first. */
@Composable
internal fun PhoneToolPermissionRow(tool: PhoneTool, settings: AppSettings, onPermission: (PhoneTool, Boolean) -> Unit) {
    val title = tool.approvalTitle ?: return
    Box(Modifier.padding(start = 46.dp)) {
        SwitchRow(
            title = stringResource(title),
            titleColor = Theme[colors][textSecondary],
            detail = null,
            checked = settings.requiresPhoneToolPermission(tool),
            enabled = tool in settings.enabledPhoneTools(),
            onCheckedChange = { onPermission(tool, it) },
        )
    }
}

/** Asks before [tool] stops asking: with approval off, the agent acts without the user while the phone is unlocked. */
@Composable
internal fun ApprovalOffDialog(tool: PhoneTool?, onDismiss: () -> Unit, onTurnOff: (PhoneTool) -> Unit) {
    // Kept while the dialog fades out, so its text doesn't go blank first.
    var shown by remember { mutableStateOf(tool) }
    if (tool != null) shown = tool
    val t = shown ?: return
    Dialog(
        visible = tool != null,
        onDismissRequest = onDismiss,
        title = stringResource(Res.string.phone_approval_off_title, stringResource(t.titleRes)),
        // Android starts another app only while Kyllene is in front; the other changes happen whenever unlocked.
        message = stringResource(
            if (t == PhoneTool.Open || t == PhoneTool.Alarms) Res.string.phone_approval_off_message_open else Res.string.phone_approval_off_message,
        ),
        actions = {
            Button(stringResource(Res.string.common_cancel), onClick = onDismiss, variant = ButtonVariant.Ghost, size = ButtonSize.Small)
            Button(stringResource(Res.string.phone_approval_turn_off), onClick = { onTurnOff(t) }, variant = ButtonVariant.Danger, size = ButtonSize.Small)
        },
    )
}

private val PhoneTool.approvalTitle: StringResource?
    get() = when (this) {
        PhoneTool.Sound -> Res.string.phone_approval_sound
        PhoneTool.Alarms -> Res.string.phone_approval_alarms
        PhoneTool.Open -> Res.string.phone_approval_open
        PhoneTool.Clipboard -> Res.string.phone_approval_clipboard
        PhoneTool.Geofences -> Res.string.phone_approval_geofences
        PhoneTool.Calendar -> Res.string.phone_approval_calendar
        else -> null
    }
