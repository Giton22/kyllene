package dev.hermeskotlin.ui.backup

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.composeunstyled.Text
import com.composeunstyled.theme.Theme
import dev.hermeskotlin.core.backup.GatewayBackupEntry
import dev.hermeskotlin.designsystem.accent
import dev.hermeskotlin.designsystem.bodySmall
import dev.hermeskotlin.designsystem.colors
import dev.hermeskotlin.designsystem.components.Button
import dev.hermeskotlin.designsystem.components.ButtonSize
import dev.hermeskotlin.designsystem.components.ButtonVariant
import dev.hermeskotlin.designsystem.radii
import dev.hermeskotlin.designsystem.radiusMedium
import dev.hermeskotlin.designsystem.text
import dev.hermeskotlin.designsystem.typography
import dev.hermeskotlin.ui.resources.*
import org.jetbrains.compose.resources.stringResource

/** The backup found on the gateway just signed in to, with what its card's two answers do; [entry] null: none. */
class BackupOfferCard(val entry: GatewayBackupEntry?, val onRestore: () -> Unit = {}, val onDismiss: () -> Unit = {})

val LocalBackupOffer = compositionLocalOf { BackupOfferCard(null) }

/**
 * A card saying, once after a sign-in, that the gateway holds a backup from another device: Restore opens its
 * preview, Not now leaves it. Drawn as the update and support cards beside it are.
 */
@Composable
fun BackupOfferBanner(modifier: Modifier = Modifier) {
    val offer = LocalBackupOffer.current
    val entry = offer.entry ?: return
    val shape = RoundedCornerShape(Theme[radii][radiusMedium])
    val tint = Theme[colors][accent]
    Column(
        modifier
            .fillMaxWidth()
            .border(1.dp, tint.copy(alpha = 0.4f), shape)
            .background(tint.copy(alpha = 0.08f), shape)
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        val day = backupDay(entry.madeAtMillis())
        Text(
            if (day.isEmpty()) stringResource(Res.string.backup_offer_undated, entry.deviceLabel())
            else stringResource(Res.string.backup_offer, entry.deviceLabel(), day),
            style = Theme[typography][bodySmall],
            color = Theme[colors][text],
        )
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(stringResource(Res.string.backup_restore), onClick = offer.onRestore, size = ButtonSize.Small)
            Button(stringResource(Res.string.common_not_now), onClick = offer.onDismiss, size = ButtonSize.Small, variant = ButtonVariant.Ghost)
        }
    }
}
