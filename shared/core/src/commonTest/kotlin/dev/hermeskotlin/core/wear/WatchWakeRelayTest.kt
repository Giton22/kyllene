package dev.hermeskotlin.core.wear

import dev.hermeskotlin.core.auth.AuthApi
import dev.hermeskotlin.core.auth.NativeSession
import dev.hermeskotlin.core.auth.NativeTokens
import dev.hermeskotlin.core.auth.PersistentCookiesStorage
import dev.hermeskotlin.core.bots.BotChats
import dev.hermeskotlin.core.bots.BotsApi
import dev.hermeskotlin.core.chat.ChatHost
import dev.hermeskotlin.core.gateway.GatewayRepository
import dev.hermeskotlin.core.gateway.SavedGateway
import dev.hermeskotlin.core.network.HermesJson
import dev.hermeskotlin.core.profiles.ProfileStore
import dev.hermeskotlin.core.profiles.ProfilesApi
import dev.hermeskotlin.core.rpc.FakeGateway
import dev.hermeskotlin.core.rpc.isCall
import dev.hermeskotlin.core.rpc.json
import dev.hermeskotlin.core.rpc.param
import dev.hermeskotlin.core.sessions.SessionsApi
import dev.hermeskotlin.core.settings.AppSettings
import dev.hermeskotlin.core.settings.SettingsStore
import dev.hermeskotlin.core.storage.InMemoryKeyValueStore
import dev.hermeskotlin.core.voice.AudioApi
import dev.hermeskotlin.wearlink.PhoneStatus
import dev.hermeskotlin.wearlink.ReplyPhase
import dev.hermeskotlin.wearlink.ReplyUpdate
import dev.hermeskotlin.wearlink.WatchAsk
import dev.hermeskotlin.wearlink.WatchScope
import dev.hermeskotlin.wearlink.WAKE_CLAIM_TTL_MS
import dev.hermeskotlin.wearlink.WATCH_RECORDING_MAX_MS
import dev.hermeskotlin.wearlink.WakeClaim
import dev.hermeskotlin.wearlink.WakeEndSilence
import dev.hermeskotlin.wearlink.WatchWakeSettings
import dev.hermeskotlin.wearlink.WearJson
import dev.hermeskotlin.wearlink.WearPaths
import io.ktor.http.HttpStatusCode
import io.ktor.http.encodedPath
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The phone's side of the watch's wake word, through the real [WatchRelay]. */
class WatchWakeRelayTest {
    /** The clock the relay judges wake claims by, moved on by hand. */
    private var claimTime = 0L

    /** Chats the gateway no longer has (deleted elsewhere): asked for, it says it has no such chat. */
    private val gone = mutableSetOf<String>()

    private val scope = WatchScope(FakeGateway.URL.value)

    /** The watch's claim, for the chat it had selected as it heard its phrase. */
    private fun claim(id: String, chatId: String? = "stored", scope: WatchScope? = this.scope) = WakeClaim(id, chatId = chatId, scope = scope)

    private class Outbox : WatchOutbox {
        val sent = mutableListOf<Pair<String, ByteArray>>()
        override suspend fun send(node: String, path: String, data: ByteArray): Boolean { sent += path to data; return true }
        override suspend fun stream(node: String, path: String, data: ByteArray) = true
    }

    private data class Setup(val relay: WatchRelay, val outbox: Outbox, val settings: SettingsStore, val gateway: FakeGateway)

    private suspend fun TestScope.setup(onMessages: suspend () -> Unit = {}, transcript: String = "",
        transcribe: suspend () -> Unit = {}): Setup {
        val store = InMemoryKeyValueStore()
        val gateway = FakeGateway(backgroundScope).apply {
            ready = { FakeGateway.QUIET_READY }
            answer = { call ->
                if (call.method == "session.resume") """{"session_id":"runtime","running":false}""" else "{}"
            }
            http = { request ->
                val path = request.url.encodedPath
                val chat = path.removePrefix("/api/sessions/").removeSuffix("/messages")
                val messages = path.startsWith("/api/sessions/") && path.endsWith("/messages")
                if (messages) onMessages()
                when {
                    path.endsWith("/transcribe") -> {
                        transcribe()
                        json("""{"transcript":"$transcript"}""")
                    }
                    !messages -> json("{}")
                    chat in gone -> json("""{"detail":"Session not found"}""", HttpStatusCode.NotFound)
                    else -> json("""{"session_id":"$chat","messages":[]}""")
                }
            }
        }
        gateway.start()
        val tokens = NativeTokens(store).apply { set(FakeGateway.URL, NativeSession("test-access", "test-refresh")) }
        val auth = AuthApi(gateway.client, PersistentCookiesStorage(store), tokens)
        val gateways = GatewayRepository(store).apply { save(SavedGateway(FakeGateway.URL.value)) }
        val sessions = SessionsApi(gateway.client)
        val bots = BotsApi(gateway.connection)
        val settings = SettingsStore(store, backgroundScope)
        settings.settings.filterNotNull().first()
        val outbox = Outbox()
        val relay = WatchRelay(gateways, auth, ProfileStore(store), gateway.connection, sessions, AudioApi(gateway.client),
            ChatHost(gateway.connection, sessions, backgroundScope), backgroundScope, outbox, bots, BotChats(bots), settings, ProfilesApi(gateway.client))
        relay.claimClock = { claimTime }
        return Setup(relay, outbox, settings, gateway)
    }

    private suspend fun Outbox.last(path: String): ByteArray {
        withTimeout(10_000) { while (sent.none { it.first == path }) delay(10) }
        return sent.last { it.first == path }.second
    }

    /** The relay's answer to the watch's claim, once it has given one; cleared for the next. */
    private suspend fun Outbox.answer(): Boolean? = WearJson.decode<WakeClaim>(last(WearPaths.WAKE_CLAIM))!!.granted.also { sent.clear() }

    private suspend fun Outbox.reply(id: String, phase: ReplyPhase? = null): ReplyUpdate = withTimeout(5_000) {
        var reply: ReplyUpdate? = null
        while (reply == null) {
            reply = sent.asSequence().filter { it.first == WearPaths.REPLY }
                .mapNotNull { WearJson.decode<ReplyUpdate>(it.second) }.firstOrNull { it.askId == id && (phase == null || it.phase == phase) }
            if (reply == null) delay(10)
        }
        checkNotNull(reply)
    }

    @Test
    fun anInAppWakeRequestForAChatDeletedAfterTheGrantStartsNothing() = runTest {
        var transcriptions = 0
        val (relay, outbox, _, gateway) = setup { transcriptions++ }
        relay.wakeClaim("watch", claim("watch-1"))
        assertEquals(true, outbox.answer())
        gone += "stored"

        relay.ask("watch", WatchAsk("ask", chatId = "stored", scope = scope, wakeClaim = "watch-1"), byteArrayOf(1))

        assertEquals(ReplyPhase.Failed, outbox.reply("ask").phase)
        assertEquals(0, transcriptions)
        assertNull(relay.session.value)
        assertTrue(gateway.sent("prompt.submit").isEmpty())
        assertTrue(gateway.sent("session.create").isEmpty())
        assertFalse(relay.wakeClaims.claim(WatchRelay.PHONE_CLAIM_PREFIX + "1"), "the utterance was captured")
        claimTime += WAKE_CLAIM_TTL_MS
        assertTrue(relay.wakeClaims.claim(WatchRelay.PHONE_CLAIM_PREFIX + "2"), "the failed start is closed")
    }

    @Test
    fun anInAppWakeRequestForAChatDeletedDuringTranscriptionDoesNotSubmit() = runTest {
        val transcribing = CompletableDeferred<Unit>()
        val transcriptReady = CompletableDeferred<Unit>()
        val (relay, outbox, _, gateway) = setup(transcript = "What changed?") {
            transcribing.complete(Unit)
            transcriptReady.await()
        }
        // Keep an already attached session so loading a new one can't detect the deletion first.
        assertIs<CallChat.Ready>(relay.chatForCall("stored", scope = scope, backgroundWake = true))
        relay.wakeClaim("watch", claim("watch-1"))
        assertEquals(true, outbox.answer())
        relay.ask("watch", WatchAsk("ask", chatId = "stored", scope = scope, wakeClaim = "watch-1"), byteArrayOf(1))
        withTimeout(5_000) { transcribing.await() }
        gone += "stored"
        transcriptReady.complete(Unit)

        assertEquals(WatchCallLine.ConversationChanged.english, outbox.reply("ask", ReplyPhase.Failed).error)
        assertTrue(gateway.sent("prompt.submit").isEmpty())
    }

    @Test
    fun anInAppWakeRequestStillSubmitsWhenTheSameWatchClaimsAgainDuringTranscription() = runTest {
        val transcribing = CompletableDeferred<Unit>()
        val transcriptReady = CompletableDeferred<Unit>()
        val (relay, outbox, _, gateway) = setup(transcript = "What changed?") {
            transcribing.complete(Unit)
            transcriptReady.await()
        }
        relay.wakeClaim("watch", claim("watch-1"))
        assertEquals(true, outbox.answer())
        relay.ask("watch", WatchAsk("ask", chatId = "stored", scope = scope, wakeClaim = "watch-1"), byteArrayOf(1))
        withTimeout(5_000) { transcribing.await() }

        claimTime += WAKE_CLAIM_TTL_MS
        relay.wakeClaim("watch", claim("watch-2"))
        assertEquals(false, outbox.answer())
        transcriptReady.complete(Unit)

        val prompt = withTimeout(5_000) { gateway.socket.awaitSent { it.isCall("prompt.submit") } }
        assertEquals("stored", gateway.sent("session.resume").single().param("session_id"))
        assertEquals("runtime", prompt.param("session_id"))
        assertEquals("What changed?", prompt.param("text"))
    }

    @Test
    fun anInAppWakeCallForAChatDeletedAfterTheGrantStartsNothing() = runTest {
        val (relay, outbox, _, gateway) = setup()
        relay.wakeClaim("watch", claim("watch-1"))
        assertEquals(true, outbox.answer())
        gone += "stored"

        val call = relay.chatForCall("stored", node = "watch", scope = scope, wakeClaim = "watch-1")

        assertEquals(WatchCallLine.ConversationChanged.english, assertIs<CallChat.Failed>(call).message)
        assertNull(relay.session.value)
        assertTrue(gateway.sent("session.resume").isEmpty())
        assertTrue(gateway.sent("session.create").isEmpty())
        assertFalse(relay.wakeClaims.claim(WatchRelay.PHONE_CLAIM_PREFIX + "1"))
        claimTime += WAKE_CLAIM_TTL_MS + 1
        assertTrue(relay.wakeClaims.claim(WatchRelay.PHONE_CLAIM_PREFIX + "2"))
    }

    @Test
    fun aWakeClaimStartsOnlyOneRequestOrCall() = runTest {
        val transcribing = CompletableDeferred<Unit>()
        var transcriptions = 0
        var cancelled = false
        val (relay, outbox, _) = setup {
            transcriptions++
            transcribing.complete(Unit)
            try {
                awaitCancellation()
            } finally {
                cancelled = true
            }
        }
        relay.wakeClaim("watch", claim("watch-1"))
        assertEquals(true, outbox.answer())
        val ask = WatchAsk("first", chatId = "stored", scope = scope, wakeClaim = "watch-1")
        relay.ask("watch", ask, byteArrayOf(1))
        withTimeout(5_000) { transcribing.await() }

        relay.ask("watch", ask.copy(id = "second"), byteArrayOf(2))
        assertEquals(ReplyPhase.Failed, outbox.reply("second").phase)
        assertIs<CallChat.Failed>(relay.chatForCall("stored", node = "watch", scope = scope, wakeClaim = "watch-1"))
        assertEquals(1, transcriptions)
        assertFalse(cancelled, "the first request is still going")
    }

    @Test
    fun aDuplicateWakeAskWhileItsTurnIsRunningSendsNoReply() = runTest {
        val transcribing = CompletableDeferred<Unit>()
        val stopped = CompletableDeferred<Unit>()
        val (relay, outbox, _) = setup {
            transcribing.complete(Unit)
            try {
                awaitCancellation()
            } finally {
                stopped.complete(Unit)
            }
        }
        relay.wakeClaim("watch", claim("watch-1"))
        assertEquals(true, outbox.answer())
        val ask = WatchAsk("ask", chatId = "stored", scope = scope, wakeClaim = "watch-1")
        relay.ask("watch", ask, byteArrayOf(1))
        withTimeout(5_000) { transcribing.await() }

        relay.ask("watch", ask, byteArrayOf(1))
        relay.ask("watch", ask.copy(backgroundWake = true, wakeClaim = null), byteArrayOf(1))
        relay.stop(ask.id)
        withTimeout(5_000) { stopped.await() }

        val phases = outbox.sent.filter { it.first == WearPaths.REPLY }
            .mapNotNull { WearJson.decode<ReplyUpdate>(it.second)?.phase }
        assertEquals(listOf(ReplyPhase.Transcribing), phases)
    }

    @Test
    fun aRingAnsweredOnThePhoneReleasesTheCancelledWatchTurnsGrant() = runTest {
        val transcribing = CompletableDeferred<Unit>()
        val cancelled = CompletableDeferred<Unit>()
        val (relay, outbox, _) = setup {
            transcribing.complete(Unit)
            try {
                awaitCancellation()
            } finally {
                cancelled.complete(Unit)
            }
        }
        relay.wakeClaim("watch", claim("watch-1"))
        assertEquals(true, outbox.answer())
        relay.ask("watch", WatchAsk("ask", chatId = "stored", scope = scope, wakeClaim = "watch-1"), byteArrayOf(1))
        withTimeout(5_000) { transcribing.await() }
        assertFalse(relay.wakeClaims.claim(WatchRelay.PHONE_CLAIM_PREFIX + "1", at = WAKE_CLAIM_TTL_MS + 1))

        relay.callStarted()
        assertIs<CallChat.Ready>(relay.chatForCall("stored", scope = scope, incoming = true))
        withTimeout(5_000) { cancelled.await() }
        relay.callEnded()

        assertFalse(relay.wakeClaims.claim(WatchRelay.PHONE_CLAIM_PREFIX + "2"))
        claimTime += WAKE_CLAIM_TTL_MS + 1
        assertTrue(relay.wakeClaims.claim(WatchRelay.PHONE_CLAIM_PREFIX + "3"))
    }

    @Test
    fun onlyTheWatchThatHoldsTheGrantCanStartOnIt() = runTest {
        val (relay, outbox, _) = setup()
        relay.wakeClaim("watch", claim("watch-1"))
        assertEquals(true, outbox.answer())
        val ask = WatchAsk("other", chatId = "stored", scope = scope, wakeClaim = "watch-1")

        relay.ask("other-watch", ask, byteArrayOf(1))

        assertEquals(ReplyPhase.Failed, outbox.reply("other").phase)
        assertNull(relay.session.value)
        relay.ask("watch", ask.copy(id = "owner"), byteArrayOf(1))
        assertEquals(ReplyPhase.Transcribing, outbox.reply("owner").phase)
    }

    @Test
    fun aWakeRequestMustMatchTheGrantedConversation() = runTest {
        val (relay, outbox, _) = setup()
        val ask = WatchAsk("ask", chatId = "stored", scope = scope)
        val changed = listOf(ask.copy(chatId = "other"), ask.copy(botProfile = "bot"), ask.copy(scope = null))
        for ((index, request) in changed.withIndex()) {
            val id = "watch-$index"
            relay.wakeClaim("watch", claim(id))
            assertEquals(true, outbox.answer())
            relay.ask("watch", request.copy(id = id, wakeClaim = id), byteArrayOf(1))
            assertEquals(ReplyPhase.Failed, outbox.reply(id).phase)
            assertNull(relay.session.value)
            assertFalse(relay.wakeClaims.claim(WatchRelay.PHONE_CLAIM_PREFIX + index))
            claimTime += WAKE_CLAIM_TTL_MS
        }
        assertTrue(relay.wakeClaims.claim(WatchRelay.PHONE_CLAIM_PREFIX + "after-mismatches"))
    }

    @Test
    fun theStatusCarriesTheWatchsWakeSettingsAndNeverDefaultsThemOff() = runTest {
        val (relay, outbox, settings) = setup()
        settings.update { it.copy(watchWake = true, wakePhrases = "hermes 헤르메스", wakeEndSilenceMs = 3_500, phoneWake = true) }
        settings.settings.first { it?.watchWake == true }
        relay.wakeSettings("watch")
        val status = WearJson.decode<PhoneStatus>(outbox.last(WearPaths.STATUS))!!
        assertEquals(WatchWakeSettings(enabled = true, phrases = "hermes 헤르메스", endSilenceMs = 3_500), status.wake)
        assertTrue(status.safeBackgroundWake)
        assertFalse(WearJson.decode<PhoneStatus>("""{"signedIn":true,"connected":true}""".encodeToByteArray())!!.safeBackgroundWake)
        // The phone's own wake word isn't the watch's: only the watch's rows go.
        assertEquals(watchWakeSettings(AppSettings(phoneWake = true)).enabled, false)
        assertEquals(WakeEndSilence.MAX_MS, watchWakeSettings(AppSettings(wakeEndSilenceMs = 99_000)).endSilenceMs)
    }

    @Test
    fun automaticWakeCannotReplaceAnIncumbentWatchRequestAtThePhoneRelay() = runTest {
        val admitted = CompletableDeferred<Unit>()
        var incumbentCancelled = false
        val (relay, outbox, _) = setup {
            try {
                admitted.complete(Unit)
                awaitCancellation()
            } finally {
                incumbentCancelled = true
            }
        }
        val scope = WatchScope(FakeGateway.URL.value)
        relay.ask("watch", WatchAsk("incumbent", chatId = "stored", scope = scope), byteArrayOf(1))
        admitted.await() // Actual WatchRelay sent the incumbent to transcription and has not received a result.
        relay.ask("watch", WatchAsk("wake", chatId = "stored", scope = scope, backgroundWake = true), byteArrayOf(2))
        val newReply = withTimeout(5_000) {
            var refused: ReplyUpdate? = null
            while (refused == null) {
                refused = outbox.sent.filter { it.first == WearPaths.REPLY }
                    .mapNotNull { WearJson.decode<ReplyUpdate>(it.second) }.firstOrNull { it.askId == "wake" }
                if (refused == null) delay(10)
            }
            checkNotNull(refused)
        }
        assertEquals(ReplyPhase.Failed, newReply.phase)
        assertFalse(incumbentCancelled)
        assertTrue(relay.busy.value)
    }

    @Test
    fun aBusyWakeRefusalKeepsTheDedupWindow() = runTest {
        val (relay, outbox, _) = setup()
        relay.wakeClaim("watch", claim("watch-1"))
        assertEquals(true, outbox.answer())
        relay.callStarted()

        relay.ask("watch", WatchAsk("wake", chatId = "stored", scope = scope, wakeClaim = "watch-1", backgroundWake = true))

        assertEquals(ReplyPhase.Failed, outbox.reply("wake").phase)
        assertFalse(relay.wakeClaims.claim(WatchRelay.PHONE_CLAIM_PREFIX + "1"))
        relay.callEnded()
        claimTime += WAKE_CLAIM_TTL_MS
        assertTrue(relay.wakeClaims.claim(WatchRelay.PHONE_CLAIM_PREFIX + "2"))
    }

    @Test
    fun savedSettingsFromBeforeStayOff() {
        val old = HermesJson.decodeFromString(AppSettings.serializer(), """{"theme":"Dark"}""")
        assertFalse(old.phoneWake)
        assertFalse(old.watchWake)
        assertEquals("", old.wakePhrases)
        assertEquals(2_000, old.wakeEndSilenceMs)
    }

    @Test
    fun theFirstClaimStartsAndTheOtherDeviceIsTurnedDown() = runTest {
        val (relay, outbox, _) = setup()
        relay.wakeClaim("watch", claim("watch-1"))
        val first = WearJson.decode<WakeClaim>(outbox.last(WearPaths.WAKE_CLAIM))!!
        assertEquals(WakeClaim("watch-1", true), first)
        // The phone heard the same words: turned down, so the request goes once.
        assertFalse(relay.wakeClaims.claim("phone-1"))
        // The watch's claim asked again (a retry of the same message) gets the same answer, not a second start.
        outbox.sent.clear()
        relay.wakeClaim("watch", claim("watch-1"))
        assertEquals(true, outbox.answer())
        relay.wakeClaim("watch", claim("watch-2"))
        assertEquals(false, outbox.answer())
        assertNull(WakeClaim("x").granted)
    }

    @Test
    fun theWatchsClaimOfTheSameWordsArrivingLateIsNotASecondStart() = runTest {
        val (relay, outbox, _) = setup()
        // The phone finalises the utterance and starts on it; its voice is soon over.
        assertTrue(relay.wakeClaims.claim(WatchRelay.PHONE_CLAIM_PREFIX + "1"))
        // The watch's claim for the same words comes 1.5 s later: judged by when it came here, it's the same utterance.
        claimTime += 1_500
        relay.wakeClaim("watch", claim("watch-1"))
        assertEquals(false, outbox.answer(), "one start")
    }

    @Test
    fun aWatchWakeDuringPhoneVoiceStartedByHandIsTurnedDown() = runTest {
        val (relay, outbox, _) = setup()
        // Voice started by hand on the phone holds no claim, but the watch doesn't start beside it.
        var phoneVoice = true
        relay.phoneVoiceGoing = { phoneVoice }
        relay.wakeClaim("watch", claim("watch-1"))
        assertEquals(false, outbox.answer())
        phoneVoice = false
        relay.wakeClaim("watch", claim("watch-2"))
        assertEquals(true, outbox.answer())
    }

    @Test
    fun aGrantedWatchRequestIsRefusedIfPhoneVoiceStartedMeanwhile() = runTest {
        var phoneVoice = false
        var transcriptions = 0
        val (relay, outbox, _) = setup { transcriptions++ }
        relay.phoneVoiceGoing = { phoneVoice }
        relay.wakeClaim("watch", claim("watch-1"))
        assertEquals(true, outbox.answer())
        phoneVoice = true

        relay.ask("watch", WatchAsk("ask", chatId = "stored", scope = scope, wakeClaim = "watch-1"), byteArrayOf(1))

        assertEquals(ReplyPhase.Failed, outbox.reply("ask").phase)
        assertEquals(0, transcriptions)
        assertNull(relay.session.value)
        phoneVoice = false
        assertFalse(relay.wakeClaims.claim(WatchRelay.PHONE_CLAIM_PREFIX + "1"))
        claimTime += WAKE_CLAIM_TTL_MS
        assertTrue(relay.wakeClaims.claim(WatchRelay.PHONE_CLAIM_PREFIX + "2"))
    }

    @Test
    fun aWatchThatCantStartInItsChatNeverTakesTheUtteranceFromThePhone() = runTest {
        val (relay, outbox, _) = setup()
        gone += "deleted"
        // The watch's chat was deleted elsewhere: turned down before it's claimed...
        relay.wakeClaim("watch", claim("watch-1", chatId = "deleted"))
        assertEquals(false, outbox.answer())
        // ...so the phone's own final hypothesis of the same words starts there: one start, not none.
        assertTrue(relay.wakeClaims.claim(WatchRelay.PHONE_CLAIM_PREFIX + "1"))
        claimTime += WAKE_CLAIM_TTL_MS
        // No chat selected, or one of another profile's: the same.
        relay.wakeClaim("watch", claim("watch-2", chatId = null))
        assertEquals(false, outbox.answer(), "no chat selected: none is made")
        relay.wakeClaim("watch", claim("watch-3", scope = scope.copy(profile = "other")))
        assertEquals(false, outbox.answer())
        assertTrue(relay.wakeClaims.claim(WatchRelay.PHONE_CLAIM_PREFIX + "2"))
    }

    @Test
    fun aWatchThatGaveUpLetsItsClaimGoAndThePhonesVoiceHoldsItsOwn() = runTest {
        val (relay, outbox, _) = setup()
        relay.wakeClaim("watch", claim("watch-1"))
        assertEquals(true, outbox.answer())
        // The grant reached the watch too late: it gave up, didn't start, and says so. Not answered.
        relay.wakeClaim("watch", WakeClaim("watch-1", withdrawn = true))
        // Given its turn, the relay sends nothing back.
        delay(100)
        assertTrue(outbox.sent.none { it.first == WearPaths.WAKE_CLAIM }, "a withdrawal isn't answered")
        // The phone's own final hypothesis of the same words now starts it: one start, not none.
        var phoneVoice = true
        relay.phoneVoiceGoing = { phoneVoice }
        assertTrue(relay.wakeClaims.claim(WatchRelay.PHONE_CLAIM_PREFIX + "1"))
        // The watch's final hypothesis of the same speech came 9 s late and its claim 1.5 s after that: with the phone's
        // voice still going, it isn't a second start.
        claimTime += 10_500
        relay.wakeClaim("watch", claim("watch-2"))
        assertEquals(false, outbox.answer())
        // The phone's voice over: the watch's next claim is its own.
        phoneVoice = false
        relay.wakeClaim("watch", claim("watch-3"))
        assertEquals(true, outbox.answer())
        // The watch sends its request: the taken claim still holds minutes past its setup window.
        assertNotNull(relay.wakeClaims.takeWatch("watch", "watch-3"))
        claimTime += 5 * 60_000
        assertFalse(relay.wakeClaims.claim(WatchRelay.PHONE_CLAIM_PREFIX + "2"), "the watch's start still going")
        relay.wakeClaim("watch", WakeClaim("watch-3", over = true))
        assertTrue(relay.wakeClaims.claim(WatchRelay.PHONE_CLAIM_PREFIX + "3"), "the watch is done: the phone may start")
        claimTime += WAKE_CLAIM_TTL_MS
        relay.wakeClaim("watch", claim("watch-4"))
        assertEquals(true, outbox.answer())
        assertNotNull(relay.wakeClaims.takeWatch("watch", "watch-4"))
        claimTime += 5 * 60_000
        assertFalse(relay.wakeClaims.claim(WatchRelay.PHONE_CLAIM_PREFIX + "4"), "the watch's start still going")
        // Its word that it was done lost on the way: the same watch claiming again shows it is.
        relay.wakeClaim("watch", claim("watch-5"))
        assertEquals(true, outbox.answer())
        relay.wakeClaim("watch", WakeClaim("watch-5", over = true))
        claimTime += WAKE_CLAIM_TTL_MS
        assertTrue(relay.wakeClaims.claim(WatchRelay.PHONE_CLAIM_PREFIX + "5"))
        // Withdrawn before its claim came: that claim isn't granted.
        relay.wakeClaim("watch", WakeClaim("watch-6", withdrawn = true))
        claimTime += 2 * WAKE_CLAIM_TTL_MS
        relay.wakeClaim("watch", claim("watch-6"))
        assertEquals(false, outbox.answer())
    }

    @Test
    fun anUnusedWatchGrantExpiresEvenWhileTheWatchIsReachable() = runTest {
        val (relay, outbox, _) = setup(onMessages = { claimTime += 2_000 })
        relay.wakeClaim("watch", claim("watch-1"))
        assertEquals(true, outbox.answer())

        claimTime += WATCH_RECORDING_MAX_MS + 60_000L - 1
        assertFalse(relay.wakeClaims.claim(WatchRelay.PHONE_CLAIM_PREFIX + "1"))
        claimTime++
        assertNull(relay.wakeClaims.takeWatch("watch", "watch-1"))
        assertTrue(relay.wakeClaims.claim(WatchRelay.PHONE_CLAIM_PREFIX + "2"))
    }

    @Test
    fun aWatchWhoseWordThatItsDoneIsLostLetsItsClaimGoWhenItDropsOut() = runTest {
        val (relay, outbox, _) = setup()
        relay.wakeClaim("watch", claim("watch-1"))
        assertEquals(true, outbox.answer())
        assertNotNull(relay.wakeClaims.takeWatch("watch", "watch-1"))
        // Its word that what it started is over never comes: minutes on, its claim still holds.
        claimTime += 5 * 60_000
        assertFalse(relay.wakeClaims.claim(WatchRelay.PHONE_CLAIM_PREFIX + "1"), "the watch's start may still be going")
        // Another watch out of reach doesn't let it go.
        relay.watchGone("other-watch")
        assertFalse(relay.wakeClaims.claim(WatchRelay.PHONE_CLAIM_PREFIX + "2"))
        // The watch that holds it out of reach: let go, and the phone's next phrase starts, once.
        relay.watchGone("watch")
        assertTrue(relay.wakeClaims.claim(WatchRelay.PHONE_CLAIM_PREFIX + "3"))
        assertFalse(relay.wakeClaims.claim(WatchRelay.PHONE_CLAIM_PREFIX + "4"), "the same words heard again aren't a second start")
    }

    @Test
    fun aWatchThatDropsOutDuringTheTargetLookupIsNotGranted() = runTest {
        val lookingUp = CompletableDeferred<Unit>()
        val finishLookup = CompletableDeferred<Unit>()
        val (relay, outbox, _) = setup(onMessages = {
            lookingUp.complete(Unit)
            finishLookup.await()
        })
        relay.wakeClaim("watch", claim("watch-1"))
        withTimeout(5_000) { lookingUp.await() }
        relay.watchGone("watch")
        finishLookup.complete(Unit)

        assertEquals(false, outbox.answer())
        assertTrue(relay.wakeClaims.claim(WatchRelay.PHONE_CLAIM_PREFIX + "1"))
    }

    @Test
    fun aWatchStartOverSoonStillHoldsTheSameWordsHeardLateOnThePhone() = runTest {
        val (relay, outbox, _) = setup()
        relay.wakeClaim("watch", claim("watch-1"))
        assertEquals(true, WearJson.decode<WakeClaim>(outbox.last(WearPaths.WAKE_CLAIM))!!.granted)
        // A short request, over within three seconds: the watch says so. Not answered.
        claimTime += 3_000
        outbox.sent.clear()
        relay.wakeClaim("watch", WakeClaim("watch-1", over = true))
        delay(100)
        assertTrue(outbox.sent.none { it.first == WearPaths.WAKE_CLAIM }, "not answered")
        // The phone's final hypothesis of the same words comes two seconds later: not a second start.
        claimTime += 2_000
        assertFalse(relay.wakeClaims.claim(WatchRelay.PHONE_CLAIM_PREFIX + "1"), "the same words, heard late on the phone")
        // Past the claim's time, the phone's next phrase is its own.
        claimTime += WAKE_CLAIM_TTL_MS
        assertTrue(relay.wakeClaims.claim(WatchRelay.PHONE_CLAIM_PREFIX + "2"))
    }
}
