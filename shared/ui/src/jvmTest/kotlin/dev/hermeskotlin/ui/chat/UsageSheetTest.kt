package dev.hermeskotlin.ui.chat

import androidx.compose.runtime.*
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.v2.runDesktopComposeUiTest
import androidx.compose.ui.graphics.toAwtImage
import com.composeunstyled.theme.ColorScheme
import dev.hermeskotlin.core.models.SubscriptionUsage
import dev.hermeskotlin.core.models.SubscriptionWindow
import dev.hermeskotlin.designsystem.HermesTheme
import dev.hermeskotlin.ui.sessions.SubscriptionUsageView
import java.io.File
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalTestApi::class)
class UsageSheetTest {
    @Test
    fun unknownProviderUsesGatewayNameAndMissingNameUsesSlug() = runDesktopComposeUiTest(width = 500, height = 780) {
        val wire = """{"providers":[
            {"slug":"new-quota-provider","name":"Acme Quotas","usage":{"windows":[{"label":"Daily","used_percent":20}]}},
            {"slug":"slug-fallback","usage":{"windows":[{"label":"Weekly","used_percent":30}]}},
            {"slug":"no-windows","name":"No allowances","usage":{"windows":[]}}
        ]}"""
        val usage = dev.hermeskotlin.core.models.ModelCatalog.parse(
            kotlinx.serialization.json.Json.parseToJsonElement(wire) as kotlinx.serialization.json.JsonObject).subscriptions
        setContent { HermesTheme(ColorScheme.Light) { SubscriptionUsageView(usage, "Demo data", {}, {}) } }
        onNodeWithText("Acme Quotas").assertExists()
        onNodeWithText("slug-fallback").assertExists()
        onNodeWithText("No allowances").assertDoesNotExist()
        onNodeWithText("Codex").assertDoesNotExist()
        onNodeWithText("Claude").assertDoesNotExist()
        onNodeWithText("Try again").assertDoesNotExist()
        onNodeWithContentDescription("Try again").assertDoesNotExist()
    }

    @Test
    fun successfulEmptyHasNoRetryOrRefreshInstruction() = runDesktopComposeUiTest(width = 500, height = 780) {
        setContent { HermesTheme(ColorScheme.Light) { SubscriptionUsageView(emptyList(), "Demo data", {}, {}) } }
        onNodeWithText("No quota windows available").assertExists()
        onNodeWithText("Only providers with valid quota windows are listed.").assertExists()
        onNodeWithText("Try again").assertDoesNotExist()
        onNodeWithContentDescription("Try again").assertDoesNotExist()
    }

    @Test
    fun onlyErrorOffersRetryAndItsActionReturnsToLoading() = runDesktopComposeUiTest(width = 500, height = 780) {
        var subscriptions by mutableStateOf<List<SubscriptionUsage>?>(null)
        var error by mutableStateOf<String?>(null)
        var retries = 0
        setContent {
            HermesTheme(ColorScheme.Light) {
                SubscriptionUsageView(subscriptions, "Demo data", {}, { retries++; error = null }, error = error)
            }
        }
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
        onNodeWithText("Try again").assertDoesNotExist()
        runOnIdle {
            subscriptions = listOf(SubscriptionUsage("provider", listOf(SubscriptionWindow("Weekly", 20.0)), name = "Provider"))
            error = "late failure"
        }
        onNodeWithText("Provider").assertExists()
        onNodeWithText("Try again").assertDoesNotExist()
        onNodeWithText("Couldn’t load").assertDoesNotExist()
    }

    @Test
    fun perChatUsageKeepsStatsAndLegacyCreditsWithoutSubscriptions() = runDesktopComposeUiTest(width = 500, height = 780) {
        setContent {
            HermesTheme(ColorScheme.Light) {
                UsageSheetView(true, UsageSheetState(totals = dev.hermeskotlin.core.sessions.SessionTotals(inputTokens = 42), limits = listOf("Legacy credits")), null, {})
            }
        }
        onNodeWithText("42", useUnmergedTree = true).assertExists()
        onNodeWithText("Legacy credits").assertExists()
        onNodeWithText("Subscription usage").assertDoesNotExist()
        onNodeWithText("Codex").assertDoesNotExist()
        onNodeWithText("Claude").assertDoesNotExist()
    }

    @Test
    fun pooledAccountsDoNotBecomeOneProviderPercentage() = runDesktopComposeUiTest(width = 360, height = 780) {
        setContent {
            HermesTheme(ColorScheme.Light) {
                SubscriptionUsageView(listOf(
                    SubscriptionUsage("openai-codex", name = "Codex", accounts = listOf(
                        dev.hermeskotlin.core.models.SubscriptionAccount("Work", listOf(SubscriptionWindow("Weekly", 20.0))),
                        dev.hermeskotlin.core.models.SubscriptionAccount("", emptyList()),
                    )),
                ), "Demo data", {}, {})
            }
        }
        onNodeWithText("Subscription usage").assertExists()
        onNodeWithText("Work").assertExists()
        onNodeWithText("Account 2").assertExists()
        onNodeWithText("80.0% remaining · 20.0% used").assertExists()
        onNodeWithText("Unavailable").assertExists()
    }

    @Test
    fun independentSubscriptionsAtPhoneWidth() {
        for (theme in listOf(ColorScheme.Light, ColorScheme.Dark)) {
            runDesktopComposeUiTest(width = 360, height = 780) {
                val claude = listOf(
                    SubscriptionWindow("Current session", 10.0, 1798761600000L),
                    SubscriptionWindow("Current week", 80.0),
                )
                setContent {
                    HermesTheme(theme) {
                        SubscriptionUsageView(listOf(
                            SubscriptionUsage("openai-codex", listOf(
                                SubscriptionWindow("Session", 25.0, 1798761600000L), SubscriptionWindow("Weekly", 40.0),
                            ), name = "Codex"),
                            SubscriptionUsage("anthropic", claude, name = "Claude"),
                        ), "Demo data", {}, {})
                    }
                }
                onNodeWithText("Codex").assertExists()
                onNodeWithText("Claude").assertExists()
                onNodeWithText("75.0% remaining · 25.0% used").assertExists()
                onNodeWithText("90.0% remaining · 10.0% used").assertExists()
                onNodeWithText("20.0% remaining · 80.0% used").assertExists()
                System.getenv("KYLLENE_USAGE_CAPTURE")?.let { dir ->
                    File(dir).mkdirs()
                    ImageIO.write(onNode(isRoot() and hasAnyDescendant(hasText("Claude"))).captureToImage().toAwtImage(), "png", File(dir, "usage-$theme.png"))
                }
                onAllNodesWithText("Resets ", substring = true).assertCountEquals(2)
                onNodeWithText("(local time)", substring = true).assertDoesNotExist()
            }
        }
    }
}
