package dev.hermeskotlin.ui.sessions

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.composables.icons.lucide.Lucide
import com.composables.icons.lucide.RefreshCw
import com.composables.icons.lucide.ChartColumn
import dev.hermeskotlin.ui.components.EmptyState
import dev.hermeskotlin.ui.components.resetTime
import dev.hermeskotlin.ui.components.uses24HourClock
import com.composeunstyled.Text
import com.composeunstyled.theme.Theme
import dev.hermeskotlin.core.gateway.SavedGateway
import dev.hermeskotlin.core.models.ModelCatalog
import dev.hermeskotlin.core.models.ModelsApi
import dev.hermeskotlin.core.models.SubscriptionUsage
import dev.hermeskotlin.designsystem.*
import dev.hermeskotlin.designsystem.components.IconButton
import dev.hermeskotlin.designsystem.components.Spinner
import dev.hermeskotlin.designsystem.components.verticalScrollWithBar
import dev.hermeskotlin.ui.gateways.savedLabel
import dev.hermeskotlin.ui.resources.*
import kotlinx.coroutines.CancellationException
import org.jetbrains.compose.resources.stringResource
import org.koin.compose.koinInject
import kotlin.math.roundToLong

/** Profile subscription allowances, independent of any chat. The stock endpoint supplies cached windows. */
@Composable
internal fun SubscriptionUsagePage(gateway: SavedGateway, profile: String?, onBack: () -> Unit, models: ModelsApi = koinInject()) {
    var revision by remember { mutableIntStateOf(0) }
    var subscriptions by remember(gateway, profile) { mutableStateOf<List<SubscriptionUsage>?>(null) }
    LaunchedEffect(gateway, profile, revision) {
        subscriptions = null
        subscriptions = try {
            models.options(profile = profile).subscriptions
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            ModelCatalog.parse(null).subscriptions
        }
    }
    SubscriptionUsageView(subscriptions, gateway.savedLabel(), onBack, onRefresh = { revision++ })
}

@Composable
internal fun SubscriptionUsageView(subscriptions: List<SubscriptionUsage>?, place: String?, onBack: () -> Unit, onRefresh: () -> Unit) {
    Column(Modifier.fillMaxSize()) {
        SubpageHeader(stringResource(Res.string.chat_usage_subscription_cached), onBack, subtitle = place) {
            IconButton(Lucide.RefreshCw, stringResource(Res.string.sessions_try_again), onClick = onRefresh)
        }
        if (subscriptions == null) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { Spinner() }
        } else if (subscriptions.isEmpty()) {
            EmptyState(Lucide.ChartColumn, stringResource(Res.string.sessions_subscription_empty), stringResource(Res.string.sessions_subscription_empty_detail))
        } else {
            Column(Modifier.weight(1f).fillMaxWidth().verticalScrollWithBar().padding(20.dp), verticalArrangement = Arrangement.spacedBy(24.dp)) {
                subscriptions.forEach { Subscription(it) }
            }
        }
    }
}

@Composable
private fun Subscription(usage: SubscriptionUsage) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(usage.name, style = Theme[typography][label],
            color = Theme[colors][text], modifier = Modifier.semantics { heading() })
        val accounts = usage.accounts
        if (accounts == null) SubscriptionWindows(usage.windows)
        else if (accounts.isEmpty()) SubscriptionWindows(emptyList())
        else accounts.forEachIndexed { index, account ->
            Text(account.label.ifBlank { stringResource(Res.string.chat_usage_subscription_account, (index + 1).toString()) },
                style = Theme[typography][bodySmall], color = Theme[colors][textSecondary])
            SubscriptionWindows(account.windows)
        }
    }
}

@Composable
private fun SubscriptionWindows(windows: List<dev.hermeskotlin.core.models.SubscriptionWindow>) {
    val use24Hour = uses24HourClock()
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (windows.isEmpty()) {
            Text(stringResource(Res.string.chat_usage_subscription_unavailable), style = Theme[typography][bodySmall], color = Theme[colors][textTertiary])
        }
        windows.forEach { window ->
            Column(verticalArrangement = Arrangement.spacedBy(4.dp), modifier = Modifier.semantics(mergeDescendants = true) { }) {
                Text(window.label, style = Theme[typography][bodySmall], color = Theme[colors][textSecondary])
                Text(stringResource(Res.string.chat_usage_subscription_percent,
                    ((window.remainingPercent * 10).roundToLong() / 10.0).toString(),
                    ((window.usedPercent * 10).roundToLong() / 10.0).toString()),
                    style = Theme[typography][code], color = Theme[colors][text])
                Box(Modifier.fillMaxWidth().height(6.dp).clip(CircleShape).background(Theme[colors][surface3])) {
                    Box(Modifier.fillMaxWidth((window.usedPercent / 100).toFloat()).fillMaxHeight().background(Theme[colors][accent]))
                }
                window.resetsAtMillis?.let { reset ->
                    Text(resetTime(reset, use24Hour), style = Theme[typography][bodySmall], color = Theme[colors][textTertiary])
                }
            }
        }
    }
}
