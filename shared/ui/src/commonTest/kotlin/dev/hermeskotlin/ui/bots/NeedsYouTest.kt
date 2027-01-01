package dev.hermeskotlin.ui.bots

import dev.hermeskotlin.core.bots.Bot
import dev.hermeskotlin.ui.inbox.Words
import dev.hermeskotlin.ui.inbox.words
import dev.hermeskotlin.ui.resources.*
import dev.hermeskotlin.core.bots.BotProblem
import dev.hermeskotlin.core.bots.BotSession
import dev.hermeskotlin.core.bots.BotTrouble
import dev.hermeskotlin.core.chat.Waiting
import dev.hermeskotlin.core.cron.CronJob
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class NeedsYouTest {

    private fun bot(name: String, chat: String? = null, resolved: String? = null) =
        Bot(name = name, canonicalSession = chat?.let { BotSession(id = it, resolvedId = resolved) })

    private val quota = BotTrouble(BotProblem.Quota, "402", BotTrouble.Source.Turn)
    private val brief = CronJob(id = "j1", name = "[bot:scout] Brief", lastStatus = "error")

    @Test
    fun aBotHeldUpOnAnAnswerComesFirstAndEachBotOnce() {
        val scribe = bot("scribe", chat = "c1")
        val scout = bot("scout", chat = "c2")
        val keeper = bot("keeper", chat = "c3")

        val items = needsYou(
            bots = listOf(scout, keeper, scribe),
            waiting = mapOf("c1" to Waiting.Approval),
            troubles = mapOf("scribe" to quota, "keeper" to quota),
            routines = mapOf("scout" to brief),
        )

        assertEquals(listOf("scribe", "keeper", "scout"), items.map { it.bot.name })
        // Waiting outranks the bot's own trouble.
        assertIs<NeedsYou.Answer>(items[0])
        assertEquals(Words.Raw("Needs approval"), items[0].reason)
        assertEquals(words(Res.string.bots_routine_failed, "Brief"), items[2].reason)
    }

    @Test
    fun aChatMovedOnByCompressionIsStillTheBots() {
        val scribe = bot("scribe", chat = "root", resolved = "tip")

        val items = needsYou(listOf(scribe), waiting = mapOf("tip" to Waiting.Question), troubles = emptyMap(), routines = emptyMap())

        assertEquals(Waiting.Question, (items.single() as NeedsYou.Answer).waiting)
    }

    @Test
    fun nothingNeededIsNothingShown() {
        assertTrue(needsYou(listOf(bot("scribe", chat = "c1")), mapOf("other" to Waiting.Approval), emptyMap(), emptyMap()).isEmpty())
    }

    @Test
    fun runningBotsMatchesOnlyCanonicalBotChats() {
        val scribe = bot("scribe", chat = "root", resolved = "tip")
        val ops = bot("ops", chat = "c2")
        val idleWithBusyRegularChat = Bot(
            name = "cadence",
            canonicalSession = BotSession(id = "c3"),
            lastSession = BotSession(id = "regular-1"),
        )
        val noBotChatWithBusyRegularChat = Bot(
            name = "scout",
            lastSession = BotSession(id = "regular-2"),
        )

        val active = runningBots(
            bots = listOf(scribe, ops, idleWithBusyRegularChat, noBotChatWithBusyRegularChat),
            running = mapOf(
                "tip" to true,
                "c2" to true,
                "c3" to false,
                "regular-1" to true,
                "regular-2" to true,
            ),
        )

        assertEquals(setOf("scribe", "ops"), active)
    }

    @Test
    fun runningBotsClearsWhenCanonicalChatStopsEvenIfAnotherChatInProfileIsBusy() {
        val work = Bot(
            name = "work",
            canonicalSession = BotSession(id = "bot-root", resolvedId = "bot-tip"),
            lastSession = BotSession(id = "regular-1"),
        )

        assertEquals(
            setOf("work"),
            runningBots(listOf(work), running = mapOf("bot-tip" to true, "regular-1" to true)),
        )
        assertEquals(
            emptySet(),
            runningBots(listOf(work), running = mapOf("bot-tip" to false, "regular-1" to true)),
        )
    }

    @Test
    fun runningBotsIsolatesBusyBotChatsAcrossProfiles() {
        val alpha = Bot(
            name = "alpha",
            canonicalSession = BotSession(id = "alpha-bot"),
            lastSession = BotSession(id = "alpha-regular"),
        )
        val beta = Bot(
            name = "beta",
            canonicalSession = BotSession(id = "beta-bot"),
            lastSession = BotSession(id = "beta-regular"),
        )

        assertEquals(
            setOf("alpha"),
            runningBots(
                bots = listOf(alpha, beta),
                running = mapOf("alpha-bot" to true, "beta-bot" to false, "beta-regular" to true),
            ),
        )
    }
}
