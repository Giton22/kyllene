package dev.hermeskotlin.ui.chat

import androidx.compose.runtime.*
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.v2.runDesktopComposeUiTest
import com.composeunstyled.theme.ColorScheme
import dev.hermeskotlin.core.models.SubscriptionAccount
import dev.hermeskotlin.core.models.SubscriptionUsage
import dev.hermeskotlin.core.models.SubscriptionWindow
import dev.hermeskotlin.designsystem.HermesTheme
import dev.hermeskotlin.ui.sessions.SubscriptionUsageView
import dev.hermeskotlin.ui.LocalAppLocale
import dev.hermeskotlin.ui.applyAppLanguage
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Clock
import kotlin.time.Instant
import java.time.LocalDate
import java.time.ZoneId

@OptIn(ExperimentalTestApi::class)
class SubscriptionUsageViewTest {
    private fun ComposeUiTest.themed(theme: ColorScheme = ColorScheme.Light, content: @Composable () -> Unit) =
        setContent { HermesTheme(theme, content = content) }

    @Test
    fun unknownProviderUsesGatewayNameAndMissingNameUsesSlug() = runDesktopComposeUiTest(width = 500, height = 780) {
        val window = SubscriptionWindow("Daily", 20.0)
        val usage = listOf(SubscriptionUsage("new-quota-provider", listOf(window), name = "Acme Quotas"),
            SubscriptionUsage("slug-fallback", listOf(window)))
        themed { SubscriptionUsageView(usage, "Demo data", {}, {}) }
        onNodeWithText("Acme Quotas").assertExists()
        onNodeWithText("slug-fallback").assertExists()
    }

    @Test
    fun onlyErrorOffersRetryAndItsActionReturnsToLoading() = runDesktopComposeUiTest(width = 500, height = 780) {
        var subscriptions by mutableStateOf<List<SubscriptionUsage>?>(null)
        var error by mutableStateOf<String?>(null)
        var retries = 0
        themed { SubscriptionUsageView(subscriptions, "Demo data", {}, { retries++; error = null }, error = error) }
        onNodeWithText("Try again").assertDoesNotExist()
        onNodeWithContentDescription("Try again").assertDoesNotExist()
        runOnIdle { error = "offline" }
        onNodeWithText("Couldn’t load").assertExists()
        onNodeWithText("Try again").performClick()
        runOnIdle { assertEquals(1, retries) }
        onNodeWithText("Try again").assertDoesNotExist()
        onNodeWithText("Couldn’t load").assertDoesNotExist()
        runOnIdle { subscriptions = emptyList() }
        onNodeWithText("No quota windows available").assertExists()
        onNodeWithText("Only providers with valid quota windows are listed.").assertExists()
        onNodeWithText("Try again").assertDoesNotExist()
        onNodeWithContentDescription("Try again").assertDoesNotExist()
        runOnIdle {
            subscriptions = listOf(SubscriptionUsage("provider", listOf(SubscriptionWindow("Weekly", 20.0)), name = "Provider"))
            error = "late failure"
        }
        onNodeWithText("Provider").assertExists()
        onNodeWithText("Try again").assertDoesNotExist()
        onNodeWithContentDescription("Try again").assertDoesNotExist()
        onNodeWithText("Couldn’t load").assertDoesNotExist()
    }

    @Test
    fun pooledAccountsDoNotBecomeOneProviderPercentage() = runDesktopComposeUiTest(width = 360, height = 780) {
        val reset = Instant.parse("2099-01-02T00:00:00Z").toEpochMilliseconds()
        val accounts = listOf(SubscriptionAccount("Work", listOf(SubscriptionWindow("Weekly", 20.0)),
            limited = true, resetsAtMillis = reset),
            SubscriptionAccount("", emptyList()))
        val usage = listOf(SubscriptionUsage("openai-codex", name = "Codex", accounts = accounts))
        themed { SubscriptionUsageView(usage, "Demo data", {}, {}) }
        for (text in listOf("Subscription usage", "Work", "Account 2", "Account limited", "80.0% remaining · 20.0% used", "Unavailable")) {
            onNodeWithText(text).assertExists()
        }
        onNodeWithText("Resets ", substring = true).assertExists()
    }

    @Test
    fun roundedPercentagesAreComplementaryAndLocalized() = runDesktopComposeUiTest(width = 360, height = 780) {
        val usage = listOf(SubscriptionUsage("provider", listOf(SubscriptionWindow("Weekly", 33.35))))
        try {
            themed {
                CompositionLocalProvider(LocalAppLocale provides "de") { SubscriptionUsageView(usage, null, {}, {}) }
            }
            onNodeWithText("66,6% verbleibend · 33,4% verbraucht").assertExists()
        } finally {
            applyAppLanguage(null)
        }
    }

    @Test
    fun resetLabelFollowsTheInjectedClockAcrossMidnightAndExpires() = runDesktopComposeUiTest(width = 360, height = 780) {
        val midnight = LocalDate.of(2099, 1, 2).atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()
        var now = midnight - 1000
        val clock = object : Clock { override fun now() = Instant.fromEpochMilliseconds(now) }
        val usage = listOf(SubscriptionUsage("provider", listOf(SubscriptionWindow("Weekly", 25.0, midnight + 2000))))
        themed { SubscriptionUsageView(usage, null, {}, {}, clock = clock) }
        onNodeWithText("Resets tomorrow at", substring = true).assertExists()
        runOnIdle { now = midnight }
        mainClock.advanceTimeBy(1000)
        onNodeWithText("Resets at", substring = true).assertExists()
        runOnIdle { now = midnight + 2000 }
        mainClock.advanceTimeBy(2000)
        onNodeWithText("Unavailable").assertExists()
    }

    @Test
    fun independentSubscriptionsAtPhoneWidth() {
        val usage = listOf(
            SubscriptionUsage("openai-codex", listOf(
                SubscriptionWindow("Session", 25.0, 4070908800000L), SubscriptionWindow("Weekly", 40.0),
            ), name = "Codex"),
            SubscriptionUsage("anthropic", listOf(
                SubscriptionWindow("Current session", 10.0, 4070908800000L), SubscriptionWindow("Current week", 80.0),
            ), name = "Claude"),
        )
        for (theme in listOf(ColorScheme.Light, ColorScheme.Dark)) {
            runDesktopComposeUiTest(width = 360, height = 780) {
                themed(theme) { SubscriptionUsageView(usage, "Demo data", {}, {}) }
                for (name in listOf("Codex", "Claude")) onNodeWithText(name).assertExists()
                for (used in listOf(25.0, 10.0, 80.0)) onNodeWithText("${100 - used}% remaining · $used% used").assertExists()
                onAllNodesWithText("Resets ", substring = true).assertCountEquals(2)
            }
        }
    }
}
