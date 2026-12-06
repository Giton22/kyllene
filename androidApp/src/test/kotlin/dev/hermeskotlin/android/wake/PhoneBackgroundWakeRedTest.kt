package dev.hermeskotlin.android.wake

import android.Manifest
import android.app.Activity
import android.app.Application
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.content.pm.ServiceInfo
import android.os.Looper
import android.os.PowerManager
import android.speech.RecognitionService
import dev.hermeskotlin.android.notify.AppVisibility
import dev.hermeskotlin.android.notify.RestartReceiver
import dev.hermeskotlin.android.notify.VoiceCallService
import dev.hermeskotlin.core.auth.AuthApi
import dev.hermeskotlin.core.auth.PersistentCookiesStorage
import dev.hermeskotlin.core.bots.BotChats
import dev.hermeskotlin.core.bots.BotsApi
import dev.hermeskotlin.core.chat.ChatHost
import dev.hermeskotlin.core.connection.GatewayConnection
import dev.hermeskotlin.core.gateway.GatewayRepository
import dev.hermeskotlin.core.network.createHttpClient
import dev.hermeskotlin.core.profiles.ProfileStore
import dev.hermeskotlin.core.profiles.ProfilesApi
import dev.hermeskotlin.core.sessions.SessionsApi
import dev.hermeskotlin.core.settings.AppSettings
import dev.hermeskotlin.core.settings.SettingsStore
import dev.hermeskotlin.core.storage.InMemoryKeyValueStore
import dev.hermeskotlin.core.voice.AudioApi
import dev.hermeskotlin.core.voice.Recording
import dev.hermeskotlin.core.voice.SpeechPlayer
import dev.hermeskotlin.core.voice.SpokenAudio
import dev.hermeskotlin.core.voice.VoiceActivity
import dev.hermeskotlin.core.voice.VoiceRecorder
import dev.hermeskotlin.core.wear.WatchOutbox
import dev.hermeskotlin.core.wear.WatchRelay
import dev.hermeskotlin.ui.voice.VoiceController
import dev.hermeskotlin.ui.voice.VoiceMedia
import dev.hermeskotlin.ui.voice.WakeTarget
import dev.hermeskotlin.wearlink.AndroidWakeRecognizer
import dev.hermeskotlin.wearlink.WAKE_PLAYBACK_COOLDOWN_MS
import io.ktor.client.engine.mock.MockEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSpeechRecognizer
import java.time.Duration

/**
 * #661 Phase 1 RED + guardrail tests at the real Android Phone entry boundary:
 * - Merged manifest typed microphone FGS declaration distinct from [VoiceCallService].
 * - [PhoneWakeController] + [AppVisibility] + [Intent.ACTION_SCREEN_OFF]/[Intent.ACTION_SCREEN_ON] receiver
 *   and [AndroidWakeRecognizer] boundary across visible->hidden transitions with absent Activity/ViewModel.
 * - Default OFF preservation, foreground preservation, no off-device fallback from hidden mode,
 *   no boot start ([RestartReceiver]), and no invented chat session on unknown/stale state.
 */
@OptIn(ExperimentalSerializationApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class PhoneBackgroundWakeRedTest {

    private val app: Application = RuntimeEnvironment.getApplication()
    private val powerManager: PowerManager = app.getSystemService(PowerManager::class.java)
    private val defaultEncodingJson = Json {
        encodeDefaults = true
        ignoreUnknownKeys = true
    }

    private val scopes = mutableListOf<CoroutineScope>()
    private val wakeOwners = mutableListOf<Any>()
    private val stores = mutableListOf<SettingsStore>()

    @After
    fun tearDown() {
        stores.forEach { it.update { AppSettings() } }
        wakeOwners.forEach { owner ->
            WakeTarget.resumed(owner, false)
            WakeTarget.unbind(owner)
        }
        wakeOwners.clear()
        VoiceMedia.wakeHolds(false)
        idle()
        scopes.forEach { it.cancel() }
        scopes.clear()
        stores.clear()
    }

    private fun idle(ms: Long = 0L) {
        val looper = shadowOf(Looper.getMainLooper())
        if (ms > 0L) looper.idleFor(Duration.ofMillis(ms)) else looper.idle()
    }

    private fun recognitionService(pkg: String, name: String) {
        val info = ResolveInfo().apply {
            serviceInfo = ServiceInfo().apply {
                packageName = pkg
                this.name = name
            }
        }
        shadowOf(app.packageManager).addResolveInfoForIntent(Intent(RecognitionService.SERVICE_INTERFACE), info)
    }

    private fun phoneBackgroundWakeKey(): String? {
        val descriptor = AppSettings.serializer().descriptor
        return (0 until descriptor.elementsCount)
            .filter { descriptor.getElementDescriptor(it).kind == PrimitiveKind.BOOLEAN }
            .map { descriptor.getElementName(it) }
            .firstOrNull { name ->
                name != "phoneWake" &&
                    name != "watchWake" &&
                    name.contains("wake", ignoreCase = true) &&
                    !name.contains("watch", ignoreCase = true)
            }
    }

    private fun withBackgroundWakeEnabled(base: AppSettings, key: String): AppSettings {
        val encoded = defaultEncodingJson.encodeToJsonElement(AppSettings.serializer(), base).jsonObject
        return defaultEncodingJson.decodeFromJsonElement(
            AppSettings.serializer(),
            JsonObject(encoded + (key to JsonPrimitive(true))),
        )
    }

    private class Harness(
        val scope: CoroutineScope,
        val settings: SettingsStore,
        val visibility: AppVisibility,
        val host: ChatHost,
        val relay: WatchRelay,
        val audio: AudioApi,
        val controller: PhoneWakeController,
    )

    private fun createHarness(): Harness {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate).also { scopes += it }
        val settings = SettingsStore(InMemoryKeyValueStore(), scope).also { stores += it }
        val visibility = AppVisibility(app)
        val cookies = PersistentCookiesStorage(InMemoryKeyValueStore())
        val http = createHttpClient(MockEngine { error("no network in wake boundary test") }, cookies)
        val auth = AuthApi(http, cookies)
        val connection = GatewayConnection(auth, { _, _ -> error("no websocket in wake boundary test") }, scope)
        val sessions = SessionsApi(http)
        val audio = AudioApi(http)
        val host = ChatHost(connection, sessions, scope)
        val bots = BotsApi(connection)
        val outbox = object : WatchOutbox {
            override suspend fun send(node: String, path: String, data: ByteArray): Boolean = false
            override suspend fun stream(node: String, path: String, data: ByteArray): Boolean = false
        }
        val relay = WatchRelay(
            gateways = GatewayRepository(InMemoryKeyValueStore()),
            auth = auth,
            profiles = ProfileStore(InMemoryKeyValueStore()),
            connection = connection,
            sessions = sessions,
            audio = audio,
            host = host,
            appScope = scope,
            outbox = outbox,
            bots = bots,
            botChats = BotChats(bots),
            settings = settings,
            profilesApi = ProfilesApi(http),
        )
        val controller = PhoneWakeController(app, settings, visibility, relay)
        return Harness(scope, settings, visibility, host, relay, audio, controller)
    }

    private class NoOpRecorder : VoiceRecorder {
        override suspend fun record(activity: VoiceActivity, onLevel: (Float) -> Unit, onSpeech: () -> Unit): Recording =
            Recording(byteArrayOf(), "audio/wav", false)

        override fun finish() = Unit
    }

    private class NoOpPlayer : SpeechPlayer {
        override suspend fun play(audio: SpokenAudio) = Unit
    }

    @Suppress("DEPRECATION")
    @Test
    fun phoneManifestDeclaresDedicatedNonExportedMicrophoneFgsForBackgroundWake() {
        val pkgInfo = app.packageManager.getPackageInfo(
            app.packageName,
            PackageManager.GET_SERVICES or PackageManager.GET_PERMISSIONS,
        )
        val permissions = pkgInfo.requestedPermissions.orEmpty().toSet()
        assertTrue(Manifest.permission.FOREGROUND_SERVICE in permissions)
        assertTrue(Manifest.permission.FOREGROUND_SERVICE_MICROPHONE in permissions)

        val wakeMicServices = pkgInfo.services.orEmpty().filter { info ->
            !info.exported &&
                (info.foregroundServiceType and ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE) != 0 &&
                info.name != VoiceCallService::class.java.name &&
                !info.name.endsWith(".VoiceCallService")
        }
        assertTrue(
            "#661: androidApp manifest must declare a dedicated non-exported foregroundServiceType=\"microphone\" " +
                "service for Background wake phrase (distinct from VoiceCallService)",
            wakeMicServices.isNotEmpty(),
        )
    }

    @Test
    fun phoneVisibleToHiddenScreenOffToOnWithExplicitOptInArmsDedicatedMicrophoneFgsWithoutActivityOrViewModel() {
        shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO)
        shadowOf(powerManager).setIsInteractive(true)
        recognitionService("com.example.speech", "com.example.speech.Recognizer")

        val h = createHarness()
        h.controller.start()
        idle()

        val activity = Robolectric.buildActivity(Activity::class.java).create().start()
        assertTrue(h.visibility.visible.value)
        assertFalse("test starts with no ChatScreen/ViewModel bound", WakeTarget.canWake)

        val optInKey = phoneBackgroundWakeKey()
        assertNotNull(
            "#661: AppSettings must expose an explicit Phone background-wake opt-in boolean",
            optInKey,
        )

        h.settings.update {
            withBackgroundWakeEnabled(
                it.copy(phoneWake = true, wakePhrases = "nova", wakeEndSilenceMs = 2_500),
                optInKey!!,
            )
        }
        idle(1_000)

        val startedFgs = shadowOf(app).nextStartedService
        assertNotNull(
            "#661: Explicit Phone background-wake opt-in while an eligible activity is visible must start a typed microphone FGS",
            startedFgs,
        )
        assertFalse(
            "Background wake standby must use a dedicated FGS, not VoiceCallService",
            startedFgs?.component?.className == VoiceCallService::class.java.name,
        )

        // Visible -> hidden with no running Activity/ViewModel, then screen OFF -> ON.
        activity.stop()
        assertFalse(h.visibility.visible.value)
        idle(WAKE_PLAYBACK_COOLDOWN_MS + 1_000L)

        shadowOf(powerManager).setIsInteractive(false)
        app.sendBroadcast(Intent(Intent.ACTION_SCREEN_OFF))
        idle(200)

        shadowOf(powerManager).setIsInteractive(true)
        app.sendBroadcast(Intent(Intent.ACTION_SCREEN_ON))
        idle(1_000)

        // Hidden mode must never fall back to an off-device RecognitionService when on-device recognition is unavailable.
        if (!AndroidWakeRecognizer.platformOnDevice(app)) {
            assertNull(
                "#661: Hidden background wake must not fall back to off-device RecognitionService",
                ShadowSpeechRecognizer.getLatestSpeechRecognizer(),
            )
        }
    }

    @Test
    fun phoneDefaultOffHiddenScreenOffToOnDoesNotStartFgsOrOpenRecognizer() {
        shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO)
        shadowOf(powerManager).setIsInteractive(true)
        recognitionService("com.example.speech", "com.example.speech.Recognizer")

        val h = createHarness()
        h.settings.update { it.copy(phoneWake = true, wakePhrases = "nova") }
        h.controller.start()
        idle()

        val activity = Robolectric.buildActivity(Activity::class.java).create().start()
        assertTrue(h.visibility.visible.value)
        activity.stop()
        assertFalse(h.visibility.visible.value)
        idle(WAKE_PLAYBACK_COOLDOWN_MS + 1_000L)

        shadowOf(powerManager).setIsInteractive(false)
        app.sendBroadcast(Intent(Intent.ACTION_SCREEN_OFF))
        idle(200)
        shadowOf(powerManager).setIsInteractive(true)
        app.sendBroadcast(Intent(Intent.ACTION_SCREEN_ON))
        idle(2_000)

        assertNull("Default OFF background wake must not start any FGS", shadowOf(app).nextStartedService)
        assertNull("Default OFF background wake must not open recognizer while hidden", ShadowSpeechRecognizer.getLatestSpeechRecognizer())
    }

    @Test
    fun phoneForegroundWakeBehaviorPreservedAndNegativeControlsHold() {
        shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO)
        shadowOf(powerManager).setIsInteractive(true)
        recognitionService("com.example.speech", "com.example.speech.Recognizer")

        val h = createHarness()
        val owner = Any().also { wakeOwners += it }
        val voice = VoiceController(h.audio, NoOpRecorder(), NoOpPlayer(), h.scope, h.scope)
        WakeTarget.bind(owner, voice) { }
        WakeTarget.resumed(owner, true)

        // Empty phrases never open recognizer even while visible.
        h.settings.update { it.copy(phoneWake = true, wakePhrases = "") }
        h.controller.start()
        idle(WAKE_PLAYBACK_COOLDOWN_MS + 1_000L)
        val activity = Robolectric.buildActivity(Activity::class.java).create().start()
        idle(1_500)
        assertNull("Empty wake phrases must not open SpeechRecognizer", ShadowSpeechRecognizer.getLatestSpeechRecognizer())

        // With phrases configured and Activity visible, foreground wake still uses the installed recognizer.
        activity.stop()
        idle(100)
        h.settings.update { it.copy(phoneWake = true, wakePhrases = "nova") }
        idle(100)
        val foregroundActivity = Robolectric.buildActivity(Activity::class.java).create().start()
        idle(1_500)
        val foregroundRecognizer = ShadowSpeechRecognizer.getLatestSpeechRecognizer()
        assertNotNull("Existing foreground wake behavior must be preserved", foregroundRecognizer)
        assertNull("Foreground-only wake must not start any FGS", shadowOf(app).nextStartedService)
        foregroundActivity.stop()
        idle(200)
    }

    @Test
    fun phoneBootReceiverAndUnknownSessionNeverStartWakeFgsOrInventChat() {
        RestartReceiver().onReceive(app, Intent(Intent.ACTION_BOOT_COMPLETED))
        RestartReceiver().onReceive(app, Intent(Intent.ACTION_MY_PACKAGE_REPLACED))
        idle()
        assertNull("#661: Boot/package-replace must never start a wake FGS", shadowOf(app).nextStartedService)

        val h = createHarness()
        assertNull(h.host.session.value)
        assertFalse(WakeTarget.wake(2_000))
        assertEquals(null, h.host.session.value)
    }
}
