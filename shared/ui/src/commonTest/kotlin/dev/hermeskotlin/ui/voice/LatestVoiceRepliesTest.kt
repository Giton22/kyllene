package dev.hermeskotlin.ui.voice

import dev.hermeskotlin.core.auth.AuthUser
import dev.hermeskotlin.core.auth.PersistentCookiesStorage
import dev.hermeskotlin.core.chat.ChatMessage
import dev.hermeskotlin.core.chat.ChatSession
import dev.hermeskotlin.core.network.createHttpClient
import dev.hermeskotlin.core.storage.InMemoryKeyValueStore
import dev.hermeskotlin.core.voice.AudioApi
import dev.hermeskotlin.core.voice.LiveCalls
import dev.hermeskotlin.ui.voice.TalkFixtures.Gateway
import dev.hermeskotlin.ui.voice.TalkFixtures.KeepAlive
import dev.hermeskotlin.ui.voice.TalkFixtures.Player
import dev.hermeskotlin.ui.voice.TalkFixtures.Recorder
import dev.hermeskotlin.ui.voice.TalkFixtures.Socket
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import dev.hermeskotlin.core.settings.AppSettings
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * A chat whose latest input was a Talk request, on the real [VoiceController], [LatestVoiceReplies] and a chat on a
 * gateway socket (local fixture frames, legacy gateway). "Remind me in 15 minutes" is answered "Set." (read by Talk); a
 * later final in that chat, sharing no request, job or tool identity with it, is read once on the phone after the panel
 * closed: a wake's own final event, or a scheduled job's result written into the chat as a note. Text sent since
 * (anywhere, before or after the final comes, even while its first clip is being fetched), another account or another
 * device's input keep it silent; a later voice request arms it again. One slot for the app: a voice request in another
 * chat moves it there, a late arming never takes it back, and opening another chat changes nothing. Replays, history,
 * another chat's events and a plugin's card are never read. The text stays on screen; Read aloud by hand still reads.
 */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class LatestVoiceRepliesTest {
    /** The reader's `/api/audio/speak`: while [hold] is on, each clip waits for [release] after saying it [entered]. */
    private class HeldSpeech {
        @kotlin.concurrent.Volatile var hold = true
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val bodies = MutableStateFlow<List<String>>(emptyList())
        private val json = headersOf(HttpHeaders.ContentType, "application/json")
        val audio = AudioApi(
            createHttpClient(
                MockEngine { request ->
                    if (request.url.encodedPath == "/api/audio/speak") {
                        val text = Json.parseToJsonElement(request.body.toByteArray().decodeToString()).jsonObject.getValue("text").jsonPrimitive.content
                        if (hold) {
                            entered.complete(Unit)
                            release.await()
                        }
                        bodies.update { it + text }
                        respond("""{"data_url":"data:audio/mpeg;base64,AAAA","mime_type":"audio/mpeg"}""", HttpStatusCode.OK, json)
                    } else {
                        respond("""{"ok":true}""", HttpStatusCode.OK, json)
                    }
                },
                PersistentCookiesStorage(InMemoryKeyValueStore()),
            ),
        )
    }

    private class Rig(
        val session: ChatSession,
        val voice: VoiceController,
        val socket: Socket,
        val gateway: Gateway,
        val reader: LatestVoiceReplies,
        /** The player the reader plays through; Talk's own replies use another. */
        val readerPlayer: Player,
        val speech: HeldSpeech?,
    )

    /** The gateway's account; null: the look-up failed (unreachable, signed out, an answer without a stable id). */
    private var account: String? = "acct-A"
    /** While set, the next look-up of the gateway's account says it [accountAsked] and waits for this, as a slow one does. */
    @kotlin.concurrent.Volatile private var accountGate: CompletableDeferred<Unit>? = null
    private val accountAsked = CompletableDeferred<Unit>()
    /** The person's opt-in (Settings › Voice › Read background results aloud); these tests turn it on unless they say. */
    @kotlin.concurrent.Volatile private var enabled = true
    private val outcomes = MutableStateFlow<List<LatestVoiceReplies.Outcome>>(emptyList())

    private suspend fun TestScope.rig(history: String? = null, held: Boolean = false): Rig {
        val gateway = Gateway().apply { this.history = history }
        val socket = Socket()
        val session = talkSession(gateway, socket)
        // The gateway's frames arrive on real threads, and the test clock jumps ahead whenever the body waits: the reader
        // runs in real time here, so its own (production) time limits don't fire early.
        val readerScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        backgroundScope.coroutineContext[Job]!!.invokeOnCompletion { readerScope.cancel() }
        val speech = if (held) HeldSpeech() else null
        val readerPlayer = Player()
        val reader = LatestVoiceReplies(speech?.audio ?: gateway.audio, readerPlayer, readerScope, enabled = { enabled },
            account = {
                accountGate?.let { gate ->
                    accountAsked.complete(Unit)
                    gate.await()
                }
                account
            },
            onOutcome = { outcomes.value = outcomes.value + it })
        val voice = VoiceController(
            gateway.audio, Recorder(), Player(), backgroundScope, backgroundScope, keepAlive = KeepAlive(),
            speechStreams = { _, _ -> null }, liveCalls = LiveCalls { null }, latestVoiceReplies = reader,
        )
        voice.startChat(session, TalkFixtures.gateway, "rin", mode = VoiceMode.Manual)
        return Rig(session, voice, socket, gateway, reader, readerPlayer, speech)
    }

    /** A Talk request and its own final, read; then the person leaves the app. */
    private suspend fun Rig.speakAndLeave(reply: String = "Set.") {
        voice.chat.first { it.phase == VoicePhase.Listening && it.hearing }
        val before = socket.submits.value.size
        voice.sendNow()
        socket.submits.first { it.size == before + 1 }
        socket.event("message.start")
        socket.complete(reply)
        voice.chat.first { it.phase == VoicePhase.Ready }
        voice.onBackground()
        voice.chat.first { it.phase == VoicePhase.Off }
    }

    /** Talk again in [r]'s chat: a genuine voice request. */
    private suspend fun talkIn(r: Rig, reply: String) {
        r.voice.onForeground()
        r.voice.startChat(r.session, TalkFixtures.gateway, "rin", mode = VoiceMode.Manual)
        r.speakAndLeave(reply)
    }

    private fun Rig.wake(text: String, session: String = "rt9") {
        socket.event("message.start", """{"display_kind":"process_complete","display_text":"Process finished","text":"x"}""", session)
        socket.event("message.complete", """{"text":${JsonPrimitive(text)},"status":"complete"}""", session)
    }

    /** A card a plugin posted in the chat (the gateway started it, display_kind plugin_card): not a person's input. */
    private fun Rig.pluginCard(text: String) {
        socket.event("message.start", """{"display_kind":"plugin_card","display_text":"Plugin card","text":"x"}""")
        socket.event("message.complete", """{"text":${JsonPrimitive(text)},"status":"complete"}""")
    }

    /** A turn the gateway ends without a word: the chat reads its stored rows for a scheduled job's note. */
    private fun Rig.wordlessEnd() {
        socket.event("message.start")
        socket.complete("")
    }

    /** Waits in real time for [n] outcomes (the reader runs on real threads). */
    private suspend fun outcome(n: Int): List<LatestVoiceReplies.Outcome> = withContext(Dispatchers.Default) {
        withTimeout(10_000) { outcomes.first { it.size >= n } }
    }

    /** Lets real threads run a little, for a check that nothing happens. */
    private suspend fun quiet() = withContext(Dispatchers.Default) { delay(300) }

    private fun note(id: Long, body: String, producer: String = "cron"): String {
        val text = "Cronjob Response: reminder\n(job_id: 0a1b2c3d4e5f)\n-------------\n\n$body"
        return """{"id":$id,"role":"user","content":${JsonPrimitive(text)},"display_kind":"internal_notification",""" +
            """"display_metadata":{"completion_note":[${JsonPrimitive("""["$producer","local:chat","u$id"]""")}]}}"""
    }

    private fun rows(vararg row: String) = """{"session_id":"stored-9","messages":[${row.joinToString(",")}]}"""
    private val prompt6 = """{"id":6,"role":"user","content":"Remind me in 15 minutes"}"""
    private val ack7 = """{"id":7,"role":"assistant","content":"Set."}"""

    @Test
    fun aLaterWakesFinalIsReadOnceAfterThePanelClosedAndAReplayIsNot() = runTest {
        val r = rig()
        r.speakAndLeave()
        assertEquals(listOf("Set."), r.gateway.speakBodies.value)
        assertFalse(VoiceMedia.busy.value, "another voice holds the media in this test process")

        r.wake("15 minutes have passed.")
        assertEquals(listOf(LatestVoiceReplies.Outcome.Phone), outcome(1))
        assertEquals(listOf("Set.", "15 minutes have passed."), r.gateway.speakBodies.value)
        assertTrue(r.readerPlayer.played.value > 0)

        // Only its end again (a duplicate delivery: no start seen for it): nothing more.
        r.socket.complete("15 minutes have passed.")
        quiet()
        assertEquals(2, r.gateway.speakBodies.value.size)
        // Another distinct later final of the chat: read too, whatever produced it.
        r.wake("The build finished.")
        assertEquals(LatestVoiceReplies.Outcome.Phone, outcome(2)[1])
        assertEquals("The build finished.", r.gateway.speakBodies.value.last())
    }

    @Test
    fun aSeparateCompletionNoteIsReadOnceByItsOwnKindAndRow() = runTest {
        val r = rig(history = rows())
        r.speakAndLeave()
        // The reminder fires: its turn ends without a word and its note is stored (beside a watch-pattern note, not read).
        r.gateway.history = rows(prompt6, ack7, note(8, "Pattern matched.", producer = "watch_match"), note(9, "15 minutes have passed."))
        r.wordlessEnd()
        assertEquals(listOf(LatestVoiceReplies.Outcome.Phone), outcome(1))
        assertEquals(listOf("Set.", "15 minutes have passed."), r.gateway.speakBodies.value)
        // The rows read again on another wordless end: the same note isn't read twice (and nothing new: another input).
        r.wordlessEnd()
        assertEquals(LatestVoiceReplies.Outcome.Off, outcome(2)[1])
        assertEquals(listOf("Set.", "15 minutes have passed."), r.gateway.speakBodies.value)
    }

    @Test
    fun textSentBeforeTheLateFinalKeepsItSilentOnScreenAndAFreshVoiceRequestReArms() = runTest {
        val r = rig()
        r.speakAndLeave()
        r.reader.textInput()
        assertEquals(listOf(LatestVoiceReplies.Outcome.Off), outcome(1))
        assertNull(r.reader.armedChat)
        r.wake("15 minutes have passed.")
        quiet()
        assertEquals(listOf("Set."), r.gateway.speakBodies.value)
        assertEquals(0, r.readerPlayer.played.value)
        // Still in the chat, as text.
        assertTrue(r.session.state.value.messages.any { it is ChatMessage.Assistant && it.text.contains("15 minutes have passed.") })

        // Talk again in the same chat: a voice request, so its later finals are read again.
        talkIn(r, "Okay.")
        r.wake("The build finished.")
        assertEquals(LatestVoiceReplies.Outcome.Phone, outcome(2)[1])
        assertEquals(listOf("Set.", "Okay.", "The build finished."), r.gateway.speakBodies.value)
    }

    @Test
    fun aCompletionNoteLandingAfterTextIsNotReadAndTheNextVoiceRequestsNoteIs() = runTest {
        val r = rig(history = rows())
        r.speakAndLeave()
        r.reader.textInput()
        assertEquals(listOf(LatestVoiceReplies.Outcome.Off), outcome(1))

        r.gateway.history = rows(prompt6, ack7, note(9, "15 minutes have passed."))
        r.wordlessEnd()
        quiet()
        assertEquals(listOf("Set."), r.gateway.speakBodies.value)
        assertEquals(0, r.readerPlayer.played.value)
        assertEquals(listOf(LatestVoiceReplies.Outcome.Off), outcomes.value)

        talkIn(r, "Okay.")
        r.gateway.history = rows(prompt6, ack7, note(9, "15 minutes have passed."), """{"id":10,"role":"user","content":"Remind me again"}""",
            """{"id":11,"role":"assistant","content":"Okay."}""", note(12, "Reminder again."))
        r.wordlessEnd()
        assertEquals(LatestVoiceReplies.Outcome.Phone, outcome(2)[1])
        assertEquals(listOf("Set.", "Okay.", "Reminder again."), r.gateway.speakBodies.value)
    }

    @Test
    fun textSentWhileALateFinalsFirstClipIsBeingFetchedStartsNoPlayer() = runTest {
        val r = rig(held = true)
        val speech = r.speech!!
        r.speakAndLeave()
        assertFalse(VoiceMedia.busy.value, "another voice holds the media in this test process")

        // A later final comes; its first clip is asked for and held there.
        r.wake("15 minutes have passed.")
        withContext(Dispatchers.Default) { withTimeout(10_000) { speech.entered.await() } }
        // Text is sent while that clip is still on its way; then the clip arrives.
        r.reader.textInput()
        speech.release.complete(Unit)
        quiet()
        assertEquals(0, r.readerPlayer.played.value, "a clip prepared before the text started a player")
        assertTrue(LatestVoiceReplies.Outcome.Phone !in outcomes.value, "read after text: ${outcomes.value}")
        assertNull(r.reader.armedChat)

        // A later voice request in the chat: its later final is read again.
        speech.hold = false
        talkIn(r, "Okay.")
        val before = outcomes.value.size
        r.wake("The build finished.")
        assertEquals(LatestVoiceReplies.Outcome.Phone, outcome(before + 1).last())
        assertTrue(r.readerPlayer.played.value > 0)
        assertEquals("The build finished.", speech.bodies.value.last())
    }

    @Test
    fun textSentWhileTheAccountIsCheckedForAFetchedClipStartsNoPlayer() = runTest {
        val r = rig(held = true)
        val speech = r.speech!!
        r.speakAndLeave()
        assertFalse(VoiceMedia.busy.value, "another voice holds the media in this test process")

        // A later final comes; its first clip is being fetched.
        r.wake("15 minutes have passed.")
        withContext(Dispatchers.Default) { withTimeout(10_000) { speech.entered.await() } }
        // The clip arrives, and the last look before playing it waits on the gateway's account.
        val gate = CompletableDeferred<Unit>()
        accountGate = gate
        speech.release.complete(Unit)
        withContext(Dispatchers.Default) { withTimeout(10_000) { accountAsked.await() } }
        // Text is sent meanwhile; then the account answers (the same one).
        r.reader.textInput()
        gate.complete(Unit)
        assertEquals(LatestVoiceReplies.Outcome.Silenced, outcome(2).last(), "outcomes: ${outcomes.value}")
        assertEquals(0, r.readerPlayer.played.value, "a clip was handed to the player after the text")
        assertNull(r.reader.armedChat)
    }

    @Test
    fun offByDefaultATalkRequestArmsNothingAndItsLaterFinalIsOnlyShown() = runTest {
        assertFalse(AppSettings().readBackgroundCompletions, "reading later finals must be off until the person turns it on")
        enabled = false
        val r = rig()
        r.speakAndLeave()
        // Talk's own reply is read as before; nothing is armed for later ones.
        assertEquals(listOf("Set."), r.gateway.speakBodies.value)
        assertNull(r.reader.armedChat)
        r.wake("15 minutes have passed.")
        quiet()
        assertEquals(listOf("Set."), r.gateway.speakBodies.value)
        assertEquals(0, r.readerPlayer.played.value)
        assertTrue(outcomes.value.isEmpty(), "outcomes while off: ${outcomes.value}")
        assertTrue(r.session.state.value.messages.any { it is ChatMessage.Assistant && it.text.contains("15 minutes have passed.") })
    }

    @Test
    fun turnedOffWhileALateFinalsFirstClipIsBeingFetchedStartsNoPlayer() = runTest {
        val r = rig(held = true)
        val speech = r.speech!!
        r.speakAndLeave()
        assertFalse(VoiceMedia.busy.value, "another voice holds the media in this test process")
        r.wake("15 minutes have passed.")
        withContext(Dispatchers.Default) { withTimeout(10_000) { speech.entered.await() } }
        // The person turns the setting off while the clip is on its way.
        enabled = false
        speech.release.complete(Unit)
        assertEquals(listOf(LatestVoiceReplies.Outcome.Silenced), outcome(1))
        assertEquals(0, r.readerPlayer.played.value, "a clip started after the setting went off")
    }

    @Test
    fun anotherAccountAnotherDevicesInputOrAnotherChatsEventsKeepItSilent() = runTest {
        // Another account on the gateway when it comes: not read.
        val switched = rig()
        switched.speakAndLeave()
        account = "acct-B"
        switched.wake("15 minutes have passed.")
        assertEquals(LatestVoiceReplies.Outcome.Silenced, outcome(1).first())
        assertEquals(listOf("Set."), switched.gateway.speakBodies.value)
        account = "acct-A"
        outcomes.value = emptyList()

        // Another device's prompt in the chat: its latest input isn't this voice any more.
        val typed = rig()
        typed.speakAndLeave()
        typed.socket.event("message.start")
        typed.socket.complete("Answer to a prompt typed elsewhere.")
        assertEquals(listOf(LatestVoiceReplies.Outcome.Off), outcome(1))
        typed.wake("15 minutes have passed.")
        quiet()
        assertEquals(listOf("Set."), typed.gateway.speakBodies.value)
        outcomes.value = emptyList()

        // Another chat's wake on the same socket: never this chat's.
        val other = rig()
        other.speakAndLeave()
        other.wake("Another chat's result.", session = "rt8")
        quiet()
        assertEquals(listOf("Set."), other.gateway.speakBodies.value)
        assertTrue(outcomes.value.isEmpty())
    }

    @Test
    fun anAccountThatCouldNotBeLookedUpNeverReads() = runTest {
        // The look-up fails as Talk is sent and again when the later final comes: unknown twice isn't the same account.
        val r = rig()
        account = null
        r.speakAndLeave()
        r.wake("15 minutes have passed.")
        assertEquals(listOf(LatestVoiceReplies.Outcome.Silenced), outcome(1))
        assertEquals(listOf("Set."), r.gateway.speakBodies.value)
        assertEquals(0, r.readerPlayer.played.value)
        // Known again by the next final: still not the account the request was known to be from.
        account = "acct-A"
        r.wake("The build finished.")
        assertEquals(LatestVoiceReplies.Outcome.Silenced, outcome(2)[1])
        assertEquals(listOf("Set."), r.gateway.speakBodies.value)
        // A Talk request sent while the account is known arms it again, and its later final is read.
        outcomes.value = emptyList()
        talkIn(r, "Done.")
        r.wake("Your download is ready.")
        assertEquals(listOf(LatestVoiceReplies.Outcome.Phone), outcome(1))
        assertEquals("Your download is ready.", r.gateway.speakBodies.value.last())
    }

    /** Chat B on the same gateway, account, Talk and reader as [r]'s chat A (another stored session, its own socket). */
    private suspend fun TestScope.chatB(r: Rig): Rig {
        val socket = Socket(stored = "stored-B")
        val session = talkSession(r.gateway, socket)
        return Rig(session, r.voice, socket, r.gateway, r.reader, r.readerPlayer, r.speech)
    }

    @Test
    fun aVoiceRequestInChatBMovesTheSlotSoAsOldOtherChatIsNotRead() = runTest {
        val a = rig()
        a.speakAndLeave()
        val b = chatB(a)
        talkIn(b, "Okay.")
        assertSame(b.session, a.reader.armedChat)
        assertEquals(listOf(LatestVoiceReplies.Outcome.Off), outcome(1), "A's slot went to B")
        a.wake("A's reminder.")
        quiet()
        assertEquals(listOf("Set.", "Okay."), a.gateway.speakBodies.value)
        b.wake("B's reminder.")
        assertEquals(LatestVoiceReplies.Outcome.Phone, outcome(2)[1])
        assertEquals(listOf("Set.", "Okay.", "B's reminder."), a.gateway.speakBodies.value)
    }

    @Test
    fun aWatchsAskOrTextInChatBWhileAIsArmedKeepsBothSilent() = runTest {
        val a = rig()
        a.speakAndLeave()
        val b = chatB(a)
        a.reader.otherInput()
        assertEquals(listOf(LatestVoiceReplies.Outcome.Off), outcome(1))
        assertNull(a.reader.armedChat)
        a.wake("A's reminder.")
        b.wake("B's reminder.")
        quiet()
        assertEquals(listOf("Set."), a.gateway.speakBodies.value)
    }

    @Test
    fun merelyOpeningChatBLeavesAArmed() = runTest {
        val a = rig()
        a.speakAndLeave()
        // B is opened and its history read; nothing is sent in it.
        val b = chatB(a)
        b.session.state.first { it.historyLoaded }
        b.wake("B's own wake.")
        quiet()
        assertSame(a.session, a.reader.armedChat)
        a.wake("A's reminder.")
        assertEquals(listOf(LatestVoiceReplies.Outcome.Phone), outcome(1))
        assertEquals(listOf("Set.", "A's reminder."), a.gateway.speakBodies.value)
    }

    @Test
    fun aLateOrStaleArmingNeverTakesTheSlotBack() = runTest {
        val a = rig()
        a.speakAndLeave()
        val b = chatB(a)
        talkIn(b, "Okay.")
        assertSame(b.session, a.reader.armedChat)
        // A asked, then B asked after it; B's arming comes first and A's (told late) after: A's is refused.
        val ticketA = a.reader.voiceInput()
        val ticketB = a.reader.voiceInput()
        a.reader.follow(b.session, TalkFixtures.gateway, "rin", ticketB)
        a.reader.follow(a.session, TalkFixtures.gateway, "rin", ticketA)
        assertSame(b.session, a.reader.armedChat)
        // A asks again: B's arming told again changes nothing, and B's later final isn't read (B isn't the latest input).
        val ticketA2 = a.reader.voiceInput()
        a.reader.follow(b.session, TalkFixtures.gateway, "rin", ticketB)
        b.wake("B's reminder, after A asked again.")
        quiet()
        assertEquals(listOf("Set.", "Okay."), a.gateway.speakBodies.value)
        a.reader.follow(a.session, TalkFixtures.gateway, "rin", ticketA2)
        assertSame(a.session, a.reader.armedChat)
        val before = outcomes.value.size
        a.wake("A's reminder.")
        assertEquals(LatestVoiceReplies.Outcome.Phone, outcome(before + 1).last())
        assertEquals(listOf("Set.", "Okay.", "A's reminder."), a.gateway.speakBodies.value)
    }

    @Test
    fun aPluginCardIsNotReadAndLeavesTheVoiceRequestTheLatestInput() = runTest {
        val r = rig()
        r.speakAndLeave()
        r.wake("15 minutes have passed.")
        assertEquals(listOf(LatestVoiceReplies.Outcome.Phone), outcome(1))
        r.pluginCard("A plugin's card.")
        quiet()
        assertEquals(listOf(LatestVoiceReplies.Outcome.Phone), outcomes.value, "the card turned it off")
        r.wake("The build finished.")
        assertEquals(LatestVoiceReplies.Outcome.Phone, outcome(2)[1])
        assertEquals(listOf("Set.", "15 minutes have passed.", "The build finished."), r.gateway.speakBodies.value)
    }

    @Test
    fun readAloudByHandStillReadsAfterText() = runTest {
        val r = rig()
        r.speakAndLeave()
        r.reader.textInput()
        r.voice.onForeground()
        r.voice.readAloud("k1", "Read this one.", TalkFixtures.gateway, "rin")
        withContext(Dispatchers.Default) { withTimeout(10_000) { r.gateway.speakBodies.first { "Read this one." in it } } }
    }

    @Test
    fun anAccountIsTheGatewaysProviderAndUserIdTogether() {
        assertEquals("github\u0000u1", LatestVoiceReplies.accountOf(AuthUser(userId = "u1", provider = "github")))
        assertNotEquals(
            LatestVoiceReplies.accountOf(AuthUser(userId = "u1", provider = "github")),
            LatestVoiceReplies.accountOf(AuthUser(userId = "u2", provider = "github")),
        )
        assertNull(LatestVoiceReplies.accountOf(AuthUser(userId = "u1")))
        assertNull(LatestVoiceReplies.accountOf(AuthUser(provider = "github", userId = " ")))
        assertNull(LatestVoiceReplies.accountOf(null))
    }
}
