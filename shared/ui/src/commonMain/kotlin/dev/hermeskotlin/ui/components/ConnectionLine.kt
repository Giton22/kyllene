package dev.hermeskotlin.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.unit.dp
import com.composeunstyled.Text
import com.composeunstyled.theme.Theme
import dev.hermeskotlin.core.connection.ConnectionState
import dev.hermeskotlin.core.gateway.GatewayUrl
import dev.hermeskotlin.core.network.redactedError
import dev.hermeskotlin.designsystem.bodySmall
import dev.hermeskotlin.designsystem.colors
import dev.hermeskotlin.designsystem.components.Status
import dev.hermeskotlin.designsystem.components.StatusDot
import dev.hermeskotlin.designsystem.textSecondary
import dev.hermeskotlin.designsystem.typography
import dev.hermeskotlin.ui.CopyableOnDesktop
import dev.hermeskotlin.ui.connect.checkNoteText
import dev.hermeskotlin.ui.inbox.text
import dev.hermeskotlin.ui.resources.*
import org.jetbrains.compose.resources.stringResource
import kotlin.time.Clock
import kotlinx.coroutines.delay

/**
 * Live-connection indicator. [detailed] adds why it failed under the dot, naming [gateway]'s host, and what to try
 * about it.
 */
@Composable
fun ConnectionLine(state: ConnectionState, gateway: GatewayUrl? = null, detailed: Boolean = false) {
    val (failure, reason) = when (state) {
        is ConnectionState.Reconnecting -> state.failure to state.reason
        is ConnectionState.Failed -> state.failure to state.reason
        else -> null to null
    }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        when (state) {
            ConnectionState.Idle -> StatusDot(Status.Neutral, stringResource(Res.string.app_not_connected))
            is ConnectionState.Connecting ->
                StatusDot(Status.Warning, stringResource(if (state.attempt > 1) Res.string.app_reconnecting else Res.string.voice_connecting))
            is ConnectionState.Connected -> StatusDot(Status.Ok, stringResource(Res.string.app_connected))
            is ConnectionState.Reconnecting -> {
                val seconds by produceState(secondsUntil(state.retryAtMillis), state.retryAtMillis) {
                    while (true) {
                        value = secondsUntil(state.retryAtMillis)
                        delay(500)
                    }
                }
                StatusDot(Status.Warning, stringResource(Res.string.app_offline_retrying, seconds.toInt()))
            }
            ConnectionState.SessionExpired -> StatusDot(Status.Error, stringResource(Res.string.app_session_expired))
            is ConnectionState.Failed -> StatusDot(Status.Error, stringResource(Res.string.app_connection_refused))
        }
        if (detailed && failure != null && reason != null) {
            val said = gateway?.let { failureWords(failure, it.host) }?.text() ?: redactedError(reason)
            CopyableOnDesktop { Text(said, style = Theme[typography][bodySmall], color = Theme[colors][textSecondary]) }
            gateway?.let { fixHint(failure, it) }?.let { hint ->
                Text(checkNoteText(hint), style = Theme[typography][bodySmall], color = Theme[colors][textSecondary])
            }
        }
    }
}

private fun secondsUntil(epochMillis: Long) =
    ((epochMillis - Clock.System.now().toEpochMilliseconds()).coerceAtLeast(0) + 999) / 1000
