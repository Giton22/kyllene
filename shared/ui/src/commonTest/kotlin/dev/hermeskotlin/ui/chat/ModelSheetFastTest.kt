package dev.hermeskotlin.ui.chat

import dev.hermeskotlin.core.chat.ChatState
import dev.hermeskotlin.core.models.ModelOption
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ModelSheetFastTest {
    private val fastModel = ModelOption("m1", "p1", fast = true)
    private val plainModel = ModelOption("m2", "p1")

    @Test
    fun aChatsOwnSettingWinsOverTheProfiles() {
        assertFalse(ChatState(fast = false, profileFast = true).fastShown(fastModel))
        assertTrue(ChatState(fast = true, profileFast = false).fastShown(fastModel))
    }

    @Test
    fun aNewChatShowsTheProfilesTierOnAFastModel() {
        assertTrue(ChatState(profileFast = true).fastShown(fastModel))
        assertFalse(ChatState(profileFast = false).fastShown(fastModel))
    }

    @Test
    fun aModelWithoutFastModeOrUnknownShowsNoProfileTier() {
        assertFalse(ChatState(profileFast = true).fastShown(plainModel))
        assertFalse(ChatState(profileFast = true).fastShown(null))
    }

    @Test
    fun withNeitherKnownFastShowsOff() {
        assertFalse(ChatState().fastShown(fastModel))
    }
}
