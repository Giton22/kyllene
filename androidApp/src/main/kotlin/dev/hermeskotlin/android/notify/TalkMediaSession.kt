package dev.hermeskotlin.android.notify

import android.Manifest
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.util.Log
import android.view.KeyEvent
import androidx.core.app.PendingIntentCompat
import androidx.core.content.ContextCompat
import dev.hermeskotlin.ui.voice.BackgroundTalkAudioGate
import dev.hermeskotlin.ui.voice.BackgroundTalkController
import org.koin.core.context.GlobalContext

/**
 * Android permission, competing-audio, and transient focus gate for hidden Talk.
 * Never requests audio focus during standby, and yields to calls, Read aloud, and active media playback.
 */
class AndroidTalkAudioGate(
    private val context: Context,
    private val readAloud: ReadAloudKeeper,
    private val voiceCall: VoiceCallKeeper,
) : BackgroundTalkAudioGate {

    private var focusRequest: AudioFocusRequest? = null
    private var focusLossHandler: (() -> Unit)? = null

    private val focusChanged = AudioManager.OnAudioFocusChangeListener { change ->
        if (change == AudioManager.AUDIOFOCUS_LOSS) {
            val onLost = focusLossHandler
            releaseFocus()
            onLost?.invoke()
        }
    }

    override fun hasMicrophonePermission(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    override fun competingAudioActive(): Boolean {
        val audio = context.getSystemService(AudioManager::class.java) ?: return true
        val mode = audio.mode
        val inCall = mode == AudioManager.MODE_IN_CALL ||
            mode == AudioManager.MODE_IN_COMMUNICATION ||
            mode == AudioManager.MODE_RINGTONE ||
            (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && mode == AudioManager.MODE_CALL_SCREENING)
        if (inCall) return true
        return audio.isMusicActive && !readAloud.holding && !voiceCall.holding
    }

    override fun acquireFocus(onFocusLost: () -> Unit): Boolean {
        val audio = context.getSystemService(AudioManager::class.java) ?: return false
        if (focusRequest != null) {
            focusLossHandler = onFocusLost
            return true
        }
        val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANT)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build(),
            )
            .setOnAudioFocusChangeListener(focusChanged)
            .build()
        val granted = audio.requestAudioFocus(request) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        if (granted) {
            focusRequest = request
            focusLossHandler = onFocusLost
        }
        return granted
    }

    override fun releaseFocus() {
        val request = focusRequest ?: return
        focusRequest = null
        focusLossHandler = null
        context.getSystemService(AudioManager::class.java)?.abandonAudioFocusRequest(request)
    }
}

/**
 * First-party Android [MediaSession] entry for headset Talk presses while Kyllene's UI is hidden or locked.
 *
 * Uses honest non-playing standby state ([PlaybackState.STATE_STOPPED], zero silent audio) so competing media players
 * keep Android's media-button priority, registers a private non-exported [TalkMediaButtonReceiver] for system routing,
 * and fails closed on absent, invalid, or untrusted [MediaSession] controllers. On API 26–27 where
 * `MediaSession.getCurrentControllerInfo()` does not exist, direct `MediaSession.Callback` calls fail closed and
 * system media-button routing relies on the private non-exported [TalkMediaButtonReceiver].
 */
class TalkMediaSession(
    private val context: Context,
    private val controller: BackgroundTalkController,
) {
    private val main = Handler(Looper.getMainLooper())
    private var started = false
    internal var mediaSession: MediaSession? = null
        private set
    internal var playbackState: PlaybackState? = null
        private set

    /** Returns `(uid, packageName)` for the active [MediaSession] IPC caller on API 28+, or null if unavailable. */
    internal var callerInfoProvider: () -> Pair<Int, String>? = ::readCurrentControllerInfo

    internal val callback: MediaSession.Callback = object : MediaSession.Callback() {
        override fun onMediaButtonEvent(mediaButtonIntent: Intent): Boolean {
            if (!isCurrentCallerTrusted()) return false
            return handleMediaButtonIntent(mediaButtonIntent)
        }

        override fun onStop() {
            if (!isCurrentCallerTrusted()) return
            controller.end()
        }
    }

    fun start() {
        if (started) return
        started = true
        controller.onStateChanged = ::sync
        controller.start()
        sync()
    }

    fun close() {
        started = false
        if (controller.onStateChanged == ::sync) controller.onStateChanged = null
        controller.stop()
        mediaSession?.isActive = false
        mediaSession?.release()
        mediaSession = null
        playbackState = null
    }

    fun sync() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            main.post(::sync)
            return
        }
        if (!started) return
        val active = controller.sessionShouldBeActive
        if (!active) {
            mediaSession?.let { session ->
                val state = standbyState()
                playbackState = state
                session.setPlaybackState(state)
                session.isActive = false
            }
            return
        }
        val session = ensureSession()
        val state = standbyState()
        playbackState = state
        session.setPlaybackState(state)
        session.isActive = true
    }

    internal fun handleMediaButtonIntent(intent: Intent?): Boolean {
        if (intent?.action != Intent.ACTION_MEDIA_BUTTON) return false
        val event = extractKeyEvent(intent) ?: return false
        if (!isTalkMediaKey(event.keyCode)) return false
        val down = when (event.action) {
            KeyEvent.ACTION_DOWN -> true
            KeyEvent.ACTION_UP -> false
            else -> return false
        }
        return controller.onPress(down = down, repeat = event.repeatCount, downTime = event.downTime, device = event.deviceId)
    }

    private fun ensureSession(): MediaSession {
        mediaSession?.let { return it }
        return MediaSession(context, SESSION_TAG).also { session ->
            session.setCallback(callback)
            bindPrivateMediaButtonReceiver(session)
            val state = standbyState()
            playbackState = state
            session.setPlaybackState(state)
            mediaSession = session
        }
    }

    private fun bindPrivateMediaButtonReceiver(session: MediaSession) {
        val receiver = ComponentName(context, TalkMediaButtonReceiver::class.java)
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                session.setMediaButtonBroadcastReceiver(receiver)
            } else {
                val intent = Intent(Intent.ACTION_MEDIA_BUTTON).setComponent(receiver)
                val pending = PendingIntentCompat.getBroadcast(context, 0, intent, PendingIntent.FLAG_UPDATE_CURRENT, true)
                @Suppress("DEPRECATION")
                session.setMediaButtonReceiver(pending)
            }
        }.onFailure { e ->
            Log.w(TAG, "Couldn't bind private media-button receiver", e)
        }
    }

    private fun isCurrentCallerTrusted(): Boolean {
        val caller = callerInfoProvider() ?: return false
        return isTrustedCaller(
            uid = caller.first,
            packageName = caller.second,
            ownUid = Process.myUid(),
            isPlatformSigned = ::isPlatformSignedUid,
        )
    }

    private fun isPlatformSignedUid(uid: Int, packageName: String): Boolean {
        if (uid < 0 || packageName.isBlank()) return false
        val pm = context.packageManager
        val packages = pm.getPackagesForUid(uid) ?: return false
        if (packageName !in packages) return false
        return pm.checkSignatures("android", packageName) == PackageManager.SIGNATURE_MATCH
    }

    private fun readCurrentControllerInfo(): Pair<Int, String>? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return null
        val session = mediaSession ?: return null
        return runCatching {
            val info = session.currentControllerInfo
            info.uid to info.packageName
        }.getOrNull()
    }

    private fun standbyState(): PlaybackState = PlaybackState.Builder()
        .setActions(PlaybackState.ACTION_PLAY_PAUSE or PlaybackState.ACTION_PLAY or PlaybackState.ACTION_STOP)
        .setState(PlaybackState.STATE_STOPPED, PlaybackState.PLAYBACK_POSITION_UNKNOWN, 0f)
        .build()

    companion object {
        private const val TAG = "TalkMediaSession"
        private const val SESSION_TAG = "Talk"

        internal fun isTalkMediaKey(keyCode: Int): Boolean = when (keyCode) {
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
            KeyEvent.KEYCODE_HEADSETHOOK,
            KeyEvent.KEYCODE_MEDIA_PLAY,
            KeyEvent.KEYCODE_MEDIA_PAUSE,
            -> true
            else -> false
        }

        internal fun extractKeyEvent(intent: Intent): KeyEvent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(Intent.EXTRA_KEY_EVENT, KeyEvent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(Intent.EXTRA_KEY_EVENT)
        }

        /**
         * Allows only Kyllene's own UID, stable Android system/Bluetooth UIDs (`SYSTEM_UID`, `BLUETOOTH_UID`, `0`),
         * or a verified platform-signed SystemUI/Bluetooth controller. Rejects unknown/negative UIDs and any ordinary
         * third-party app UID regardless of claimed `com.android.*` package name.
         */
        internal fun isTrustedCaller(
            uid: Int,
            packageName: String,
            ownUid: Int,
            isPlatformSigned: (Int, String) -> Boolean = { _, _ -> false },
        ): Boolean {
            if (uid < 0) return false
            if (uid == ownUid) return true
            if (uid == Process.SYSTEM_UID || uid == Process.BLUETOOTH_UID || uid == 0) return true
            return (packageName == "com.android.systemui" || packageName == "com.android.bluetooth") &&
                isPlatformSigned(uid, packageName)
        }
    }
}

/**
 * Private (`android:exported="false"`) broadcast receiver registered with [TalkMediaSession] for system-routed
 * `ACTION_MEDIA_BUTTON` delivery. Third-party apps cannot send intents to this receiver, and malformed or non-Talk
 * intents are ignored.
 */
class TalkMediaButtonReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != Intent.ACTION_MEDIA_BUTTON) return
        val session = GlobalContext.getOrNull()?.getOrNull<TalkMediaSession>() ?: return
        session.handleMediaButtonIntent(intent)
    }
}
