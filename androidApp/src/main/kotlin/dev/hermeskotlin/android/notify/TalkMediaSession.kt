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
import dev.hermeskotlin.ui.voice.voiceKeyEvent
import org.koin.core.context.GlobalContext

/**
 * Android permission, competing-audio, and transient focus gate for hidden Talk.
 * Never requests audio focus during standby, fails closed when audio state cannot be verified,
 * yields to calls, Read aloud, and active media playback (without treating a pending microphone FGS hold as our own
 * playback), and stops hidden Talk on permanent or transient focus loss without restarting on regain.
 */
class AndroidTalkAudioGate(
    private val context: Context,
    private val readAloud: ReadAloudKeeper,
) : BackgroundTalkAudioGate {

    private val main = Handler(Looper.getMainLooper())
    private var focusRequest: AudioFocusRequest? = null
    private var focusListener: AudioManager.OnAudioFocusChangeListener? = null

    override fun hasMicrophonePermission(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    override fun competingAudioActive(): Boolean = runCatching {
        if (readAloud.holding) return true
        val audio = context.getSystemService(AudioManager::class.java) ?: return true
        val mode = audio.mode
        val inCall = mode == AudioManager.MODE_IN_CALL ||
            mode == AudioManager.MODE_IN_COMMUNICATION ||
            mode == AudioManager.MODE_RINGTONE ||
            (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && mode == AudioManager.MODE_CALL_SCREENING) ||
            (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                (mode == AudioManager.MODE_CALL_REDIRECT || mode == AudioManager.MODE_COMMUNICATION_REDIRECT))
        inCall || audio.isMusicActive
    }.getOrDefault(true)

    override fun acquireFocus(onFocusLost: () -> Unit): Boolean {
        if (focusRequest != null) return false
        val audio = context.getSystemService(AudioManager::class.java) ?: return false
        val listener = object : AudioManager.OnAudioFocusChangeListener {
            override fun onAudioFocusChange(change: Int) {
                // Callbacks can already be queued when this focus request is abandoned. Never affect its successor.
                if (focusListener !== this) return
                when (change) {
                    AudioManager.AUDIOFOCUS_LOSS,
                    AudioManager.AUDIOFOCUS_LOSS_TRANSIENT,
                    AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK,
                    -> onFocusLost()
                    // Gain never re-opens the microphone.
                }
            }
        }
        val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANT)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build(),
            )
            .setWillPauseWhenDucked(true)
            .setOnAudioFocusChangeListener(listener, main)
            .build()
        val granted = runCatching { audio.requestAudioFocus(request) }.getOrNull() == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        if (!granted) return false
        focusRequest = request
        focusListener = listener
        return true
    }

    override fun releaseFocus() {
        val request = focusRequest ?: return
        focusRequest = null
        focusListener = null
        runCatching {
            context.getSystemService(AudioManager::class.java)?.abandonAudioFocusRequest(request)
        }.onFailure { Log.w("TalkAudioGate", "Couldn't abandon Talk audio focus", it) }
    }
}

/**
 * First-party Android [MediaSession] entry for headset Talk presses while Kyllene's UI is hidden or locked.
 *
 * Talk does not claim media playback state to take button priority. On API 26+ the documented media-button selection
 * favors local playback ([routing rules](https://developer.android.com/media/legacy/media-buttons)); an active session
 * in [PlaybackState.STATE_STOPPED] is not a reliable cold/locked receiver or a guaranteed handoff from the Activity.
 * The private [TalkMediaButtonReceiver] is available only if the system chooses it; it is not a fallback from an
 * active session's rejected callback. On API 26–27, the direct callback fails closed because the platform has no
 * `getCurrentControllerInfo()`. The microphone FGS is subject to the normal Android background/while-in-use policy.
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
        return voiceKeyEvent(event, controller::onPress)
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
