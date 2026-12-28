package dev.hermeskotlin.ui.sessions

import androidx.compose.ui.test.*
import com.composeunstyled.theme.ColorScheme
import dev.hermeskotlin.core.bots.Bot
import dev.hermeskotlin.designsystem.AccentPalette
import dev.hermeskotlin.designsystem.hermesTheme
import dev.hermeskotlin.ui.bots.BotActions
import dev.hermeskotlin.ui.bots.BotsRoster
import dev.hermeskotlin.ui.bots.BotsUiState
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalTestApi::class)
class BotBrowseMenuTest {
    @Test
    fun rightClickBrowsesTheSelectedBot() = runComposeUiTest {
        val bots = listOf(Bot("writer", displayName = "Writer"), Bot("planner", displayName = "Planner"))
        var browsed: Bot? = null
        setContent {
            hermesTheme(AccentPalette.Blue)(ColorScheme.Dark) {
                BotsRoster(
                    state = BotsUiState(bots = bots, loading = false),
                    avatars = emptyMap(), selectedId = null, selectedRunning = false, nowSeconds = 0.0,
                    actions = object : BotActions by PreviewBotActions {
                        override fun browse(bot: Bot) { browsed = bot }
                    },
                    onRetry = {}, onDismissNotice = {},
                )
            }
        }
        onNodeWithText("Planner").performMouseInput { rightClick(center) }
        onNodeWithText("Browse sessions").performClick()
        assertEquals(bots.last(), browsed)
    }
}
