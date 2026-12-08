package dev.hermeskotlin.ui.voice

import android.view.KeyEvent

/** The earphones' keys that work Talk ([VoiceButton]): play, pause, play/pause and a wired headset's hook. */
internal fun isVoiceKey(keyCode: Int): Boolean = when (keyCode) {
    KeyEvent.KEYCODE_MEDIA_PLAY,
    KeyEvent.KEYCODE_MEDIA_PAUSE,
    KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
    KeyEvent.KEYCODE_HEADSETHOOK,
    -> true
    else -> false
}

/**
 * One key event from the activity in front (onKeyDown and onKeyUp) or a platform media-button entry to [press]:
 * true when Talk took it. Android hands media keys to the foreground activity first and, when it doesn't take them,
 * to a media session (https://developer.android.com/media/legacy/media-buttons), so a key Talk lets go reaches music
 * as before.
 */
fun voiceKeyEvent(event: KeyEvent, press: (Boolean, Int, Long, Int, Boolean) -> Boolean = VoiceButton::press): Boolean {
    if (!isVoiceKey(event.keyCode)) return false
    if (event.action != KeyEvent.ACTION_DOWN && event.action != KeyEvent.ACTION_UP) return false
    val fromEventTime = event.downTime <= 0L
    val time = if (fromEventTime) event.eventTime.coerceAtLeast(0L) else event.downTime
    return press(event.action == KeyEvent.ACTION_DOWN, event.repeatCount, time, event.deviceId, fromEventTime)
}
