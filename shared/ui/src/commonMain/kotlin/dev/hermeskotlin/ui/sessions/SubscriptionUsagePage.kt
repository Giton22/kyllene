package dev.hermeskotlin.ui.sessions

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.intl.Locale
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
import dev.hermeskotlin.ui.components.ListSkeleton
import dev.hermeskotlin.ui.components.resetTime
import dev.hermeskotlin.ui.components.uses24HourClock
import com.composeunstyled.Text
import com.composeunstyled.theme.Theme
import dev.hermeskotlin.core.connection.ConnectionState
import dev.hermeskotlin.core.connection.GatewayConnection
import dev.hermeskotlin.core.gateway.SavedGateway
import dev.hermeskotlin.core.models.ModelsApi
import dev.hermeskotlin.core.models.SubscriptionUsage
import dev.hermeskotlin.core.models.SubscriptionWindow
import dev.hermeskotlin.designsystem.*
import dev.hermeskotlin.designsystem.components.Button
import dev.hermeskotlin.designsystem.components.ButtonVariant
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
import kotlin.math.roundToInt
import kotlin.time.Clock

/** Profile subscription allowances, independent of any chat. The stock endpoint supplies cached windows. */
@Composable
internal fun SubscriptionUsagePage(
    gateway: SavedGateway, profile: String?, visible: Boolean, onBack: () -> Unit,
    models: ModelsApi = koinInject(), connection: GatewayConnection = koinInject(),
    clock: Clock = Clock.System,
) {
    var revision by remember { mutableIntStateOf(0) }
    var subscriptions by remember(gateway, profile, models) { mutableStateOf(Loadable<SubscriptionUsage>()) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val state by connection.state.collectAsStateWithLifecycle()
    val connected = (state as? ConnectionState.Connected)?.takeIf { it.gateway == gateway.gatewayUrl }
    LaunchedEffect(gateway, profile, models, lifecycle, connected, revision, visible) {
        if (!visible) return@LaunchedEffect
        subscriptions = subscriptions.copy(error = null)
        pollSubscriptionUsage(lifecycle, subscriptions.items, { models.subscriptions(connected, profile) },
            onError = { subscriptions = subscriptions.copy(error = it) }) { subscriptions = Loadable(items = it) }
    }
    SubscriptionUsageView(subscriptions.items, gateway.savedLabel(), onBack, onRetry = {
        if (subscriptions.error != null) {
            subscriptions = subscriptions.copy(error = null)
            revision++
        }
    }, error = subscriptions.error, clock = clock, visible = visible)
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
    error: String? = null, clock: Clock = Clock.System, visible: Boolean = true,
) {
    Column(Modifier.fillMaxSize()) {
        SubpageHeader(stringResource(Res.string.chat_usage_subscription_cached), onBack, subtitle = place)
        if (subscriptions == null && error != null) {
            EmptyState(Lucide.CloudOff, stringResource(Res.string.sessions_couldnt_load), error, error = true) {
                Button(stringResource(Res.string.sessions_try_again), onClick = onRetry, variant = ButtonVariant.Secondary, leadingIcon = Lucide.RefreshCw)
            }
        } else if (subscriptions == null) {
            ListSkeleton()
        } else if (subscriptions.isEmpty()) {
            EmptyState(Lucide.ChartPie, stringResource(Res.string.sessions_subscription_empty), stringResource(Res.string.sessions_subscription_empty_detail))
        } else {
            Column(Modifier.weight(1f).fillMaxWidth().verticalScrollWithBar().padding(20.dp), verticalArrangement = Arrangement.spacedBy(24.dp)) {
                val now = subscriptionNow(subscriptions, clock, visible)
                val use24Hour = uses24HourClock()
                val locale = Locale.current.toLanguageTag()
                subscriptions.forEach { Subscription(it, now, use24Hour, locale) }
            }
        }
    }
}

@Composable
private fun Subscription(usage: SubscriptionUsage, now: Long, use24Hour: Boolean, locale: String) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(usage.name, style = Theme[typography][label],
            color = Theme[colors][text], modifier = Modifier.semantics { heading() })
        val accounts = usage.accounts
        if (accounts == null) SubscriptionWindows(usage.windows, now, use24Hour, locale)
        else accounts.forEachIndexed { index, account ->
            Text(account.label.ifBlank { stringResource(Res.string.chat_usage_subscription_account, (index + 1).toString()) },
                style = Theme[typography][bodySmall], color = Theme[colors][textSecondary])
            if (account.limited) {
                Text(stringResource(Res.string.chat_usage_subscription_limited),
                    style = Theme[typography][bodySmall], color = Theme[colors][textSecondary])
                account.resetsAtMillis?.takeIf { it > now }?.let { SubscriptionReset(it, now, use24Hour) }
            }
            SubscriptionWindows(account.windows, now, use24Hour, locale)
        }
    }
}

@Composable
private fun SubscriptionWindows(windows: List<SubscriptionWindow>, now: Long, use24Hour: Boolean, locale: String) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (windows.isEmpty()) SubscriptionUnavailable()
        windows.forEach { window ->
            Column(verticalArrangement = Arrangement.spacedBy(4.dp), modifier = Modifier.semantics(mergeDescendants = true) { }) row@{
                Text(window.label, style = Theme[typography][bodySmall], color = Theme[colors][textSecondary])
                val reset = window.resetsAtMillis
                if (reset != null && reset <= now) {
                    SubscriptionUnavailable()
                    return@row
                }
                val usedTenths = (window.usedPercent * 10).roundToInt()
                Text(stringResource(Res.string.chat_usage_subscription_percent,
                    quotaPercent(1000 - usedTenths, locale), quotaPercent(usedTenths, locale)),
                    style = Theme[typography][code], color = Theme[colors][text])
                Box(Modifier.fillMaxWidth().height(6.dp).clip(CircleShape).background(Theme[colors][surface3])) {
                    Box(Modifier.fillMaxWidth((window.usedPercent / 100).toFloat()).fillMaxHeight().background(Theme[colors][accent]))
                }
                if (reset != null) SubscriptionReset(reset, now, use24Hour)
            }
        }
    }
}

@Composable
private fun SubscriptionReset(reset: Long, now: Long, use24Hour: Boolean) {
    Text(resetTime(reset, use24Hour, now), style = Theme[typography][bodySmall], color = Theme[colors][textTertiary])
}

internal expect fun quotaPercent(tenths: Int, locale: String): String

@Composable
private fun SubscriptionUnavailable() {
    Text(stringResource(Res.string.chat_usage_subscription_unavailable), style = Theme[typography][bodySmall], color = Theme[colors][textTertiary])
}

@Composable
private fun subscriptionNow(subscriptions: List<SubscriptionUsage>, clock: Clock, visible: Boolean): Long {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val resets = remember(subscriptions) {
        buildList {
            for (usage in subscriptions) {
                usage.windows.mapNotNullTo(this) { it.resetsAtMillis }
                for (account in usage.accounts.orEmpty()) {
                    if (account.limited) account.resetsAtMillis?.let { add(it) }
                    account.windows.mapNotNullTo(this) { it.resetsAtMillis }
                }
            }
        }.sorted()
    }
    var now by remember(clock, resets, visible) { mutableLongStateOf(clock.now().toEpochMilliseconds()) }
    LaunchedEffect(clock, resets, lifecycle, visible) {
        if (!visible || resets.isEmpty()) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (currentCoroutineContext().isActive) {
                val sampled = clock.now().toEpochMilliseconds()
                now = sampled
                // ponytail: wake at minute boundaries (including midnight) or at an earlier quota deadline.
                val nextMinute = 60_000 - sampled.mod(60_000L)
                val nextReset = resets.firstOrNull { it > sampled && it <= sampled + nextMinute }
                delay(nextReset?.minus(sampled) ?: nextMinute)
            }
        }
    }
    return now
}
