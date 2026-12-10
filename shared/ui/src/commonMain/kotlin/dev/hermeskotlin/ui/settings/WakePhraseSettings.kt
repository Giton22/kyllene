package dev.hermeskotlin.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.composables.icons.lucide.ChevronsUpDown
import com.composables.icons.lucide.Clock
import com.composables.icons.lucide.Lucide
import com.composeunstyled.Text
import com.composeunstyled.theme.Theme
import dev.hermeskotlin.core.settings.AppSettings
import dev.hermeskotlin.designsystem.bodySmall
import dev.hermeskotlin.designsystem.colors
import dev.hermeskotlin.designsystem.components.Button
import dev.hermeskotlin.designsystem.components.ButtonVariant
import dev.hermeskotlin.designsystem.components.DropdownMenu
import dev.hermeskotlin.designsystem.components.MenuChoice
import dev.hermeskotlin.designsystem.components.TextField
import dev.hermeskotlin.designsystem.textTertiary
import dev.hermeskotlin.designsystem.typography
import dev.hermeskotlin.ui.resources.Res
import dev.hermeskotlin.ui.resources.settings_phone_wake
import dev.hermeskotlin.ui.resources.settings_phone_wake_always
import dev.hermeskotlin.ui.resources.settings_phone_wake_always_detail
import dev.hermeskotlin.ui.resources.settings_phone_wake_background
import dev.hermeskotlin.ui.resources.settings_phone_wake_background_detail
import dev.hermeskotlin.ui.resources.settings_phone_wake_charging
import dev.hermeskotlin.ui.resources.settings_phone_wake_charging_detail
import dev.hermeskotlin.ui.resources.settings_phone_wake_detail
import dev.hermeskotlin.ui.resources.settings_wake_end
import dev.hermeskotlin.ui.resources.settings_wake_end_detail
import dev.hermeskotlin.ui.resources.settings_wake_phrases
import dev.hermeskotlin.ui.resources.settings_wake_phrases_detail
import dev.hermeskotlin.ui.resources.settings_wake_save
import dev.hermeskotlin.ui.resources.settings_wake_seconds
import dev.hermeskotlin.ui.resources.settings_wake_state_no_microphone
import dev.hermeskotlin.ui.resources.settings_wake_state_no_notifications
import dev.hermeskotlin.ui.resources.settings_watch_wake
import dev.hermeskotlin.ui.resources.settings_watch_wake_detail
import dev.hermeskotlin.ui.voice.rememberMicrophonePermission
import dev.hermeskotlin.ui.voice.rememberNotificationPermission
import dev.hermeskotlin.wearlink.WakeEndSilence
import dev.hermeskotlin.wearlink.WakePhrases
import org.jetbrains.compose.resources.stringResource

/**
 * Settings › Voice › the wake phrase on the phone and the watch, rows of the Voice section above Dictation. Both
 * switches start off and no phrase is built in: blank, neither device listens. Turning the phone's switch on asks for
 * the microphone, and it stays off if that's refused; turning Background wake phrase on asks for the microphone and
 * notifications, stays independent of Phone wake phrase (never enabling it), and defaults off; with it on, Always
 * listen and Always listen while charging show under it, each off by default. The watch's rows are
 * stored here and sent to it in the phone's status; the watch keeps its own Background wake phrase switch locally.
 */
@Composable
internal fun WakePhraseSettings(settings: AppSettings, onUpdate: ((AppSettings) -> AppSettings) -> Unit) {
    val microphone = rememberMicrophonePermission()
    val notifications = rememberNotificationPermission()
    var needsMicrophone by remember { mutableStateOf(false) }
    var needsBackgroundMicrophone by remember { mutableStateOf(false) }
    var needsBackgroundNotifications by remember { mutableStateOf(false) }
    SwitchRow(
        title = stringResource(Res.string.settings_phone_wake),
        detail = stringResource(Res.string.settings_phone_wake_detail),
        checked = settings.phoneWake,
        onCheckedChange = { on ->
            if (!on) {
                onUpdate { it.copy(phoneWake = false) }
            } else {
                microphone.withMicrophone(onDenied = { needsMicrophone = true }) {
                    needsMicrophone = false
                    onUpdate { it.copy(phoneWake = true) }
                }
            }
        },
    )
    if (needsMicrophone && !settings.phoneWake) Note(stringResource(Res.string.settings_wake_state_no_microphone))
    Divider()
    SwitchRow(
        title = stringResource(Res.string.settings_phone_wake_background),
        detail = stringResource(Res.string.settings_phone_wake_background_detail),
        checked = settings.phoneWakeBackground,
        onCheckedChange = { on ->
            if (!on) {
                needsBackgroundMicrophone = false
                needsBackgroundNotifications = false
                onUpdate { it.copy(phoneWakeBackground = false) }
            } else {
                microphone.withMicrophone(onDenied = { needsBackgroundMicrophone = true }) {
                    needsBackgroundMicrophone = false
                    notifications.withNotifications(onDenied = { needsBackgroundNotifications = true }) {
                        needsBackgroundNotifications = false
                        onUpdate { it.copy(phoneWakeBackground = true) }
                    }
                }
            }
        },
    )
    if (needsBackgroundMicrophone && !settings.phoneWakeBackground) {
        Note(stringResource(Res.string.settings_wake_state_no_microphone))
    } else if (needsBackgroundNotifications && !settings.phoneWakeBackground) {
        Note(stringResource(Res.string.settings_wake_state_no_notifications))
    }
    // Under the standby it needs: Always listen, and the same only while charging. Each off until turned on.
    if (settings.phoneWakeBackground) {
        Divider()
        SwitchRow(
            title = stringResource(Res.string.settings_phone_wake_always),
            detail = stringResource(Res.string.settings_phone_wake_always_detail),
            checked = settings.phoneWakeAlways,
            onCheckedChange = { on -> onUpdate { it.copy(phoneWakeAlways = on) } },
        )
        Divider()
        SwitchRow(
            title = stringResource(Res.string.settings_phone_wake_charging),
            detail = stringResource(Res.string.settings_phone_wake_charging_detail),
            checked = settings.phoneWakeCharging,
            onCheckedChange = { on -> onUpdate { it.copy(phoneWakeCharging = on) } },
        )
    }
    Divider()
    SwitchRow(
        title = stringResource(Res.string.settings_watch_wake),
        detail = stringResource(Res.string.settings_watch_wake_detail),
        checked = settings.watchWake,
        onCheckedChange = { on -> onUpdate { it.copy(watchWake = on) } },
    )
    Divider()
    WakePhrasesField(settings.wakePhrases) { phrases -> onUpdate { it.copy(wakePhrases = phrases) } }
    Divider()
    WakeEndField(WakeEndSilence.clamp(settings.wakeEndSilenceMs)) { ms -> onUpdate { it.copy(wakeEndSilenceMs = ms) } }
}

@Composable
private fun Note(text: String) {
    if (!settingShown(text)) return
    Text(text, style = Theme[typography][bodySmall], color = Theme[colors][textTertiary], modifier = Modifier.padding(start = 14.dp, end = 14.dp, bottom = 13.dp))
}

/** The phrases as typed; Save keeps what [WakePhrases.normalize] keeps, and shows it. Blank saves none. */
@Composable
private fun WakePhrasesField(saved: String, onSave: (String) -> Unit) {
    val state = rememberTextFieldState(saved)
    Field(stringResource(Res.string.settings_wake_phrases), detail = stringResource(Res.string.settings_wake_phrases_detail)) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            TextField(state, singleLine = false, maxLines = 4)
            Button(
                stringResource(Res.string.settings_wake_save),
                onClick = {
                    val kept = WakePhrases.normalize(state.text.toString())
                    state.setTextAndPlaceCursorAtEnd(kept)
                    onSave(kept)
                },
                variant = ButtonVariant.Secondary,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

/** The quiet spell that ends a wake-started request: 0.5–10 s in half seconds. */
@Composable
private fun WakeEndField(ms: Int, onPick: (Int) -> Unit) {
    var open by remember { mutableStateOf(false) }
    val labels = WakeEndSilence.choices.associateWith { stringResource(Res.string.settings_wake_seconds, wakeSeconds(it)) }
    Field(stringResource(Res.string.settings_wake_end), detail = stringResource(Res.string.settings_wake_end_detail)) {
        DropdownMenu(
            expanded = open,
            onExpandedChange = { open = it },
            maxHeight = 320.dp,
            items = {
                WakeEndSilence.choices.forEach { choice ->
                    MenuChoice(labels.getValue(choice), Lucide.Clock, selected = choice == ms, onClick = {
                        open = false
                        onPick(choice)
                    })
                }
            },
        ) {
            Button(labels.getValue(ms), onClick = { open = true }, variant = ButtonVariant.Outline, trailingIcon = Lucide.ChevronsUpDown)
        }
    }
}

/** "2.0", "0.5", "10.0": the setting's seconds as Settings shows them. */
internal fun wakeSeconds(ms: Int): String = "${ms / 1000}.${ms % 1000 / 100}"
