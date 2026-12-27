package dev.hermeskotlin.ui.rooms

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.dp
import com.composeunstyled.theme.ColorScheme
import dev.hermeskotlin.core.rooms.Room
import dev.hermeskotlin.core.rooms.RoomMember
import dev.hermeskotlin.core.rooms.RoomPendingAction
import dev.hermeskotlin.core.rooms.RoomTurn
import dev.hermeskotlin.designsystem.HermesTheme
import dev.hermeskotlin.ui.bots.BotFaces
import dev.hermeskotlin.ui.inbox.Words
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Layout and desktop-keyboard proofs for room composer commands (`/status`, `/model`, `/new`):
 * the notice banner must never overlap the `/` popup or the status card, a tall status card must keep the
 * composer on-screen in a short window, and Desktop Enter must run an exact command instead of swallowing it.
 */
@OptIn(ExperimentalTestApi::class)
class RoomCommandsUiTest {

    private class Actions : RoomActions {
        override val composer = TextFieldState()
        var sends = 0
        override fun send() {
            sends++
        }
        override fun stop() = Unit
        override fun loadEarlier() = Unit
        override fun approve(action: RoomPendingAction, choice: String) = Unit
        override fun retry(action: RoomPendingAction) = Unit
        override fun renameRoom(room: Room, name: String) = Unit
        override fun deleteRoom(room: Room) = Unit
        override fun dismissRoomNotice() = Unit
    }

    private fun members(count: Int = 2) = (1..count).map { i ->
        RoomMember(memberId = "bot$i", profile = "bot$i", handle = "bot$i", displayName = "Bot $i")
    }

    @Test
    fun noticeBannerDoesNotOverlapSlashSuggestions() = runComposeUiTest {
        val actions = Actions()
        actions.composer.setTextAndPlaceCursorAtEnd("/model")
        val room = OpenRoom(
            room = Room(roomId = "r1", name = "Room", members = members()),
            loading = false,
            notice = Words.Raw("Name one member to change: /model @name"),
        )
        setContent {
            HermesTheme(ColorScheme.Light) {
                Box(Modifier.size(360.dp, 640.dp)) {
                    RoomView(room, actions, BotFaces(), onOpenSidebar = {}, onBack = {})
                }
            }
        }
        waitForIdle()

        val bannerBounds = onNodeWithText("Name one member to change: /model @name").getUnclippedBoundsInRoot()
        val suggestionBounds = onNodeWithText("Change a member", substring = true).getUnclippedBoundsInRoot()
        assertTrue(
            bannerBounds.bottom <= suggestionBounds.top,
            "Notice banner ($bannerBounds) overlaps slash suggestions ($suggestionBounds)",
        )
    }

    @Test
    fun noticeBannerDoesNotOverlapStatusCard() = runComposeUiTest {
        val actions = Actions()
        val roster = members(2)
        val room = OpenRoom(
            room = Room(roomId = "r1", name = "Room", members = roster),
            loading = false,
            notice = Words.Raw("Name one member to change: /model @name"),
            status = roster.map { RoomMemberStatus(it, turn = RoomTurn.Idle, usageLoading = false) },
        )
        setContent {
            HermesTheme(ColorScheme.Light) {
                Box(Modifier.size(360.dp, 640.dp)) {
                    RoomView(room, actions, BotFaces(), onOpenSidebar = {}, onBack = {})
                }
            }
        }
        waitForIdle()

        val bannerBounds = onNodeWithText("Name one member to change: /model @name").getUnclippedBoundsInRoot()
        val statusTitleBounds = onNodeWithText("Status").getUnclippedBoundsInRoot()
        assertTrue(
            bannerBounds.bottom <= statusTitleBounds.top,
            "Notice banner ($bannerBounds) overlaps status card ($statusTitleBounds)",
        )
    }

    @Test
    fun statusCardKeepsComposerVisibleInShortWindow() = runComposeUiTest {
        val actions = Actions()
        val roster = members(6)
        val room = OpenRoom(
            room = Room(roomId = "r1", name = "Room", members = roster),
            loading = false,
            status = roster.map { RoomMemberStatus(it, turn = RoomTurn.Idle, usageLoading = false) },
        )
        setContent {
            HermesTheme(ColorScheme.Light) {
                // Short landscape viewport height.
                Box(Modifier.size(640.dp, 360.dp)) {
                    RoomView(room, actions, BotFaces(), onOpenSidebar = {}, onBack = {})
                }
            }
        }
        waitForIdle()

        val composer = onNodeWithText("Message the room")
        composer.assertIsDisplayed()
        val composerBounds = composer.getUnclippedBoundsInRoot()
        assertTrue(
            composerBounds.bottom <= 360.dp,
            "Status card pushed composer off screen: $composerBounds",
        )
    }

    @Test
    fun desktopEnterSendsExactRoomCommandWithoutArrowSelectionAndTabCompletes() = runComposeUiTest {
        val actions = Actions()
        actions.composer.setTextAndPlaceCursorAtEnd("/status")
        val room = OpenRoom(
            room = Room(roomId = "r1", name = "Room", members = members()),
            loading = false,
        )
        setContent {
            HermesTheme(ColorScheme.Light) {
                Box(Modifier.size(640.dp, 640.dp)) {
                    RoomView(room, actions, BotFaces(), onOpenSidebar = {}, onBack = {})
                }
            }
        }
        waitForIdle()

        val field = onNode(hasSetTextAction())
        field.requestFocus()
        waitForIdle()
        field.performKeyInput { pressKey(Key.Enter) }
        waitForIdle()

        assertEquals(1, actions.sends, "Enter on exact /status should send instead of inserting a trailing space")
        assertEquals("/status", actions.composer.text.toString())

        // Tab still completes the first matching suggestion.
        actions.composer.setTextAndPlaceCursorAtEnd("/mod")
        waitForIdle()
        field.performKeyInput { pressKey(Key.Tab) }
        waitForIdle()
        assertEquals("/model ", actions.composer.text.toString())
        assertEquals(1, actions.sends)
    }
}
