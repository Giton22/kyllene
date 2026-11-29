package dev.hermeskotlin.desktop.web

import kotlin.test.Test
import kotlin.test.assertTrue

class AgentCardStyleTest {

    @Test
    fun aCardThatTakesNoClicksLooksIt() {
        // screen.js makes the card inert whenever it takes no clicks.
        val rule = AGENT_CARD_STYLE.lines().single { it.trim().startsWith("main[inert]") }
        assertTrue("grayscale" in rule && "opacity" in rule, rule)
    }
}
