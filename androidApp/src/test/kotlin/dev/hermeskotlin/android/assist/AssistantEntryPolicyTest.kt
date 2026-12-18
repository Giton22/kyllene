package dev.hermeskotlin.android.assist

import dev.hermeskotlin.core.settings.AssistantLaunch
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Unit tests for [decideAssistantEntry] and [parseAssistantLaunch].
 *
 * Verifies backward-compatible panel default, panel permission-resume precedence,
 * active-call reveal precedence over fresh-session routing, and safe preference decoding.
 */
class AssistantEntryPolicyTest {

    @Test
    fun panelModeShowsPanelRegardlessOfActiveCall() {
        assertEquals(
            AssistantEntryAction.ShowPanel,
            decideAssistantEntry(isResume = false, mode = AssistantLaunch.Panel, activeVoiceCall = false),
        )
        assertEquals(
            AssistantEntryAction.ShowPanel,
            decideAssistantEntry(isResume = false, mode = AssistantLaunch.Panel, activeVoiceCall = true),
        )
    }

    @Test
    fun permissionResumeAlwaysShowsPanelEvenInVoiceMode() {
        assertEquals(
            AssistantEntryAction.ShowPanel,
            decideAssistantEntry(isResume = true, mode = AssistantLaunch.VoiceChat, activeVoiceCall = false),
        )
        assertEquals(
            AssistantEntryAction.ShowPanel,
            decideAssistantEntry(isResume = true, mode = AssistantLaunch.VoiceChat, activeVoiceCall = true),
        )
    }

    @Test
    fun voiceModeStartsFreshVoiceChatWhenNoCallIsActive() {
        assertEquals(
            AssistantEntryAction.StartFreshVoiceChat,
            decideAssistantEntry(isResume = false, mode = AssistantLaunch.VoiceChat, activeVoiceCall = false),
        )
    }

    @Test
    fun voiceModeRevealsActiveCallBeforeFreshSessionRouting() {
        assertEquals(
            AssistantEntryAction.RevealActiveCall,
            decideAssistantEntry(isResume = false, mode = AssistantLaunch.VoiceChat, activeVoiceCall = true),
        )
    }

    @Test
    fun parseAssistantLaunchFallsBackToPanelForMissingOrUnknownValues() {
        assertEquals(AssistantLaunch.Panel, parseAssistantLaunch(null))
        assertEquals(AssistantLaunch.Panel, parseAssistantLaunch(""))
        assertEquals(AssistantLaunch.Panel, parseAssistantLaunch("UnknownFutureMode"))
        assertEquals(AssistantLaunch.Panel, parseAssistantLaunch("Panel"))
        assertEquals(AssistantLaunch.VoiceChat, parseAssistantLaunch("VoiceChat"))
    }
}
