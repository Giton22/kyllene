package dev.hermeskotlin.ui.gateways

import dev.hermeskotlin.designsystem.components.handCursor

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.selection.selectable
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.shape.RoundedCornerShape
import dev.hermeskotlin.designsystem.components.verticalScrollWithBar
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.sp
import dev.hermeskotlin.designsystem.accentSoft
import dev.hermeskotlin.designsystem.code
import dev.hermeskotlin.designsystem.radii
import dev.hermeskotlin.designsystem.radiusLarge
import dev.hermeskotlin.designsystem.stroke
import dev.hermeskotlin.designsystem.surface2
import dev.hermeskotlin.designsystem.surface3
import dev.hermeskotlin.designsystem.warning
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.ui.platform.LocalInputModeManager
import dev.hermeskotlin.ui.sessions.resetTo
import dev.hermeskotlin.ui.sessions.RowContextMenu
import dev.hermeskotlin.ui.sessions.RowMenuItem
import dev.hermeskotlin.ui.sessions.onSecondaryPress
import dev.hermeskotlin.ui.isDesktop
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.composables.icons.lucide.Check
import com.composables.icons.lucide.EllipsisVertical
import com.composables.icons.lucide.House
import com.composables.icons.lucide.Lucide
import com.composables.icons.lucide.Network
import com.composables.icons.lucide.Pencil
import com.composables.icons.lucide.Plus
import com.composables.icons.lucide.Server
import com.composables.icons.lucide.ShieldCheck
import com.composables.icons.lucide.Star
import com.composables.icons.lucide.Trash2
import com.composeunstyled.Text
import com.composeunstyled.UnstyledIcon
import com.composeunstyled.theme.Theme
import dev.hermeskotlin.core.gateway.SavedGateway
import dev.hermeskotlin.core.gateway.GatewayUrl
import dev.hermeskotlin.designsystem.accent
import dev.hermeskotlin.designsystem.accentText
import dev.hermeskotlin.designsystem.body
import dev.hermeskotlin.designsystem.bodySmall
import dev.hermeskotlin.designsystem.caption
import dev.hermeskotlin.designsystem.colors
import dev.hermeskotlin.designsystem.components.BottomSheet
import dev.hermeskotlin.designsystem.components.Button
import dev.hermeskotlin.designsystem.components.ButtonSize
import dev.hermeskotlin.designsystem.components.ButtonVariant
import dev.hermeskotlin.designsystem.components.Dialog
import dev.hermeskotlin.designsystem.components.DropdownMenu
import dev.hermeskotlin.designsystem.components.IconButton
import dev.hermeskotlin.designsystem.components.MenuAction
import dev.hermeskotlin.designsystem.components.SheetAction
import dev.hermeskotlin.designsystem.components.SheetHeader
import dev.hermeskotlin.designsystem.components.TextField
import dev.hermeskotlin.designsystem.onAccent
import dev.hermeskotlin.designsystem.surface
import dev.hermeskotlin.designsystem.text
import dev.hermeskotlin.designsystem.textSecondary
import dev.hermeskotlin.designsystem.textTertiary
import dev.hermeskotlin.designsystem.typography
import dev.hermeskotlin.ui.GatewayChoices
import dev.hermeskotlin.ui.components.rememberClientCertPicker
import dev.hermeskotlin.ui.components.clientCertificatesAvailable
import dev.hermeskotlin.ui.resources.*
import org.jetbrains.compose.resources.stringResource

/**
 * The saved gateways, primary first, the one in use checked. Tapping one switches to it (its sign-in when it
 * holds no session); each row's menu makes it primary, renames it, saves it as the same machine as another (the app
 * moves between those when one stops answering) or removes it.
 */
@Composable
fun GatewaysSheet(
    visible: Boolean,
    choices: GatewayChoices,
    /** The gateway on screen, which may not be saved yet (signing in to a new one). */
    activeUrl: String?,
    /** The address the live socket is on, when one is connected: the gateway's own-network one while at home. */
    connectedAt: String? = null,
    onDismiss: () -> Unit,
    onSwitch: (SavedGateway) -> Unit,
    onAdd: () -> Unit,
    onSetPrimary: (SavedGateway) -> Unit,
    onRename: (SavedGateway, String) -> Unit,
    onRemove: (SavedGateway) -> Unit,
    onSetClientCert: (SavedGateway, String?) -> Unit,
    /** Saves the first as the same machine as the second; null takes it out of its group. */
    onSetSameMachine: (SavedGateway, SavedGateway?) -> Unit,
    /** The address this gateway is reached at on its own network; blank goes back to the public one. */
    onSetLocalUrl: (SavedGateway, String?) -> Unit = { _, _ -> },
) {
    var renameTarget by remember { mutableStateOf<SavedGateway?>(null) }
    var machineTarget by remember { mutableStateOf<SavedGateway?>(null) }
    var removeTarget by remember { mutableStateOf<SavedGateway?>(null) }
    var certTarget by remember { mutableStateOf<SavedGateway?>(null) }
    var homeTarget by remember { mutableStateOf<SavedGateway?>(null) }
    val list = choices.list

    BottomSheet(visible = visible, onDismiss = onDismiss) {
        SheetHeader(stringResource(Res.string.gateways_title), stringResource(Res.string.gateways_detail))
        // A card each; the sheet scrolls only when there are more than fit.
        Column(
            Modifier
                .fillMaxWidth()
                .heightIn(max = 480.dp)
                .verticalScrollWithBar()
                .padding(horizontal = 14.dp, vertical = 2.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            list.ordered.forEach { gateway ->
                GatewayRow(
                    gateway = gateway,
                    primary = gateway.url == list.primary?.url,
                    // With one gateway saved, "Primary" says nothing.
                    showPrimary = list.gateways.size > 1,
                    active = gateway.url == activeUrl,
                    connectedAt = connectedAt.takeIf { gateway.url == activeUrl },
                    signedIn = gateway.url in choices.signedIn,
                    sameMachine = list.sameMachine(gateway.url).map { it.label },
                    onClick = { onDismiss(); onSwitch(gateway) },
                    onSetPrimary = { onSetPrimary(gateway) },
                    onRename = { renameTarget = gateway },
                    onRemove = { removeTarget = gateway },
                    onClientCert = { certTarget = gateway },
                    // With nothing else saved, there's no other address to pick.
                    onSameMachine = { machineTarget = gateway }.takeIf { list.gateways.size > 1 },
                    onLocalUrl = { homeTarget = gateway },
                )
            }
        }
        Spacer(Modifier.height(6.dp))
        SheetAction(stringResource(Res.string.connect_add_gateway), Lucide.Plus, onClick = { onDismiss(); onAdd() })
    }

    RenameGatewayDialog(renameTarget, onDismiss = { renameTarget = null }, onRename = onRename)
    RemoveGatewayDialog(removeTarget, onDismiss = { removeTarget = null }, onRemove = { onDismiss(); onRemove(it) })
    ClientCertDialog(certTarget, onDismiss = { certTarget = null }, onSet = { gateway, alias -> certTarget = null; onSetClientCert(gateway, alias) })
    SameMachineDialog(
        machineTarget,
        others = machineTarget?.let { target -> list.ordered.filter { it.url != target.url } }.orEmpty(),
        partners = machineTarget?.let { target -> list.sameMachine(target.url).mapTo(mutableSetOf()) { it.url } }.orEmpty(),
        onDismiss = { machineTarget = null },
        onPick = { gateway, other -> machineTarget = null; onSetSameMachine(gateway, other) },
    )
    HomeAddressDialog(homeTarget, onDismiss = { homeTarget = null }, onSet = { gateway, url -> homeTarget = null; onSetLocalUrl(gateway, url) })
}

@Composable
private fun GatewayRow(
    gateway: SavedGateway,
    primary: Boolean,
    showPrimary: Boolean,
    active: Boolean,
    /** The address the live socket is on, when this is the gateway in use and one is connected. */
    connectedAt: String?,
    signedIn: Boolean,
    /** What the other addresses for the same machine are called; empty when it's in no group. */
    sameMachine: List<String>,
    onClick: () -> Unit,
    onSetPrimary: () -> Unit,
    onRename: () -> Unit,
    onRemove: () -> Unit,
    onClientCert: () -> Unit,
    onSameMachine: (() -> Unit)?,
    onLocalUrl: () -> Unit,
) {
    var menuOpen by remember { mutableStateOf(false) }
    // The same choices as the ⋮ menu, at the pointer from a right-click on the desktop.
    var contextOpen by remember { mutableStateOf(false) }
    val makePrimary = stringResource(Res.string.gateways_make_primary)
    val rename = stringResource(Res.string.gateways_rename)
    val remove = stringResource(Res.string.common_remove)
    val sameMachineAs = stringResource(Res.string.gateways_same_machine)
    val homeAddress = stringResource(Res.string.gateways_home_address)
    RowContextMenu(contextOpen, onDismiss = { contextOpen = false }) {
        listOfNotNull(
            RowMenuItem(makePrimary, Lucide.Star, run = onSetPrimary).takeIf { !primary },
            RowMenuItem(rename, Lucide.Pencil, run = onRename),
            onSameMachine?.let { RowMenuItem(sameMachineAs, Lucide.Network, run = it) },
            RowMenuItem(homeAddress, Lucide.House, run = onLocalUrl),
            RowMenuItem(remove, Lucide.Trash2, destructive = true, run = onRemove),
        )
    }
    val shape = RoundedCornerShape(Theme[radii][radiusLarge])
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 60.dp)
            .clip(shape)
            .background(Theme[colors][if (active) accentSoft else surface2])
            .border(1.dp, Theme[colors][stroke], shape)
            .handCursor()
            .clickable(onClick = onClick)
            .then(if (isDesktop) Modifier.onSecondaryPress { contextOpen = true } else Modifier)
            .semantics { selected = active }
            .padding(start = 12.dp, end = 4.dp, top = 8.dp, bottom = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier.size(36.dp).background(Theme[colors][if (active) accent else surface3], RoundedCornerShape(10.dp)),
            contentAlignment = Alignment.Center,
        ) {
            val initial = gateway.label.firstOrNull()?.takeIf { it.isLetter() }
            // A gateway known only by its address gets a server, not the first digit of its IP.
            if (initial == null) {
                UnstyledIcon(Lucide.Server, contentDescription = null, tint = Theme[colors][if (active) onAccent else textSecondary], modifier = Modifier.size(17.dp))
            } else {
                Text(
                    initial.uppercase(),
                    style = Theme[typography][body].copy(fontWeight = FontWeight.SemiBold),
                    color = Theme[colors][if (active) onAccent else textSecondary],
                )
            }
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    gateway.label,
                    style = Theme[typography][body].copy(fontWeight = FontWeight.SemiBold),
                    color = Theme[colors][text],
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                if (primary && showPrimary) {
                    Text(
                        stringResource(Res.string.gateways_primary),
                        style = Theme[typography][caption].copy(fontSize = 10.5.sp, fontWeight = FontWeight.SemiBold),
                        color = Theme[colors][textSecondary],
                        maxLines = 1,
                        modifier = Modifier.background(Theme[colors][surface3], CircleShape).padding(horizontal = 7.dp, vertical = 1.dp),
                    )
                }
            }
            val address = gateway.url.substringAfter("://").takeIf { gateway.name != null && it != gateway.label }
            if (address != null || !signedIn) {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (address != null) {
                        Text(
                            address,
                            style = Theme[typography][code].copy(fontSize = 11.5.sp),
                            color = Theme[colors][textTertiary],
                            // Two lines: a LAN name beside the buttons does not fit on one.
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                    }
                    if (!signedIn) {
                        Text(
                            stringResource(if (address != null) Res.string.gateways_signed_out_after else Res.string.gateways_signed_out),
                            style = Theme[typography][bodySmall].copy(fontSize = 12.sp),
                            color = Theme[colors][warning],
                            maxLines = 1,
                        )
                    }
                }
            }
            if (sameMachine.isNotEmpty()) {
                Text(
                    stringResource(Res.string.gateways_same_machine_as, sameMachine.joinToString(", ")),
                    style = Theme[typography][bodySmall].copy(fontSize = 12.sp),
                    color = Theme[colors][textTertiary],
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            // Which of its two addresses the socket is on right now, and which kind that is.
            if (connectedAt != null) {
                Text(
                    stringResource(Res.string.gateways_connected_at, connectedAt),
                    style = Theme[typography][caption].copy(fontSize = 11.5.sp),
                    color = Theme[colors][textSecondary],
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                // Through the parsed address: the socket's is normalised, the setting is as typed.
                val atHome = connectedAt == gateway.localGatewayUrl?.value
                Text(
                    stringResource(if (atHome) Res.string.gateways_via_home else Res.string.gateways_via_public),
                    style = Theme[typography][caption].copy(fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold),
                    color = Theme[colors][if (atHome) accentText else textTertiary],
                    maxLines = 1,
                    modifier = Modifier.padding(start = 12.dp),
                )
            }
        }
        // The row says it's the one in use as selected; the check stays silent.
        if (active) UnstyledIcon(Lucide.Check, contentDescription = null, tint = Theme[colors][accentText], modifier = Modifier.size(20.dp))
        DropdownMenu(
            expanded = menuOpen,
            onExpandedChange = { menuOpen = it },
            // A phone's sheet sits at the bottom of the screen, with no room below the row; a desktop's is centred.
            above = !isDesktop,
            items = {
                if (!primary) MenuAction(makePrimary, Lucide.Star, onClick = { menuOpen = false; onSetPrimary() })
                MenuAction(rename, Lucide.Pencil, onClick = { menuOpen = false; onRename() })
                onSameMachine?.let { MenuAction(sameMachineAs, Lucide.Network, onClick = { menuOpen = false; it() }) }
                if (clientCertificatesAvailable() && (!isDesktop || gateway.url.startsWith("https://"))) MenuAction(stringResource(Res.string.gateways_client_cert), Lucide.ShieldCheck, onClick = { menuOpen = false; onClientCert() })
                MenuAction(remove, Lucide.Trash2, onClick = { menuOpen = false; onRemove() })
            },
        ) {
            val moreFor = stringResource(Res.string.gateways_more_for, gateway.label)
            // 30dp rather than IconButton's 48dp box: that box was most of what read as a gap after the check, and
            // it came out of the address beside it.
            Box(
                Modifier.size(30.dp).clip(CircleShape).handCursor().clickable { menuOpen = true }
                    .semantics { contentDescription = moreFor },
                contentAlignment = Alignment.Center,
            ) {
                UnstyledIcon(Lucide.EllipsisVertical, contentDescription = null, tint = Theme[colors][textSecondary], modifier = Modifier.size(18.dp))
            }
        }
    }
}

@Composable
internal fun RenameGatewayDialog(gateway: SavedGateway?, onDismiss: () -> Unit, onRename: (SavedGateway, String) -> Unit) {
    var shown by remember { mutableStateOf(gateway) }
    if (gateway != null) shown = gateway
    val g = shown ?: return
    val name = rememberTextFieldState(g.name.orEmpty())
    val inputMode = LocalInputModeManager.current
    // On every open, so a cancelled edit doesn't come back.
    LaunchedEffect(gateway != null, g.url) { if (gateway != null) name.resetTo(g.name.orEmpty(), inputMode) }
    val submit = {
        onDismiss()
        onRename(g, name.text.toString())
    }
    Dialog(
        visible = gateway != null,
        onDismissRequest = onDismiss,
        title = stringResource(Res.string.gateways_rename_title),
        message = stringResource(Res.string.gateways_rename_detail),
        actions = {
            Button(stringResource(Res.string.common_cancel), onClick = onDismiss, variant = ButtonVariant.Ghost, size = ButtonSize.Small)
            Button(stringResource(Res.string.app_save), onClick = submit, size = ButtonSize.Small)
        },
    ) {
        TextField(
            state = name,
            placeholder = g.url.substringAfter("://"),
            autofocus = true,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
            onKeyboardAction = { submit() },
        )
    }
}

/**
 * The address [gateway] is reached at on its own network — a LAN or Tailnet name — typed in. Blank, or the same as
 * its public address, goes back to using the public one everywhere.
 */
@Composable
private fun HomeAddressDialog(gateway: SavedGateway?, onDismiss: () -> Unit, onSet: (SavedGateway, String?) -> Unit) {
    var shown by remember { mutableStateOf(gateway) }
    if (gateway != null) shown = gateway
    val g = shown ?: return
    val address = rememberTextFieldState(g.localUrl.orEmpty())
    val inputMode = LocalInputModeManager.current
    LaunchedEffect(gateway != null, g.url) { if (gateway != null) address.resetTo(g.localUrl.orEmpty(), inputMode) }
    val submit = {
        onDismiss()
        onSet(g, address.text.toString())
    }
    Dialog(
        visible = gateway != null,
        onDismissRequest = onDismiss,
        title = stringResource(Res.string.gateways_home_address_title),
        message = stringResource(Res.string.gateways_home_address_detail, g.url.substringAfter("://")),
        actions = {
            Button(stringResource(Res.string.common_cancel), onClick = onDismiss, variant = ButtonVariant.Ghost, size = ButtonSize.Small)
            Button(stringResource(Res.string.app_save), onClick = submit, size = ButtonSize.Small)
        },
    ) {
        TextField(
            state = address,
            placeholder = "http://hermes.lan",
            autofocus = true,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
            onKeyboardAction = { submit() },
        )
    }
}

@Composable
internal fun RemoveGatewayDialog(gateway: SavedGateway?, onDismiss: () -> Unit, onRemove: (SavedGateway) -> Unit) {
    var shown by remember { mutableStateOf(gateway) }
    if (gateway != null) shown = gateway
    val g = shown ?: return
    Dialog(
        visible = gateway != null,
        onDismissRequest = onDismiss,
        title = stringResource(Res.string.gateways_remove_title),
        message = stringResource(Res.string.gateways_remove_detail, g.label),
        actions = {
            Button(stringResource(Res.string.common_cancel), onClick = onDismiss, variant = ButtonVariant.Ghost, size = ButtonSize.Small)
            Button(stringResource(Res.string.common_remove), onClick = { onDismiss(); onRemove(g) }, variant = ButtonVariant.Danger, size = ButtonSize.Small)
        },
    )
}

/**
 * Which saved gateway [gateway] is the same machine as, from the [others] saved, or none; [partners] are the ones it
 * is already grouped with, ticked. The app moves between them when the one in use stops answering.
 */
@Composable
internal fun SameMachineDialog(
    gateway: SavedGateway?,
    others: List<SavedGateway>,
    partners: Set<String>,
    onDismiss: () -> Unit,
    onPick: (SavedGateway, SavedGateway?) -> Unit,
) {
    // Kept while the dialog fades out, so it doesn't empty first.
    var shown by remember { mutableStateOf(gateway) }
    var shownOthers by remember { mutableStateOf(others) }
    var shownPartners by remember { mutableStateOf(partners) }
    if (gateway != null) {
        shown = gateway
        shownOthers = others
        shownPartners = partners
    }
    val g = shown ?: return
    Dialog(
        visible = gateway != null,
        onDismissRequest = onDismiss,
        title = stringResource(Res.string.gateways_same_machine),
        message = stringResource(Res.string.gateways_same_machine_detail, g.label),
        actions = {
            Button(stringResource(Res.string.common_cancel), onClick = onDismiss, variant = ButtonVariant.Ghost, size = ButtonSize.Small)
        },
    ) {
        // Scrolls in a short landscape window without pushing the Cancel button out of sight.
        Column(Modifier.fillMaxWidth().weight(1f, fill = false).heightIn(max = 240.dp).verticalScrollWithBar()) {
            MachineOption(stringResource(Res.string.gateways_same_machine_none), selected = shownPartners.isEmpty()) { onPick(g, null) }
            shownOthers.forEach { other ->
                MachineOption(other.label, selected = other.url in shownPartners) { onPick(g, other) }
            }
        }
    }
}

@Composable
private fun MachineOption(label: String, selected: Boolean, onClick: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = if (isDesktop) 36.dp else 48.dp)
            .clip(RoundedCornerShape(Theme[radii][radiusLarge]))
            .handCursor()
            .selectable(selected = selected, role = Role.RadioButton, onClick = onClick)
            .padding(horizontal = 8.dp, vertical = if (isDesktop) 7.dp else 10.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            label,
            style = Theme[typography][body],
            color = Theme[colors][if (selected) accentText else text],
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        if (selected) UnstyledIcon(Lucide.Check, contentDescription = null, tint = Theme[colors][accentText], modifier = Modifier.size(16.dp))
    }
}

/**
 * The client certificate to present to [gateway], for proxies that ask for one (`ssl_verify_client`).
 * Android picks a system identity; secure Linux builds import it for this gateway's TLS hostname.
 */
@Composable
private fun ClientCertDialog(gateway: SavedGateway?, onDismiss: () -> Unit, onSet: (SavedGateway, String?) -> Unit) {
    var shown by remember { mutableStateOf(gateway) }
    if (gateway != null) shown = gateway
    val g = shown ?: return
    val parsed = GatewayUrl.parseOrNull(g.url)
    val current by rememberUpdatedState(gateway)
    val picker = key(g.url, gateway != null) {
        val host = parsed?.takeIf { !isDesktop || it.value.startsWith("https://") }?.host
        rememberClientCertPicker(host, parsed?.port ?: -1, onPicked = { alias ->
            if (alias != null && current?.url == g.url) {
                onDismiss()
                onSet(g, alias)
            }
        })
    }
    Dialog(
        visible = gateway != null,
        onDismissRequest = onDismiss,
        title = stringResource(Res.string.gateways_client_cert),
        message = stringResource(if (isDesktop) Res.string.gateways_client_cert_detail_desktop else Res.string.gateways_client_cert_detail, g.label),
        actions = {
            Button(stringResource(Res.string.common_cancel), onClick = onDismiss, variant = ButtonVariant.Ghost, size = ButtonSize.Small)
            Button(stringResource(if (g.clientCertAlias == null) Res.string.gateways_pick else Res.string.gateways_change), onClick = picker::pick, size = ButtonSize.Small)
        },
    ) {
        val alias = g.clientCertAlias
        if (alias != null) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Text(
                    alias,
                    style = Theme[typography][code].copy(fontSize = 11.5.sp),
                    color = Theme[colors][textSecondary],
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                Button(stringResource(if (isDesktop) Res.string.client_cert_clear_selection else Res.string.gateways_clear), onClick = { onDismiss(); onSet(g, null) }, variant = ButtonVariant.Ghost, size = ButtonSize.Small)
            }
        }
    }
}
