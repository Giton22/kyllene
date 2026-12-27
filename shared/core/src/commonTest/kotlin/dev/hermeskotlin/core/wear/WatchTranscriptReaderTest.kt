package dev.hermeskotlin.core.wear

import dev.hermeskotlin.core.auth.AuthApi
import dev.hermeskotlin.core.auth.NativeSession
import dev.hermeskotlin.core.auth.NativeTokens
import dev.hermeskotlin.core.auth.PersistentCookiesStorage
import dev.hermeskotlin.core.bots.BotsApi
import dev.hermeskotlin.core.chat.ReplyReaction
import dev.hermeskotlin.core.gateway.GatewayRepository
import dev.hermeskotlin.core.gateway.SavedGateway
import dev.hermeskotlin.core.profiles.ProfileStore
import dev.hermeskotlin.core.rpc.FakeGateway
import dev.hermeskotlin.core.rpc.json
import dev.hermeskotlin.core.sessions.SessionsApi
import dev.hermeskotlin.core.storage.InMemoryKeyValueStore
import dev.hermeskotlin.wearlink.HistoryFailure
import dev.hermeskotlin.wearlink.HistoryRequest
import dev.hermeskotlin.wearlink.WatchScope
import io.ktor.client.request.HttpRequestData
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class WatchTranscriptReaderTest {
    private val owner = WatchScope(FakeGateway.URL.value, "work")
    private class Setup(val reader: WatchTranscriptReader, val gateway: FakeGateway, val profiles: ProfileStore, val gateways: GatewayRepository)
    private suspend fun TestScope.setup(sessionAuthority: Boolean = false): Setup {
        val store = InMemoryKeyValueStore()
        val gateway = FakeGateway(backgroundScope)
        if (sessionAuthority) gateway.ready = {
            """{"jsonrpc":"2.0","method":"event","params":{"type":"gateway.ready","payload":{"session_authority":true}}}"""
        }
        gateway.start()
        val tokens = NativeTokens(store).apply { set(FakeGateway.URL, NativeSession("access", "refresh")) }
        val auth = AuthApi(gateway.client, PersistentCookiesStorage(store), tokens)
        val gateways = GatewayRepository(store).apply { save(SavedGateway(FakeGateway.URL.value)) }
        val profiles = ProfileStore(store).apply { set(FakeGateway.URL, "work") }
        return Setup(WatchTranscriptReader(gateways, auth, profiles, gateway.connection, SessionsApi(gateway.client), BotsApi(gateway.connection)), gateway, profiles, gateways)
    }
    private fun request(bot: String? = null, offset: Int = 0) =
        HistoryRequest("request", owner.copy(profile = bot ?: owner.profile), owner, "saved", bot, offset)

    @Test
    fun readsStoredRowsNewestTwentyAndPagesByRawRowsIncludingHiddenTools() = runTest {
        val s = setup()
        var received: HttpRequestData? = null
        s.gateway.http = { req ->
            received = req
            json("""{"session_id":"saved","messages":[{"id":1,"role":"user","content":"question"},{"id":2,"role":"assistant","content":"old","display_content":"reply\r\n```code```"},{"id":3,"role":"tool","content":"private tool"},{"id":4,"role":"assistant","content":"hidden","display_kind":"hidden"}]}""")
        }
        val page = s.reader.read(request(offset = 20))
        val sent = assertNotNull(received)
        assertEquals("/api/sessions/saved/messages", sent.url.encodedPath)
        assertEquals("work", sent.url.parameters["profile"])
        assertEquals("20", sent.url.parameters["limit"])
        assertEquals("20", sent.url.parameters["offset"])
        assertEquals("latest", sent.url.parameters["order"])
        assertEquals(listOf("question", "reply\r\n```code```"), page.messages.map { it.text })
        assertEquals(null, page.nextOffset)
        assertEquals("saved", page.chatId)
    }

    @Test
    fun storedControlRowsStayOutOfTheTranscriptWithoutChangingTheRawOffset() = runTest {
        val s = setup()
        val rows = (6..20).joinToString(",") { """{"id":$it,"role":"tool","content":"tool output"}""" }
        s.gateway.http = { json("""{"session_id":"saved","messages":[
            {"id":1,"role":"user","content":"Saved question"},
            {"id":2,"role":"assistant","content":"NO_REPLY"},
            {"id":3,"role":"user","content":"Internal wakeup","display_kind":"internal_notification"},
            {"id":4,"role":"user","content":"System option","display_kind":"model_switch"},
            {"id":5,"role":"assistant","content":"Saved reply"},
            $rows
        ]}""") }
        val page = s.reader.read(request())
        assertEquals(listOf("Saved question", "Saved reply"), page.messages.map { it.text })
        assertEquals(20, page.nextOffset)
    }

    @Test
    fun ownerForwardedReactionInstructionsStayOutOfTheWatchTranscript() = runTest {
        val s = setup()
        val prompt = JsonPrimitive(checkNotNull(ReplyReaction.Explain.prompt("Saved answer")))
        s.gateway.http = { json("""{"session_id":"saved","messages":[
            {"id":1,"role":"assistant","content":"Saved answer"},
            {"id":2,"role":"user","content":$prompt,"display_metadata":{"submission_id":"desktop-forward-44cd3aed3d174cca8ee32203aae36ab8"}},
            {"id":3,"role":"assistant","content":"Explanation"}
        ]}""") }

        assertEquals(listOf("Saved answer", "Explanation"), s.reader.read(request()).messages.map { it.text })
    }

    @Test
    fun botBrowsingReconnectsAndUsesCanonicalStoredTipWithoutCreatingOrResuming() = runTest {
        val s = setup()
        s.gateway.connection.stop()
        s.gateway.answer = { when (it.method) {
            "profiles.list" -> """{"profiles":[{"name":"helper","canonical_session":{"id":"root","resolved_id":"tip"}}]}"""
            "client.capabilities" -> "{}"
            else -> error("Unexpected ${it.method}")
        } }
        var received: HttpRequestData? = null
        s.gateway.http = { req -> received = req; json("""{"session_id":"tip","messages":[]}""") }
        val page = s.reader.read(request("helper"))
        val sent = assertNotNull(received)
        assertEquals("/api/sessions/tip/messages", sent.url.encodedPath)
        assertEquals("helper", sent.url.parameters["profile"])
        assertEquals("tip", page.chatId)
        assertTrue(page.messages.isEmpty())
        assertTrue(s.gateway.sent("session.create").isEmpty())
        assertTrue(s.gateway.sent("session.resume").isEmpty())
    }

    @Test
    fun botHistoryCarriesThreadMembershipFromTheOwningProfile() = runTest {
        val s = setup(sessionAuthority = true)
        s.gateway.answer = { call -> when (call.method) {
            "profiles.list" -> """{"profiles":[{"name":"helper","canonical_session":{"id":"bot"},"ui_meta_revisions":{"herald-bot-reply-threads":2},"ui_meta":{"herald-bot-reply-threads":{"2":{"4":7},"uids":{"2":"root","4":"question","7":"answer"}}}}]}"""
            else -> "{}"
        } }
        s.gateway.http = { json("""{"session_id":"bot","messages":[
            {"id":102,"message_uid":"root","role":"assistant","content":"Root"},
            {"id":3,"role":"user","content":"Inline"},
            {"id":104,"message_uid":"question","role":"user","content":"Thread question"},
            {"id":5,"role":"assistant","content":"Checking"},
            {"id":6,"role":"user","display_kind":"steer","content":"Keep it short"},
            {"id":107,"message_uid":"answer","role":"assistant","content":"Thread answer"}
        ]}""") }

        val page = s.reader.read(request("helper"))
        assertEquals(listOf(null, null, 2L, 2L, 2L, 2L), page.messages.map { it.replyThreadRoot })
        assertEquals(listOf(2L, 3L, 4L, 5L, 6L, 7L), page.messages.map { it.replyThreadRow })
        assertEquals(2, page.messages.first().replyThreadCount)
    }

    @Test
    fun missingBotHistoryAndOldGatewayNeverFallBackToOrdinaryChat() = runTest {
        val s = setup()
        s.gateway.answer = { """{"profiles":[{"name":"helper"}]}""" }
        assertNotNull(s.reader.read(request("helper")).error)
        s.gateway.answer = { "error:-32601" }
        assertNotNull(s.reader.read(request("helper")).error)
        assertTrue(s.gateway.sent("session.create").isEmpty())
    }

    @Test
    fun wrongGatewayOrBotProfileIsRefusedBeforeAnyHistoryRead() = runTest {
        val s = setup()
        assertNotNull(s.reader.read(request().copy(scope = owner.copy(gateway = "https://other.example"))).error)
        assertNotNull(s.reader.read(request("helper").copy(scope = owner)).error)
        assertTrue(s.gateway.sent("profiles.list").isEmpty())
    }

    @Test
    fun profileOrGatewaySwitchWhileHistoryIsLoadingDropsPrivateRows() = runTest {
        for (gatewaySwitch in listOf(false, true)) {
            val s = setup()
            val arrived = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            s.gateway.http = { arrived.complete(Unit); release.await(); json("""{"session_id":"saved","messages":[{"role":"user","content":"old owner"}]}""") }
            val pending = async { s.reader.read(request()) }
            withTimeout(5_000) { arrived.await() }
            if (gatewaySwitch) s.gateways.save(SavedGateway("https://other.example")) else s.profiles.set(FakeGateway.URL, "other")
            release.complete(Unit)
            val page = pending.await()
            assertNotNull(page.error)
            assertTrue(page.messages.isEmpty())
        }
    }
    @Test
    fun fullRawPageOffersOlderRowsEvenWhenEveryRowIsFiltered() = runTest {
        val s = setup()
        val rows = (1..20).joinToString(",") { """{"id":$it,"role":"tool","content":"tool output"}""" }
        s.gateway.http = { json("""{"session_id":"saved","messages":[$rows]}""") }
        val page = s.reader.read(request())
        assertTrue(page.messages.isEmpty())
        assertEquals(20, page.nextOffset)
    }

    @Test
    fun missingHistoryRouteIsAnErrorAndEmptyTranscriptIsNot() = runTest {
        val s = setup()
        s.gateway.http = { respond("Not Found", HttpStatusCode.NotFound) }
        assertNotNull(s.reader.read(request()).error)
        s.gateway.http = { json("""{"session_id":"saved","messages":[]}""") }
        val page = s.reader.read(request())
        assertEquals(null, page.error)
        assertTrue(page.messages.isEmpty())
        assertEquals(null, page.nextOffset)
    }

    @Test
    fun rateLimitReturnsAnActionableLocalizableFailure() = runTest {
        val s = setup()
        s.gateway.http = { respond("Slow down", HttpStatusCode.TooManyRequests) }
        assertEquals(HistoryFailure.RateLimited, s.reader.read(request()).failure)
    }

    @Test
    fun savedLaunchProfileDoesNotFollowPhonesSelectedProfile() = runTest {
        val s = setup()
        var received: HttpRequestData? = null
        s.gateway.http = { req -> received = req; json("""{"session_id":"saved","messages":[]}""") }
        val page = s.reader.read(request().copy(scope = owner.copy(profile = null)))
        assertEquals(null, page.error)
        assertEquals(null, assertNotNull(received).url.parameters["profile"])
    }

    @Test
    fun timeoutEndsTheReadWithAnErrorAndNoRows() = runTest {
        val s = setup()
        s.gateway.http = { delay(30_000); json("""{"session_id":"saved","messages":[]}""") }
        val page = s.reader.read(request())
        assertNotNull(page.error)
        assertTrue(page.messages.isEmpty())
        assertEquals(HistoryFailure.GatewayTimeout, page.failure)
    }

    private fun row(id: Int?, role: String, content: String, timestamp: Double? = null) =
        """{${id?.let { "\"id\":$it," } ?: ""}"role":"$role","content":${JsonPrimitive(content)}${timestamp?.let { ",\"timestamp\":$it" } ?: ""}}"""

    @Test
    fun promptsReadAsTheChatShowsThemWithARestatedPromptOnce() = runTest {
        val s = setup()
        val restated = "[STILL IN PROGRESS — this is the active request, restated after the compaction boundary because it " +
            "was not finished yet. Continue it; do not start over.]\nPlan my trip"
        val skill = "[IMPORTANT: The user has invoked the \"work\" skill, indicating they want you to follow its instructions. " +
            "The full skill content is loaded below.]\n\nSecret skill body\n\nThe user has provided the following instruction " +
            "alongside the skill invocation: fix the leak"
        val file = "Summarize this\n\n--- Attached Context ---\n\n📄 @file:notes.md (3 tokens)\n```\nPasted file contents\n```"
        val rows = listOf(row(1, "user", "Plan my trip"), row(2, "user", restated), row(3, "user", skill), row(4, "user", file))
        s.gateway.http = { json("""{"session_id":"saved","messages":[${rows.joinToString(",")}]}""") }
        val page = s.reader.read(request())
        assertEquals(listOf("Plan my trip", "/work fix the leak", "Summarize this\n[notes.md]"), page.messages.map { it.text })
    }

    @Test
    fun aRestatedPromptOfAnotherRequestAndAPictureOnlyPromptStillShow() = runTest {
        val s = setup()
        val header = "[STILL IN PROGRESS — this is the active request, restated after the compaction boundary because it " +
            "was not finished yet. Continue it; do not start over.]"
        val rows = listOf(
            """{"id":1,"role":"user","content":"continue","message_uid":"first"}""",
            """{"id":2,"role":"assistant","content":"done"}""",
            // The same words, but restating a later request whose original isn't on this page: the chat shows it.
            """{"id":3,"role":"user","content":${JsonPrimitive("$header\ncontinue")},"message_uid":"second"}""",
            """{"id":4,"role":"user","content":[{"type":"image_url","image_url":{"url":"data:image/png;base64,AA=="}}]}""",
        )
        s.gateway.http = { json("""{"session_id":"saved","messages":[${rows.joinToString(",")}]}""") }
        assertEquals(listOf("continue", "done", "continue", "[Image]"), s.reader.read(request()).messages.map { it.text })
    }

    @Test
    fun alikeLegacyRowsInOneSecondKeepTheirOwnKeys() = runTest {
        val s = setup()
        val rows = listOf(row(null, "user", "ok", 1.0), row(null, "assistant", "done", 2.0), row(null, "user", "ok", 1.0))
        s.gateway.http = { json("""{"session_id":"saved","messages":[${rows.joinToString(",")}]}""") }
        val ids = s.reader.read(request()).messages.map { it.id }
        assertEquals(3, ids.size)
        assertEquals(ids.size, ids.toSet().size)
    }
}
