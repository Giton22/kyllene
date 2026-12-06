package dev.hermeskotlin.ui.gateways

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalAccessibilityManager
import androidx.compose.ui.unit.dp
import com.composables.icons.lucide.ArrowLeftRight
import com.composables.icons.lucide.Lucide
import dev.hermeskotlin.designsystem.components.Toast
import dev.hermeskotlin.ui.FailoverNotice
import dev.hermeskotlin.ui.resources.*
import dev.hermeskotlin.ui.sessions.MaxToastWidth
import kotlinx.coroutines.delay
import org.jetbrains.compose.resources.stringResource

/**
 * "Couldn't reach Tailnet. Switched to Home Wi-Fi." after the app moved to another address for the same machine. It
 * spans the bottom of the screen as the archive's Undo toast does and goes after a few seconds, or the time the
 * user's accessibility settings ask for; with a screen reader on, it stays until it's closed.
 */
@Composable
internal fun FailoverToast(notice: FailoverNotice?, onDismiss: () -> Unit) {
    // Kept while the toast fades out, so its text doesn't vanish first.
    var shown by remember { mutableStateOf(notice) }
    if (notice != null) shown = notice
    val accessibility = LocalAccessibilityManager.current
    val timeout = remember(accessibility) {
        accessibility?.calculateRecommendedTimeoutMillis(FAILOVER_MILLIS, containsIcons = true, containsText = true) ?: FAILOVER_MILLIS
    }
    LaunchedEffect(notice, timeout) {
        if (notice == null || timeout == Long.MAX_VALUE) return@LaunchedEffect
        delay(timeout)
        onDismiss()
    }
    Box(
        Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing).padding(14.dp),
        contentAlignment = Alignment.BottomCenter,
    ) {
        AnimatedVisibility(
            visible = notice != null,
            enter = fadeIn() + slideInVertically { it / 2 },
            exit = fadeOut() + slideOutVertically { it / 2 },
        ) {
            shown?.let {
                Toast(
                    stringResource(Res.string.gateways_failed_over, it.from, it.to),
                    modifier = Modifier.widthIn(max = MaxToastWidth).fillMaxWidth(),
                    icon = Lucide.ArrowLeftRight,
                    // It goes by itself, unless a screen reader keeps it until it's closed.
                    onDismiss = onDismiss.takeIf { timeout == Long.MAX_VALUE },
                )
            }
        }
    }
}

private const val FAILOVER_MILLIS = 6_000L
