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
        val old = HermesJson.decodeFromString(AppSettings.serializer(), """{"phoneLive":true}""")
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
}
