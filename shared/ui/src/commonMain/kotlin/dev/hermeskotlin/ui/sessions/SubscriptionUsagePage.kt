package dev.hermeskotlin.ui.sessions

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.composables.icons.lucide.Lucide
import com.composables.icons.lucide.RefreshCw
import com.composables.icons.lucide.ChartPie
import com.composables.icons.lucide.CloudOff
import dev.hermeskotlin.ui.components.EmptyState
import dev.hermeskotlin.ui.components.resetTime
import dev.hermeskotlin.ui.components.uses24HourClock
import com.composeunstyled.Text
import com.composeunstyled.theme.Theme
import dev.hermeskotlin.core.connection.ConnectionState
import dev.hermeskotlin.core.connection.GatewayConnection
import dev.hermeskotlin.core.gateway.SavedGateway
import dev.hermeskotlin.core.models.ModelsApi
import dev.hermeskotlin.core.models.SubscriptionUsage
import dev.hermeskotlin.designsystem.*
import dev.hermeskotlin.designsystem.components.Button
import dev.hermeskotlin.designsystem.components.ButtonVariant
import dev.hermeskotlin.designsystem.components.Skeleton
import dev.hermeskotlin.designsystem.components.verticalScrollWithBar
import dev.hermeskotlin.ui.gateways.savedLabel
import dev.hermeskotlin.ui.resources.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import org.jetbrains.compose.resources.stringResource
import org.koin.compose.koinInject
import kotlin.math.roundToLong
import kotlin.time.Clock

/** Profile subscription allowances, independent of any chat. The stock endpoint supplies cached windows. */
@Composable
internal fun SubscriptionUsagePage(
    gateway: SavedGateway, profile: String?, onBack: () -> Unit,
    models: ModelsApi = koinInject(), connection: GatewayConnection = koinInject(),
    clock: Clock = Clock.System,
) {
    var revision by remember { mutableIntStateOf(0) }
    var subscriptions by remember(gateway, profile, models) { mutableStateOf(Loadable<SubscriptionUsage>()) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val state by connection.state.collectAsStateWithLifecycle()
    val connected = (state as? ConnectionState.Connected)?.takeIf { it.gateway == gateway.gatewayUrl }
    LaunchedEffect(gateway, profile, models, lifecycle, connected, revision) {
        subscriptions = subscriptions.copy(error = null)
        pollSubscriptionUsage(lifecycle, subscriptions.items, { models.subscriptions(connected, profile) },
            onError = { subscriptions = subscriptions.copy(error = it) }) { subscriptions = Loadable(items = it) }
    }
    SubscriptionUsageView(subscriptions.items, gateway.savedLabel(), onBack, onRetry = {
        if (subscriptions.error != null) {
            subscriptions = subscriptions.copy(error = null)
            revision++
        }
    }, error = subscriptions.error, clock = clock)
}

/** Cached reads only, serialized while visible; a failed refresh keeps the last answer. */
internal suspend fun pollSubscriptionUsage(
    lifecycle: Lifecycle,
    previous: List<SubscriptionUsage>?,
    load: suspend () -> List<SubscriptionUsage>,
    onError: (String) -> Unit = {},
    onLoaded: (List<SubscriptionUsage>) -> Unit,
) {
    var latest = previous
    lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
        while (currentCoroutineContext().isActive) {
            val loaded = try {
                load()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                if (latest == null) onError(e.message.orEmpty())
                null
            }
            currentCoroutineContext().ensureActive()
            if (loaded != null) {
                latest = loaded
                onLoaded(loaded)
            }
            delay(120_000)
        }
    }
}

@Composable
internal fun SubscriptionUsageView(
    subscriptions: List<SubscriptionUsage>?, place: String?, onBack: () -> Unit, onRetry: () -> Unit,
    error: String? = null, clock: Clock = Clock.System,
) {
    Column(Modifier.fillMaxSize()) {
        SubpageHeader(stringResource(Res.string.chat_usage_subscription_cached), onBack, subtitle = place)
        if (subscriptions == null && error != null) {
            EmptyState(Lucide.CloudOff, stringResource(Res.string.sessions_couldnt_load), error, error = true) {
                Button(stringResource(Res.string.sessions_try_again), onClick = onRetry, variant = ButtonVariant.Secondary, leadingIcon = Lucide.RefreshCw)
            }
        } else if (subscriptions == null) {
            val loading = stringResource(Res.string.app_loading)
            val headingHeight = with(LocalDensity.current) { Theme[typography][label].lineHeight.toDp() }
            val labelHeight = with(LocalDensity.current) { Theme[typography][bodySmall].lineHeight.toDp() }
            val valueHeight = with(LocalDensity.current) { Theme[typography][code].lineHeight.toDp() }
            Column(
                Modifier.weight(1f).fillMaxWidth().verticalScrollWithBar().padding(20.dp)
                    .semantics(mergeDescendants = true) { contentDescription = loading },
                verticalArrangement = Arrangement.spacedBy(24.dp),
            ) {
                repeat(2) {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Skeleton(Modifier.fillMaxWidth(0.3f).height(headingHeight))
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            repeat(2) {
                                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    Skeleton(Modifier.fillMaxWidth(0.32f).height(labelHeight))
                                    Skeleton(Modifier.fillMaxWidth(0.75f).height(valueHeight))
                                    Skeleton(Modifier.fillMaxWidth().height(6.dp), CircleShape)
                                    Skeleton(Modifier.fillMaxWidth(0.55f).height(labelHeight))
                                }
                            }
                        }
                    }
                }
            }
        } else if (subscriptions.isEmpty()) {
            EmptyState(Lucide.ChartPie, stringResource(Res.string.sessions_subscription_empty), stringResource(Res.string.sessions_subscription_empty_detail))
        } else {
            Column(Modifier.weight(1f).fillMaxWidth().verticalScrollWithBar().padding(20.dp), verticalArrangement = Arrangement.spacedBy(24.dp)) {
                subscriptions.forEach { Subscription(it, clock) }
            }
        }
    }
}

@Composable
private fun Subscription(usage: SubscriptionUsage, clock: Clock) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(usage.name, style = Theme[typography][label],
            color = Theme[colors][text], modifier = Modifier.semantics { heading() })
        val accounts = usage.accounts
        if (accounts == null) SubscriptionWindows(usage.windows, clock)
        else if (accounts.isEmpty()) SubscriptionUnavailable()
        else accounts.forEachIndexed { index, account ->
            Text(account.label.ifBlank { stringResource(Res.string.chat_usage_subscription_account, (index + 1).toString()) },
                style = Theme[typography][bodySmall], color = Theme[colors][textSecondary])
            SubscriptionWindows(account.windows, clock)
        }
    }
}

@Composable
private fun SubscriptionWindows(windows: List<dev.hermeskotlin.core.models.SubscriptionWindow>, clock: Clock) {
    val use24Hour = uses24HourClock()
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (windows.isEmpty()) SubscriptionUnavailable()
        windows.forEach { window ->
            Column(verticalArrangement = Arrangement.spacedBy(4.dp), modifier = Modifier.semantics(mergeDescendants = true) { }) row@{
                Text(window.label, style = Theme[typography][bodySmall], color = Theme[colors][textSecondary])
                val reset = window.resetsAtMillis
                if (reset != null && quotaExpired(reset, clock)) {
                    SubscriptionUnavailable()
                    return@row
                }
                Text(stringResource(Res.string.chat_usage_subscription_percent,
                    ((window.remainingPercent * 10).roundToLong() / 10.0).toString(),
                    ((window.usedPercent * 10).roundToLong() / 10.0).toString()),
                    style = Theme[typography][code], color = Theme[colors][text])
                Box(Modifier.fillMaxWidth().height(6.dp).clip(CircleShape).background(Theme[colors][surface3])) {
                    Box(Modifier.fillMaxWidth((window.usedPercent / 100).toFloat()).fillMaxHeight().background(Theme[colors][accent]))
                }
                if (reset != null) {
                    Text(resetTime(reset, use24Hour), style = Theme[typography][bodySmall], color = Theme[colors][textTertiary])
                }
            }
        }
    }
}

@Composable
private fun SubscriptionUnavailable() {
    Text(stringResource(Res.string.chat_usage_subscription_unavailable), style = Theme[typography][bodySmall], color = Theme[colors][textTertiary])
}

@Composable
private fun quotaExpired(reset: Long, clock: Clock): Boolean {
    // ponytail: the rendered deadline runs independently of the gateway poll.
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var expired by remember(reset, clock) { mutableStateOf(false) }
    LaunchedEffect(reset, clock, lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (!expired) {
                val remaining = reset - clock.now().toEpochMilliseconds()
                if (remaining <= 0) expired = true else delay(remaining)
            }
        }
    }
    return expired || reset <= clock.now().toEpochMilliseconds()
}
