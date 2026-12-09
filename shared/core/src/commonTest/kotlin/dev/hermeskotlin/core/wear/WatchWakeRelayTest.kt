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
import dev.hermeskotlin.core.rpc.json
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
import dev.hermeskotlin.wearlink.WAKE_CLAIM_OPEN_MAX_MS
import dev.hermeskotlin.wearlink.WAKE_CLAIM_TTL_MS
import dev.hermeskotlin.wearlink.WakeClaim
import dev.hermeskotlin.wearlink.WakeEndSilence
import dev.hermeskotlin.wearlink.WatchWakeSettings
import dev.hermeskotlin.wearlink.WearJson
import dev.hermeskotlin.wearlink.WearPaths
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
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The phone's side of the watch's wake word, through the real [WatchRelay]. */
class WatchWakeRelayTest {
    /** The clock the relay judges wake claims by, moved on by hand. */
    private var claimTime = 0L

    private class Outbox : WatchOutbox {
        val sent = mutableListOf<Pair<String, ByteArray>>()
        override suspend fun send(node: String, path: String, data: ByteArray): Boolean { sent += path to data; return true }
        override suspend fun stream(node: String, path: String, data: ByteArray) = true
    }

    private suspend fun TestScope.setup(transcribe: suspend () -> Unit = {}): Triple<WatchRelay, Outbox, SettingsStore> {
        val store = InMemoryKeyValueStore()
        val gateway = FakeGateway(backgroundScope).apply {
            ready = { FakeGateway.QUIET_READY }
            http = { request ->
                if (request.url.encodedPath.endsWith("/transcribe")) transcribe()
                json("{}")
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
        return Triple(relay, outbox, settings)
    }

    private suspend fun Outbox.last(path: String): ByteArray {
        withTimeout(10_000) { while (sent.none { it.first == path }) delay(10) }
        return sent.last { it.first == path }.second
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
        relay.wakeClaim("watch", WakeClaim("watch-1"))
        val first = WearJson.decode<WakeClaim>(outbox.last(WearPaths.WAKE_CLAIM))!!
        assertEquals(WakeClaim("watch-1", true), first)
        // The phone heard the same words: turned down, so the request goes once.
        assertFalse(relay.wakeClaims.claim("phone-1"))
        // The watch's claim asked again (a retry of the same message) gets the same answer, not a second start.
        outbox.sent.clear()
        relay.wakeClaim("watch", WakeClaim("watch-1"))
        assertTrue(WearJson.decode<WakeClaim>(outbox.last(WearPaths.WAKE_CLAIM))!!.granted == true)
        outbox.sent.clear()
        relay.wakeClaim("watch", WakeClaim("watch-2"))
        assertEquals(false, WearJson.decode<WakeClaim>(outbox.last(WearPaths.WAKE_CLAIM))!!.granted)
        assertNull(WakeClaim("x").granted)
    }

    @Test
    fun aWatchThatGaveUpLetsItsClaimGoAndThePhonesVoiceHoldsItsOwn() = runTest {
        val (relay, outbox, _) = setup()
        relay.wakeClaim("watch", WakeClaim("watch-1"))
        assertEquals(true, WearJson.decode<WakeClaim>(outbox.last(WearPaths.WAKE_CLAIM))!!.granted)
        // The grant reached the watch too late: it gave up, didn't start, and says so. Not answered.
        outbox.sent.clear()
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
        outbox.sent.clear()
        relay.wakeClaim("watch", WakeClaim("watch-2"))
        assertEquals(false, WearJson.decode<WakeClaim>(outbox.last(WearPaths.WAKE_CLAIM))!!.granted)
        // The phone's voice over: the watch's next claim is its own.
        phoneVoice = false
        outbox.sent.clear()
        relay.wakeClaim("watch", WakeClaim("watch-3"))
        assertEquals(true, WearJson.decode<WakeClaim>(outbox.last(WearPaths.WAKE_CLAIM))!!.granted)
        // The watch records, sends and plays its reply locally: its claim holds past the claim's time until it says it's
        // done, so the phone doesn't start beside it on a phrase it hears meanwhile.
        claimTime += 30_000
        assertFalse(relay.wakeClaims.claim(WatchRelay.PHONE_CLAIM_PREFIX + "2"), "the watch's start still going")
        relay.wakeClaim("watch", WakeClaim("watch-3", over = true))
        assertTrue(relay.wakeClaims.claim(WatchRelay.PHONE_CLAIM_PREFIX + "3"), "the watch is done: the phone may start")
        // A watch that never says so (an older one, or the message lost) holds it a minute at most.
        phoneVoice = false
        claimTime += WAKE_CLAIM_TTL_MS
        outbox.sent.clear()
        relay.wakeClaim("watch", WakeClaim("watch-4"))
        assertEquals(true, WearJson.decode<WakeClaim>(outbox.last(WearPaths.WAKE_CLAIM))!!.granted)
        claimTime += 30_000
        assertFalse(relay.wakeClaims.claim(WatchRelay.PHONE_CLAIM_PREFIX + "4"))
        claimTime += WAKE_CLAIM_OPEN_MAX_MS
        assertTrue(relay.wakeClaims.claim(WatchRelay.PHONE_CLAIM_PREFIX + "5"))
        // Withdrawn before its claim came: that claim isn't granted.
        relay.wakeClaim("watch", WakeClaim("watch-5", withdrawn = true))
        claimTime += 2 * WAKE_CLAIM_TTL_MS
        outbox.sent.clear()
        relay.wakeClaim("watch", WakeClaim("watch-5"))
        assertEquals(false, WearJson.decode<WakeClaim>(outbox.last(WearPaths.WAKE_CLAIM))!!.granted)
    }

    @Test
    fun aWatchStartOverSoonStillHoldsTheSameWordsHeardLateOnThePhone() = runTest {
        val (relay, outbox, _) = setup()
        relay.wakeClaim("watch", WakeClaim("watch-1"))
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
