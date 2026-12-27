package dev.hermeskotlin.ui.chat

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.runComposeUiTest
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.composeunstyled.theme.ColorScheme
import dev.hermeskotlin.core.chat.SendOutcome
import dev.hermeskotlin.core.chat.AgentScreen
import dev.hermeskotlin.core.chat.SHOW_UI_TOOL
import dev.hermeskotlin.core.chat.ScreenView
import dev.hermeskotlin.core.chat.ToolActivity
import dev.hermeskotlin.core.phone.AgentScreens
import dev.hermeskotlin.designsystem.HermesTheme
import dev.hermeskotlin.ui.DesktopWeb
import kotlinx.coroutines.CompletableDeferred
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.koin.compose.KoinIsolatedContext
import org.koin.dsl.koinApplication
import org.koin.dsl.module
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** A card's taps on the way to the agent: kept while it opens, and only on a card that takes them. */
@OptIn(ExperimentalTestApi::class)
class AgentScreenLateTapTest {
    private val screen = AgentScreen(listOf("""{"createSurface":{"surfaceId":"pick"}}"""), setOf("pick"), wait = true)
    private val tap = buildJsonObject { put("event", "right"); put("surface_id", "pick") }

    /** The browser card's side: what it was last told about taps, and the way a tap goes back. */
    private class Browser : DesktopWeb {
        var takesTaps by mutableStateOf<Boolean?>(null)
        var answer: ((String, JsonElement) -> Unit)? = null

        @Composable
        override fun AgentCard(
            draftKey: String,
            revision: String,
            screen: AgentScreen,
            takesTaps: Boolean,
            validateOnly: Boolean,
            modifier: Modifier,
            onRendered: (Set<String>) -> Unit,
            onAnswer: (String, JsonElement) -> Unit,
            onFailure: () -> Unit,
        ) {
            this.takesTaps = takesTaps
            answer = onAnswer
            LaunchedEffect(revision, validateOnly) { onRendered(screen.surfaceIds) }
        }

        @Composable
        override fun Widget(
            document: String,
            name: String,
            modifier: Modifier,
            keepsWheel: (String?, Boolean) -> Boolean,
            onTitle: (String?) -> Unit,
            onFailure: (String) -> Unit,
        ) = Unit

        @Composable
        override fun PluginPage(url: String, gateway: String, title: String, onClose: () -> Unit) = Unit
    }

    private fun recordAnswers(sent: MutableList<String>): (String, (SendOutcome) -> Unit) -> Unit = { text, done ->
        sent += text
        done(SendOutcome.Sent)
    }

    @Test
    fun aTapWhileTheScreenOpensReachesTheCallOnceItWaits() = runComposeUiTest {
        val owner = object : LifecycleOwner {
            override val lifecycle = LifecycleRegistry.createUnsafe(this)
        }
        val call = ToolActivity("choose", SHOW_UI_TOOL, running = true, agentScreen = screen)
        val registry = AgentScreens()
        val browser = Browser()
        val koin = koinApplication { modules(module { single { registry }; single<DesktopWeb> { browser } }) }
        val sent = mutableListOf<String>()
        var asked by mutableStateOf(false)
        val result = CompletableDeferred<Result<JsonElement>>()

        setContent {
            KoinIsolatedContext(koin) {
                HermesTheme(ColorScheme.Light) {
                    CompositionLocalProvider(
                        LocalLifecycleOwner provides owner,
                        LocalAgentScreenChat provides "chat",
                        LocalAgentScreenSend provides recordAnswers(sent),
                    ) {
                        CompositionLocalProvider(LocalAgentScreens provides rememberAgentScreenContext()) {
                            LaunchedEffect(Unit) { owner.lifecycle.currentState = Lifecycle.State.STARTED }
                            // The call's request comes after the card is drawn.
                            if (asked) {
                                LaunchedEffect(Unit) {
                                    result.complete(runCatching { registry.await(screen, "chat", callId = call.id) })
                                }
                            }
                            AgentScreenCard(ScreenView(call, call, screen), open = true)
                        }
                    }
                }
            }
        }

        waitUntil { browser.takesTaps == true }
        browser.answer!!("pick", tap)
        waitForIdle()
        // Kept: one tap a card, so the screen takes no more meanwhile.
        assertEquals(false, browser.takesTaps)
        asked = true
        waitUntil(timeoutMillis = 5_000) { result.isCompleted }
        assertEquals(tap, result.await().getOrThrow())
        assertTrue(sent.isEmpty())
    }

    @Test
    fun aTapKeptForACallThatNeverWaitedGoesAsTheNextMessage() = runComposeUiTest {
        var call by mutableStateOf(ToolActivity("choose", SHOW_UI_TOOL, running = true, agentScreen = screen))
        val browser = Browser()
        val koin = koinApplication { modules(module { single { AgentScreens() }; single<DesktopWeb> { browser } }) }
        val sent = mutableListOf<String>()

        setContent {
            KoinIsolatedContext(koin) {
                HermesTheme(ColorScheme.Light) {
                    CompositionLocalProvider(LocalAgentScreenChat provides "chat", LocalAgentScreenSend provides recordAnswers(sent)) {
                        CompositionLocalProvider(LocalAgentScreens provides rememberAgentScreenContext()) {
                            AgentScreenCard(ScreenView(call, call, screen), open = true)
                        }
                    }
                }
            }
        }

        waitUntil { browser.takesTaps == true }
        browser.answer!!("pick", tap)
        waitForIdle()
        assertTrue(sent.isEmpty())
        // The phone never showed it in time, so the call came back unanswered.
        call = call.copy(running = false, failed = true, output = AgentScreens.NOT_SHOWN)
        waitUntil { sent.isNotEmpty() }
        assertEquals(listOf(screenTapMessage(tap)), sent)
        waitForIdle()
        assertEquals(false, browser.takesTaps)
    }

    @Test
    fun aKeptTapIsDroppedWhenTheCallWasAnsweredElsewhereOrTheChatMovedOn() {
        listOf("answered elsewhere", "moved on", "stopped").forEach { case ->
            runComposeUiTest {
                var call by mutableStateOf(ToolActivity("choose", SHOW_UI_TOOL, running = true, agentScreen = screen))
                var open by mutableStateOf(true)
                val browser = Browser()
                val koin = koinApplication { modules(module { single { AgentScreens() }; single<DesktopWeb> { browser } }) }
                val sent = mutableListOf<String>()

                setContent {
                    KoinIsolatedContext(koin) {
                        HermesTheme(ColorScheme.Light) {
                            CompositionLocalProvider(LocalAgentScreenChat provides "chat", LocalAgentScreenSend provides recordAnswers(sent)) {
                                CompositionLocalProvider(LocalAgentScreens provides rememberAgentScreenContext()) {
                                    AgentScreenCard(ScreenView(call, call, screen), open = open)
                                }
                            }
                        }
                    }
                }

                waitUntil { browser.takesTaps == true }
                browser.answer!!("pick", tap)
                waitForIdle()
                if (case == "answered elsewhere") {
                    call = call.copy(running = false, output = """{"event":"left","surface_id":"pick"}""")
                } else if (case == "moved on") {
                    open = false
                    waitForIdle()
                    call = call.copy(running = false, failed = true, output = AgentScreens.NOT_SHOWN)
                } else {
                    // The user pressed Stop: the call ends unanswered, and the tap mustn't start a new turn.
                    call = call.copy(running = false)
                }
                waitForIdle()
                assertTrue(sent.isEmpty(), case)
                // A stopped card is still open: it takes a tap again, as the user's next message.
                assertEquals(case == "stopped", browser.takesTaps, case)
            }
        }
    }

    @Test
    fun aClosedCardTakesNoTapsAndSaysNothingOfThem() = runComposeUiTest {
        var open by mutableStateOf(true)
        val call = ToolActivity("choose", SHOW_UI_TOOL, agentScreen = screen.copy(wait = false), output = """{"shown":true}""")
        val browser = Browser()
        val koin = koinApplication { modules(module { single { AgentScreens() }; single<DesktopWeb> { browser } }) }
        val sent = mutableListOf<String>()
        var settle: ((SendOutcome) -> Unit)? = null

        setContent {
            KoinIsolatedContext(koin) {
                HermesTheme(ColorScheme.Light) {
                    CompositionLocalProvider(
                        LocalAgentScreenChat provides "chat",
                        LocalAgentScreenSend provides { text, done ->
                            sent += text
                            settle = done
                        },
                    ) {
                        CompositionLocalProvider(LocalAgentScreens provides rememberAgentScreenContext()) {
                            AgentScreenCard(ScreenView(call, call, call.agentScreen!!), open = open)
                        }
                    }
                }
            }
        }

        waitUntil { browser.takesTaps == true }
        open = false
        waitUntil { browser.takesTaps == false }
        browser.answer!!("pick", tap)
        waitForIdle()
        assertTrue(sent.isEmpty())
        open = true
        waitUntil { browser.takesTaps == true }
        browser.answer!!("pick", tap)
        browser.answer!!("pick", tap)
        waitForIdle()
        assertEquals(listOf(screenTapMessage(tap)), sent)
        assertFalse(browser.takesTaps == true)
        runOnIdle { settle?.invoke(SendOutcome.NotSent) }
        waitUntil { browser.takesTaps == true }
        browser.answer!!("pick", tap)
        waitForIdle()
        assertEquals(List(2) { screenTapMessage(tap) }, sent)
        runOnIdle { settle?.invoke(SendOutcome.Unsettled) }
        assertFalse(browser.takesTaps == true)
    }
}
