package dev.hermeskotlin.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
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
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.autofill.ContentType
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.composables.icons.lucide.CloudOff
import com.composables.icons.lucide.KeyRound
import com.composables.icons.lucide.Lucide
import com.composables.icons.lucide.Plus
import com.composables.icons.lucide.RefreshCw
import com.composables.icons.lucide.Trash2
import com.composeunstyled.Text
import com.composeunstyled.theme.Theme
import dev.hermeskotlin.core.gateway.SavedGateway
import dev.hermeskotlin.core.vault.LoginIdentifier
import dev.hermeskotlin.core.vault.VaultApi
import dev.hermeskotlin.core.vault.VaultLogin
import dev.hermeskotlin.designsystem.background
import dev.hermeskotlin.designsystem.body
import dev.hermeskotlin.designsystem.bodySmall
import dev.hermeskotlin.designsystem.colors
import dev.hermeskotlin.designsystem.components.Button
import dev.hermeskotlin.designsystem.components.ButtonSize
import dev.hermeskotlin.designsystem.components.ButtonVariant
import dev.hermeskotlin.designsystem.components.Dialog
import dev.hermeskotlin.designsystem.components.IconButton
import dev.hermeskotlin.designsystem.components.MinTouchTarget
import dev.hermeskotlin.designsystem.components.SegmentedControl
import dev.hermeskotlin.designsystem.components.Spinner
import dev.hermeskotlin.designsystem.components.TextField
import dev.hermeskotlin.designsystem.components.halo
import dev.hermeskotlin.designsystem.components.verticalScrollWithBar
import dev.hermeskotlin.designsystem.danger
import dev.hermeskotlin.designsystem.label as labelStyle
import dev.hermeskotlin.designsystem.text
import dev.hermeskotlin.designsystem.textSecondary
import dev.hermeskotlin.designsystem.textTertiary
import dev.hermeskotlin.designsystem.typography
import dev.hermeskotlin.ui.CopyableOnDesktop
import dev.hermeskotlin.ui.PageRowHeight
import dev.hermeskotlin.ui.PlatformBackHandler
import dev.hermeskotlin.ui.components.EmptyState
import dev.hermeskotlin.ui.gateways.savedLabel
import dev.hermeskotlin.ui.resources.*
import dev.hermeskotlin.ui.sessions.SubpageHeader
import dev.hermeskotlin.ui.sessions.text
import org.jetbrains.compose.resources.stringResource
import org.koin.compose.viewmodel.koinViewModel

/**
 * Settings › Saved logins: the logins Hermes signs in with, in the vault of [profile] (null: the gateway's launch
 * profile) on [gateway]. Back closes the Add login form first, which forgets what was typed in it.
 */
@Composable
fun VaultScreen(
    gateway: SavedGateway,
    profile: String?,
    onBack: () -> Unit,
    onRegisterClose: ((() -> Unit)?) -> Unit = {},
    viewModel: VaultViewModel = koinViewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    LaunchedEffect(gateway, profile) { viewModel.bind(gateway, profile) }
    DisposableEffect(viewModel) {
        onRegisterClose(viewModel::closeForm)
        onDispose { onRegisterClose(null) }
    }
    val back = { if (state.adding) viewModel.closeForm() else onBack() }
    PlatformBackHandler(enabled = true, onBack = back)
    VaultView(
        state = state,
        form = viewModel.form,
        // Whose vault this is: logins belong to one gateway and profile.
        scope = listOfNotNull(gateway.savedLabel(), profile).joinToString(" · "),
        onBack = back,
        onRetry = viewModel::refresh,
        onAdd = viewModel::openForm,
        onIdentifierType = viewModel::setIdentifierType,
        onSave = viewModel::save,
        onRemove = viewModel::remove,
    )
}

/** The page itself, stateless but for the remove being confirmed, so previews can draw it. */
@Composable
internal fun VaultView(
    state: VaultUiState,
    form: VaultForm,
    scope: String?,
    onBack: () -> Unit,
    onRetry: () -> Unit = {},
    onAdd: () -> Unit = {},
    onIdentifierType: (LoginIdentifier) -> Unit = {},
    onSave: () -> Unit = {},
    onRemove: (VaultLogin) -> Unit = {},
) {
    var confirm by remember { mutableStateOf<VaultLogin?>(null) }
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
            SubpageHeader(
                stringResource(if (state.adding) Res.string.vault_add else Res.string.settings_vault),
                onBack = onBack,
                subtitle = scope?.takeIf { it.isNotBlank() },
            ) {
                // A list read again while it shows, after a reconnect or a save.
                if (state.loading && state.logins != null && !state.adding) {
                    Box(Modifier.size(MinTouchTarget), contentAlignment = Alignment.Center) { Spinner(Modifier.size(18.dp)) }
                }
            }
            val logins = state.logins
            when {
                state.adding -> LoginForm(state, form, onIdentifierType, onSave)
                logins != null -> LoginList(state, logins, onAdd, onAskRemove = { confirm = it })
                state.error != null -> EmptyState(Lucide.CloudOff, stringResource(Res.string.vault_load_failed), state.error, error = true) {
                    Button(stringResource(Res.string.vault_try_again), onClick = onRetry, variant = ButtonVariant.Secondary, leadingIcon = Lucide.RefreshCw, loading = state.loading)
                }
                else -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { Spinner() }
            }
        }
    }
    RemoveLoginDialog(confirm, onDismiss = { confirm = null }, onRemove = onRemove)
}

@Composable
private fun LoginList(state: VaultUiState, logins: List<VaultLogin>, onAdd: () -> Unit, onAskRemove: (VaultLogin) -> Unit) {
    Column(
        Modifier.fillMaxSize().verticalScrollWithBar().padding(start = 14.dp, end = 14.dp, bottom = 32.dp),
        verticalArrangement = Arrangement.spacedBy(22.dp),
    ) {
        Text(
            stringResource(Res.string.vault_intro),
            style = Theme[typography][bodySmall],
            color = Theme[colors][textTertiary],
            modifier = Modifier.padding(horizontal = 6.dp),
        )
        state.message?.let { message ->
            CopyableOnDesktop {
                Text(message.text(), style = Theme[typography][bodySmall], color = Theme[colors][danger], modifier = Modifier.padding(horizontal = 6.dp))
            }
        }
        Section(stringResource(Res.string.vault_section_logins)) {
            ActionRow(stringResource(Res.string.vault_add), Lucide.Plus, onAdd)
            if (logins.isEmpty()) {
                Divider()
                Text(
                    stringResource(Res.string.vault_empty),
                    style = Theme[typography][bodySmall],
                    color = Theme[colors][textTertiary],
                    modifier = Modifier.padding(14.dp),
                )
            }
            for (login in logins) {
                Divider()
                LoginRow(login, removing = login.id in state.removing, onRemove = { onAskRemove(login) })
            }
        }
    }
}

/** One login: its name, then the account and site; a password manager's says where to change it instead of a Remove. */
@Composable
private fun LoginRow(login: VaultLogin, removing: Boolean, onRemove: () -> Unit) {
    val label = login.label.lines().joinToString(" ")
    Row(
        Modifier.fillMaxWidth().heightIn(min = PageRowHeight).padding(start = 14.dp, end = if (login.removable || removing) 4.dp else 14.dp, top = 8.dp, bottom = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconTile(Lucide.KeyRound)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
            // On one line: a name with a line break in it would show only up to the break.
            Text(label, style = Theme[typography][body], color = Theme[colors][text], maxLines = 1, overflow = TextOverflow.Ellipsis)
            // The site only when the name isn't already it: a login saved from a page is named by its host.
            val facts = listOfNotNull(
                login.identifier?.lines()?.joinToString(" "),
                login.origin?.let(VaultApi::site)?.takeIf { it != login.label && it != label },
                stringResource(Res.string.vault_badge_two_factor).takeIf { login.hasOtp },
            )
            if (facts.isNotEmpty()) {
                Text(facts.joinToString(" · "), style = Theme[typography][bodySmall], color = Theme[colors][textSecondary], maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
            if (!login.removable) {
                Text(stringResource(Res.string.vault_from_source, sourceName(login.backend)), style = Theme[typography][bodySmall], color = Theme[colors][textTertiary])
            }
        }
        when {
            removing -> Box(Modifier.size(MinTouchTarget), contentAlignment = Alignment.Center) { Spinner(Modifier.size(18.dp)) }
            login.removable -> IconButton(Lucide.Trash2, contentDescription = stringResource(Res.string.vault_remove, label), onClick = onRemove)
        }
    }
}

/** A password manager's name as its own app calls it; one Kyllene doesn't know keeps the gateway's. */
@Composable
private fun sourceName(backend: String): String = when (backend) {
    "onepassword" -> "1Password"
    "bitwarden" -> "Bitwarden"
    "browser" -> stringResource(Res.string.vault_source_browser)
    else -> backend
}

/** The Add login form: Save goes once the site, the account and the password are in. */
@Composable
private fun LoginForm(state: VaultUiState, form: VaultForm, onIdentifierType: (LoginIdentifier) -> Unit, onSave: () -> Unit) {
    val editable = !state.saving
    Column(
        Modifier.fillMaxSize().verticalScrollWithBar().padding(start = 14.dp, end = 14.dp, bottom = 32.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        TextField(
            state = form.site,
            label = stringResource(Res.string.vault_site),
            placeholder = SITE_PLACEHOLDER,
            supportingText = stringResource(Res.string.vault_site_detail),
            enabled = editable,
            autofocus = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false, imeAction = ImeAction.Next),
        )
        TextField(
            state = form.label,
            label = stringResource(Res.string.vault_name),
            // What it's called when left empty.
            placeholder = VaultApi.origin(form.site.text.toString())?.let(VaultApi::host),
            supportingText = stringResource(Res.string.vault_name_detail),
            enabled = editable,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
        )
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            // Headed as the fields around it are.
            Text(stringResource(Res.string.vault_sign_in_with), style = Theme[typography][labelStyle], color = Theme[colors][textSecondary], modifier = Modifier.padding(start = 4.dp))
            // The control takes its labels as a plain lambda, so the words are resolved first.
            val labels = LoginIdentifier.entries.associateWith { identifierLabel(it) }
            SegmentedControl(
                options = LoginIdentifier.entries,
                selected = state.identifierType,
                onSelect = onIdentifierType,
                optionLabel = { labels.getValue(it) },
                enabled = editable,
            )
        }
        TextField(
            state = form.identifier,
            label = identifierLabel(state.identifierType),
            enabled = editable,
            keyboardOptions = KeyboardOptions(
                keyboardType = when (state.identifierType) {
                    LoginIdentifier.Email -> KeyboardType.Email
                    LoginIdentifier.Phone -> KeyboardType.Phone
                    LoginIdentifier.Username -> KeyboardType.Text
                },
                autoCorrectEnabled = false,
                imeAction = ImeAction.Next,
            ),
            // Paired with the password below, so the phone's password manager can fill both.
            contentType = ContentType.Username,
        )
        TextField(
            state = form.password,
            label = stringResource(Res.string.vault_password),
            password = true,
            supportingText = stringResource(Res.string.vault_password_detail),
            enabled = editable,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
            contentType = ContentType.Password,
        )
        TextField(
            state = form.otp,
            label = stringResource(Res.string.vault_two_factor),
            password = true,
            supportingText = stringResource(Res.string.vault_two_factor_detail),
            enabled = editable,
            keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, imeAction = ImeAction.Done),
            onKeyboardAction = { onSave() },
        )
        state.formError?.let { error ->
            CopyableOnDesktop { Text(error.text(), style = Theme[typography][bodySmall], color = Theme[colors][danger], modifier = Modifier.padding(horizontal = 4.dp)) }
        }
        Button(
            stringResource(if (state.saving) Res.string.vault_saving else Res.string.vault_save),
            onClick = onSave,
            enabled = form.complete && !state.saving,
            loading = state.saving,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

@Composable
private fun identifierLabel(type: LoginIdentifier): String = stringResource(
    when (type) {
        LoginIdentifier.Email -> Res.string.vault_identifier_email
        LoginIdentifier.Phone -> Res.string.vault_identifier_phone
        LoginIdentifier.Username -> Res.string.vault_identifier_username
    },
)

@Composable
private fun RemoveLoginDialog(login: VaultLogin?, onDismiss: () -> Unit, onRemove: (VaultLogin) -> Unit) {
    // Kept while the dialog fades out, so its words don't go blank.
    var shown by remember { mutableStateOf(login) }
    if (login != null) shown = login
    val l = shown ?: return
    Dialog(
        visible = login != null,
        onDismissRequest = onDismiss,
        title = stringResource(Res.string.vault_remove_title),
        message = stringResource(Res.string.vault_remove_detail, l.label.lines().joinToString(" ")),
        actions = {
            Button(stringResource(Res.string.common_cancel), onClick = onDismiss, variant = ButtonVariant.Ghost, size = ButtonSize.Small)
            Button(stringResource(Res.string.common_remove), onClick = { onDismiss(); onRemove(l) }, variant = ButtonVariant.Danger, size = ButtonSize.Small)
        },
    )
}

/** An address shown greyed in the empty Site field: the same in every language. */
private const val SITE_PLACEHOLDER = "example.com"
