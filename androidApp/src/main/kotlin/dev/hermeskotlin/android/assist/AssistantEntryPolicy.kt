package dev.hermeskotlin.android.assist

import dev.hermeskotlin.core.settings.AssistantLaunch

/**
 * Pure entry-routing policy for Android digital assistant invocations ([HeraldAssistSession]).
 *
 * Why: [HeraldAssistSession.onPrepareShow] and [HeraldAssistSession.onShow] must decide synchronously
 * whether to show the floating assistant panel, reveal an already-active voice call, or launch a fresh
 * full-duplex voice conversation in [dev.hermeskotlin.android.HeraldActivity]. Keeping the decision pure
 * makes the precedence rules testable without Android framework mocks.
 *
 * Design notes and gotchas:
 * - [isResume] (`HeraldAssistService.EXTRA_RESUME`) always takes precedence so panel microphone-permission
 *   resume never unexpectedly bounces into direct voice mode.
 * - [activeVoiceCall] is checked before fresh-session routing so invoking the assistant during an active
 *   or connecting call reveals it instead of creating a duplicate chat or acquiring a second microphone.
 * - Unknown or missing mirrored preference values always fall back to [AssistantLaunch.Panel].
 */
enum class AssistantEntryAction {
    /** Show the existing floating assistant panel over the current app. */
    ShowPanel,

    /** Bring the already-active or connecting voice call forward without creating a new chat. */
    RevealActiveCall,

    /** Launch Kyllene into a new chat on the active gateway/profile and start voice automatically. */
    StartFreshVoiceChat,
}

/**
 * Decides how [HeraldAssistSession] handles an assistant invocation given whether this is a panel
 * permission resume ([isResume]), the user's configured [mode], and whether a voice call is already
 * active or starting ([activeVoiceCall]).
 */
fun decideAssistantEntry(
    isResume: Boolean,
    mode: AssistantLaunch,
    activeVoiceCall: Boolean,
): AssistantEntryAction = when {
    isResume -> AssistantEntryAction.ShowPanel
    mode == AssistantLaunch.Panel -> AssistantEntryAction.ShowPanel
    activeVoiceCall -> AssistantEntryAction.RevealActiveCall
    else -> AssistantEntryAction.StartFreshVoiceChat
}

/**
 * Decodes a mirrored `SharedPreferences` value into [AssistantLaunch], defaulting missing or unknown
 * values to [AssistantLaunch.Panel] to preserve backward compatibility.
 */
fun parseAssistantLaunch(raw: String?): AssistantLaunch =
    AssistantLaunch.entries.firstOrNull { it.name == raw } ?: AssistantLaunch.Panel

/** SharedPreferences mirror key (in `"window"` prefs) read synchronously by [HeraldAssistSession]. */
const val PREF_WINDOW_NAME = "window"
const val KEY_ASSISTANT_LAUNCH = "assistant_launch"
