package dev.hermeskotlin.ui.sessions

import android.content.ComponentName
import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewModelScope
import com.composeunstyled.theme.ColorScheme
import dev.hermeskotlin.core.bots.Bot
import dev.hermeskotlin.core.bots.BotSession
import dev.hermeskotlin.core.chat.Waiting
import dev.hermeskotlin.core.gateway.GatewayRepository
import dev.hermeskotlin.core.gateway.SavedGateway
import dev.hermeskotlin.core.insights.InsightsApi
import dev.hermeskotlin.core.network.ApiResult
import dev.hermeskotlin.core.sessions.SessionPage
import dev.hermeskotlin.core.sessions.SessionSummary
import dev.hermeskotlin.core.network.createHttpClient
import dev.hermeskotlin.core.profiles.Profile
import dev.hermeskotlin.core.storage.InMemoryKeyValueStore
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.headersOf
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import dev.hermeskotlin.designsystem.HermesTheme
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.rules.TestRule
import org.junit.runner.Description
import org.junit.runner.RunWith
import org.junit.runners.model.Statement
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import com.composeunstyled.Text
import dev.hermeskotlin.ui.bots.BotActions
import dev.hermeskotlin.ui.bots.BotsRoster
import dev.hermeskotlin.ui.bots.BotsUiState
import dev.hermeskotlin.ui.bots.NeedsYou
import dev.hermeskotlin.ui.chat.SessionsButton

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w360dp-h640dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SidebarHeaderTest {
    private val composeRule = createAndroidComposeRule<ComponentActivity>()

    // The library has no manifest declaring the activity that hosts the menu.
    @get:Rule
    val rules: TestRule = RuleChain.outerRule(RegisterHostActivity()).around(composeRule)

    @Test
    fun yellowNeedsYouCounterOffersMarkAllReadOnLongPress() {
        var marked = 0
        val filters = mutableListOf<AttentionFilter>()
        composeRule.setContent {
            HermesTheme(ColorScheme.Light) {
                MobileContextRow(
                    projects = emptyList(), selectedProject = null, onSelectProject = {}, onNewProject = null,
                    onProjectOptions = { _, _ -> }, attentionFilter = AttentionFilter.All,
                    runningCount = 0, needsAttentionCount = 2, onSelectAttention = { filters += it },
                    onMarkAllRead = { marked++ },
                )
            }
        }
        val counter = composeRule.onNode(hasClickAction())
        counter.performTouchInput { longClick() }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Mark all read").assertIsDisplayed()
        assertTrue(filters.isEmpty())
        assertEquals(0, marked)
        composeRule.onNodeWithText("Cancel").performClick()
        composeRule.waitForIdle()
        assertEquals(0, marked)
        counter.performTouchInput { longClick() }
        composeRule.onNodeWithText("Mark all read").performClick()
        composeRule.waitForIdle()
        assertEquals(1, marked)
        counter.performTouchInput { click() }
        composeRule.waitForIdle()
        assertEquals(listOf(AttentionFilter.NeedsAttention), filters)
    }

    @Test
    fun sessionsLongPressAsksToMarkRepliesOrGoesToTheNextRequest() {
        val badge = mutableStateOf(SessionsBadge()) // An unread reply from before launch is not news.
        val actions = mutableListOf<String>()
        composeRule.setContent {
            HermesTheme(ColorScheme.Light) {
                SessionsButton(badge.value, { actions += "open" }, { actions += "next" },
                    if (badge.value.waiting == 0) ({ actions += "confirm" }) else null)
            }
        }
        val button = composeRule.onNode(hasClickAction())
        button.performTouchInput { longClick() }
        composeRule.waitForIdle()
        assertEquals(listOf("confirm"), actions)
        badge.value = SessionsBadge(waiting = 1)
        composeRule.waitForIdle()
        button.performTouchInput { longClick() }
        button.performTouchInput { click() }
        composeRule.waitForIdle()
        assertEquals(listOf("confirm", "next", "open"), actions)
    }

    private var picked: Profile? = null
    private var accountOpened = 0
    private var menuOpened = 0

    private fun show(profiles: List<Profile>, active: String? = profiles.firstOrNull()?.name, gateway: String = "homelab", scheme: ColorScheme = ColorScheme.Light) {
        composeRule.setContent {
            HermesTheme(scheme) {
                MainHeader(
                    gatewayLabel = gateway,
                    connection = null,
                    onAccount = { accountOpened++ },
                    onSettings = {},
                    onSearch = {},
                    profiles = profiles,
                    activeProfile = active,
                    onProfile = { picked = it },
                    onOpenMenu = { menuOpened++ },
                )
            }
        }
        settle()
    }

    private val three = listOf(Profile("default", isDefault = true), Profile("research", displayName = "Research"), Profile("writing", displayName = "Writing"))

    @Test
    fun insightsRefreshesTheBoundGatewayLabelWithoutReloadingTheReport() {
        val gateway = SavedGateway("https://fixture.example")
        val other = SavedGateway("https://other.example", name = "Other")
        val gateways = GatewayRepository(InMemoryKeyValueStore())
        runBlocking {
            gateways.save(gateway)
            gateways.save(other)
        }
        val requests = AtomicInteger()
        val client = createHttpClient(MockEngine {
            requests.incrementAndGet()
            respond("{}", headers = headersOf(HttpHeaders.ContentType, "application/json"))
        })
        val model = InsightsViewModel(InsightsApi(client))
        startKoin { modules(module { single { gateways } }) }
        try {
            composeRule.setContent {
                HermesTheme(ColorScheme.Light) {
                    InsightsPage(gateway, null, {}, {}, model)
                }
            }
            composeRule.waitUntil(5_000) { model.state.value.report != null }
            composeRule.onNodeWithText("fixture.example", substring = true).assertExists()
            val initialRequests = requests.get()

            runBlocking { gateways.rename(other.url, "Renamed other gateway") }
            composeRule.onNodeWithText("fixture.example", substring = true).assertExists()
            runBlocking { gateways.rename(gateway.url, "Homelab") }

            composeRule.onNodeWithText("Homelab", substring = true).assertExists()
            composeRule.onNodeWithText("fixture.example", substring = true).assertDoesNotExist()
            assertEquals(initialRequests, requests.get())
        } finally {
            model.viewModelScope.cancel()
            client.close()
            stopKoin()
        }
    }

    @Test
    fun withProfilesTheHeaderOpensThemAndAPickSwitches() {
        show(three)
        composeRule.onNodeWithText("· default").assertIsDisplayed()
        composeRule.onNodeWithText("Kyllene").performClick()
        settle()
        assertEquals(1, menuOpened)
        assertEquals(0, accountOpened)
        composeRule.onNodeWithText("Writing").assertIsDisplayed().performClick()
        settle()
        assertEquals("writing", picked?.name)
        // The pick closes the menu.
        composeRule.onNodeWithText("Research").assertDoesNotExist()
    }

    @Test
    fun theActiveProfileIsNotPickedAgain() {
        show(three, active = "research", scheme = ColorScheme.Dark)
        composeRule.onNodeWithText("Kyllene").performClick()
        settle()
        composeRule.onAllNodesWithText("Research").filterToOne(hasClickAction()).performClick()
        settle()
        assertNull(picked)
    }

    @Test
    fun theMenuReachesTheAccountSheet() {
        show(three)
        composeRule.onNodeWithText("Kyllene").performClick()
        settle()
        composeRule.onNodeWithText("Account and gateways").performClick()
        assertEquals(1, accountOpened)
    }

    @Test
    fun withOneProfileTheHeaderOpensTheAccountSheet() {
        show(listOf(Profile("default", isDefault = true)))
        composeRule.onNodeWithText("· default").assertDoesNotExist()
        composeRule.onNodeWithText("Kyllene").performClick()
        settle()
        assertEquals(1, accountOpened)
        assertEquals(0, menuOpened)
    }

    @Test
    fun aLongProfileNameLeavesTheGatewayInSight() {
        show(listOf(Profile("default", isDefault = true), Profile("long", displayName = "A research assistant for the whole household")), active = "long")
        composeRule.onNodeWithText("homelab").assertIsDisplayed()
        composeRule.onNodeWithText("· A research assistant for the whole household").assertIsDisplayed()
    }

    @Test
    fun theRosterDrawsItsTopAboveTheBots() {
        // The sidebar's page buttons when it has no Chats / Bots switch, so the Bots side still reaches the pages.
        composeRule.setContent {
            HermesTheme(ColorScheme.Dark) {
                BotsRoster(
                    state = BotsUiState(loading = false),
                    avatars = emptyMap(),
                    selectedId = null,
                    selectedRunning = false,
                    nowSeconds = 0.0,
                    actions = PreviewBotActions,
                    onRetry = {},
                    onDismissNotice = {},
                    top = { Text("Page buttons") },
                )
            }
        }
        settle()
        val top = composeRule.onNodeWithText("Page buttons").assertIsDisplayed().getUnclippedBoundsInRoot()
        val bots = composeRule.onNodeWithText("No bots on this gateway yet.").getUnclippedBoundsInRoot()
        assertTrue(top.bottom <= bots.top, "top ${top.bottom}, bots ${bots.top}")
    }

    @Test
    fun botsUseSingleColumnRowsAndOpenChatFromTheCompactNeedsYouRow() {
        val research = Bot("research", displayName = "Research")
        val writing = Bot("writing", displayName = "Writing")
        var opened: Bot? = null
        composeRule.setContent {
            HermesTheme(ColorScheme.Dark) {
                BotsRoster(
                    state = BotsUiState(bots = listOf(research, writing), loading = false),
                    avatars = emptyMap(),
                    selectedId = null,
                    selectedRunning = false,
                    nowSeconds = 0.0,
                    actions = object : BotActions by PreviewBotActions {
                        override fun open(bot: Bot) { opened = bot }
                    },
                    onRetry = {},
                    onDismissNotice = {},
                    needsYou = listOf(NeedsYou.Answer(research, Waiting.Approval)),
                )
            }
        }
        settle()
        val first = composeRule.onNodeWithText("Research").getUnclippedBoundsInRoot()
        val second = composeRule.onNodeWithText("Writing").getUnclippedBoundsInRoot()
        assertTrue(first.bottom <= second.top, "The next bot should be on its own row")

        val needsYou = composeRule.onNodeWithText("Research needs you").assertIsDisplayed()
        val alertBounds = needsYou.getUnclippedBoundsInRoot()
        assertTrue(alertBounds.bottom - alertBounds.top <= 52.dp, "The alert should fit one compact row")
        needsYou.performClick()
        assertEquals(research, opened)
    }

    @Test
    fun botWithoutRecentSessionStillOffersBrowse() {
        composeRule.setContent {
            HermesTheme(ColorScheme.Dark) {
                BotsRoster(
                    state = BotsUiState(bots = listOf(Bot("research", displayName = "Research")), loading = false),
                    avatars = emptyMap(), selectedId = null, selectedRunning = false, nowSeconds = 0.0,
                    actions = PreviewBotActions, onRetry = {}, onDismissNotice = {},
                )
            }
        }
        settle()
        composeRule.onNodeWithText("Research").performTouchInput { longClick() }
        settle()
        composeRule.onNodeWithText("Browse sessions").assertIsDisplayed()
        composeRule.onNodeWithText("Open recent session").assertDoesNotExist()
    }

    @Test
    fun browsingKeepsBotChatPinnedAndRetriesTheSamePageWithoutLosingChats() {
        var opened = ""
        val offsets = mutableListOf<Int>()
        val chat = SessionSummary("chat", title = "Garden ideas", source = "desktop")
        val job = SessionSummary("job", title = "Daily report", source = "cron")
        composeRule.setContent {
            HermesTheme(ColorScheme.Light) {
                BotSessions(
                    bot = Bot("research"), selectedId = null, notice = null,
                    load = { offset ->
                        offsets += offset
                        when (offsets.size) {
                            1 -> ApiResult.Success(SessionPage(listOf(chat), total = 2, limit = 1))
                            2 -> ApiResult.Unavailable("Offline")
                            else -> ApiResult.Success(SessionPage(listOf(job, chat), total = 2, limit = 1, offset = 1))
                        }
                    },
                    onBack = {}, onOpenBot = { opened = "canonical" },
                    onOpen = { id, _ -> opened = id }, onExpired = {},
                )
            }
        }
        settle()
        composeRule.onNodeWithText("Garden ideas").performClick()
        assertEquals("chat", opened)
        composeRule.onNodeWithText("Load more").performClick()
        settle()
        composeRule.onNodeWithText("Garden ideas").assertIsDisplayed()
        composeRule.onNodeWithText("Retry").performClick()
        settle()
        assertEquals(listOf(0, 1, 1), offsets)
        composeRule.onNodeWithText("Daily report").assertDoesNotExist()
        composeRule.onNodeWithText("Background").performClick()
        settle()
        composeRule.onNodeWithText("Garden ideas").assertDoesNotExist()
        composeRule.onNodeWithText("Daily report").performClick()
        assertEquals("job", opened)
        composeRule.onNodeWithText("Bot Chat").performClick()
        assertEquals("canonical", opened)
        composeRule.onNodeWithText("All").performClick()
        settle()
        composeRule.onNodeWithText("Garden ideas").assertIsDisplayed()
        composeRule.onNodeWithText("Daily report").assertIsDisplayed()
    }

    @Test
    fun aNewBotChatReloadsArchivedHistoryAndOpeningBlocksASecondChoice() {
        val root = mutableStateOf("original")
        val pending = mutableStateOf(false)
        composeRule.setContent {
            HermesTheme(ColorScheme.Dark) {
                val bot = Bot("research", canonicalSession = BotSession(id = root.value))
                BotSessions(
                    bot = bot, selectedId = null, notice = null, opening = pending.value,
                    load = {
                        val previous = SessionSummary("original", "Yesterday", source = "desktop", archived = true)
                        val rows = if (bot.canonicalSession?.id == "original") emptyList() else listOf(previous)
                        ApiResult.Success(SessionPage(rows))
                    },
                    onBack = {}, onOpenBot = { pending.value = true }, onOpen = { _, _ -> }, onExpired = {},
                )
            }
        }
        settle()
        composeRule.onNodeWithText("Yesterday").assertDoesNotExist()
        root.value = "replacement"
        settle()
        composeRule.onNodeWithText("Yesterday").assertIsDisplayed()
        composeRule.onNodeWithText("Bot Chat").performClick()
        settle()
        composeRule.onNodeWithText("Yesterday").assertIsNotEnabled()
    }

    private fun settle() {
        composeRule.waitForIdle()
        composeRule.mainClock.advanceTimeBy(2000)
        composeRule.waitForIdle()
    }

    private class RegisterHostActivity : TestRule {
        override fun apply(base: Statement, description: Description): Statement = object : Statement() {
            override fun evaluate() {
                val app = RuntimeEnvironment.getApplication()
                Shadows.shadowOf(app.packageManager).addActivityIfNotPresent(
                    ComponentName(app.packageName, ComponentActivity::class.java.name),
                )
                base.evaluate()
            }
        }
    }
}
