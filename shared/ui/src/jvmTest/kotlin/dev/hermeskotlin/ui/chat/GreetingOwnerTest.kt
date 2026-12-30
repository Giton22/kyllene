package dev.hermeskotlin.ui.chat

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SkikoComposeUiTest
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isSelectable
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.v2.runSkikoComposeUiTest
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.composeunstyled.theme.ColorScheme
import dev.hermeskotlin.core.chat.ChatState
import dev.hermeskotlin.core.gateway.SavedGateway
import dev.hermeskotlin.core.sessions.KnownProfile
import dev.hermeskotlin.designsystem.AccentPalette
import dev.hermeskotlin.designsystem.LocalDesktopLayout
import dev.hermeskotlin.designsystem.hermesTheme
import dev.hermeskotlin.ui.preview.PreviewChatActions
import dev.hermeskotlin.ui.voice.DictationState
import dev.hermeskotlin.ui.voice.VoiceChatState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Whose a new chat is, on its greeting while the sidebar lists the chats of all profiles, and giving it to another. */
@OptIn(ExperimentalTestApi::class)
class GreetingOwnerTest {

    private val office = SavedGateway("https://office.example.ts.net", name = "Office")
    private val home = KnownProfile("default", "Home")
    private val research = KnownProfile("research", "Research")
    private val given = mutableListOf<String>()

    /** The button of a new chat of [owner] on the gateway "Attic", [down] from the top of a phone's screen. */
    private fun pill(
        owner: KnownProfile?, owners: List<KnownProfile> = listOf(home, research), gateways: List<SavedGateway> = emptyList(), down: Dp = 0.dp,
        test: SkikoComposeUiTest.() -> Unit,
    ) = runSkikoComposeUiTest(size = Size(400f, 800f)) {
        setContent {
            CompositionLocalProvider(LocalDesktopLayout provides false) {
                hermesTheme(AccentPalette.Blue)(ColorScheme.Dark) {
                    Box(Modifier.padding(top = down)) { OwnerPill(places(owner, owners, gateways), "Attic", unnamed = "Hermes · Attic") }
                }
            }
        }
        test()
    }

    private fun places(owner: KnownProfile?, owners: List<KnownProfile> = listOf(home, research), gateways: List<SavedGateway> = emptyList()) = GreetingPlaces(
        gateways = gateways, onGateway = { given += it.label }, owner = owner, owners = owners, ownerUnknown = owner == null,
        face = { _, size -> Box(Modifier.size(size)) }, onOwner = { given += it.name },
    )

    private fun SkikoComposeUiTest.tap(what: SemanticsMatcher) {
        onNode(what and hasClickAction()).performClick()
        waitForIdle()
    }

    @Test
    fun itSaysWhoseTheNewChatIsAndGivesItToTheOneTapped() = pill(research) {
        tap(hasText("Research"))
        onNode(hasText("Research") and isSelectable()).assertIsSelected()
        tap(hasText("Home"))
        assertEquals(listOf("default"), given)
        // The menu is closed again.
        onNode(hasText("Home")).assertDoesNotExist()
    }

    @Test
    fun theOneItIsOfAlreadyIsNoChange() = pill(home) {
        tap(hasText("Home"))
        tap(hasText("Home") and isSelectable())
        assertEquals(emptyList(), given)
    }

    @Test
    fun withOtherGatewaysToGoToItSaysWhichOneThisIs() = pill(home, gateways = listOf(office)) {
        tap(hasText("Home · Attic"))
        tap(hasText("Office"))
        assertEquals(listOf("Office"), given)
    }

    @Test
    fun whereItIsNotKnownWhoseTheNewChatIsItNamesNoneAndCanBeGivenToAny() = pill(null) {
        for (profile in listOf("Home", "Research")) {
            tap(hasText("Hermes · Attic"))
            for (each in listOf("Home", "Research")) onNode(hasText(each) and isSelectable()).assertIsNotSelected()
            tap(hasText(profile) and isSelectable())
        }
        assertEquals(listOf("default", "research"), given)
    }

    @Test
    fun theBarAndTheGreetingBothGiveAwayAChatWhoseProfileIsNotKnown() = runSkikoComposeUiTest(size = Size(400f, 800f)) {
        setContent {
            CompositionLocalProvider(LocalDesktopLayout provides false) {
                hermesTheme(AccentPalette.Blue)(ColorScheme.Dark) { NewChat("moving", places(null)) }
            }
        }
        val bar = hasText("Hermes · Attic") and hasText("New chat")
        for (button in listOf(bar, hasText("Hermes · Attic") and !hasText("New chat"))) {
            tap(button)
            tap(hasText("Home") and isSelectable())
        }
        assertEquals(listOf("default", "default"), given)
    }

    @Test
    fun howeverLongTheFirstMessageGetsItSaysWhoseTheNewChatIsAndGivesItToAnother() = runSkikoComposeUiTest(size = Size(800f, 520f)) {
        var typed by mutableStateOf("one line")
        setContent {
            // A desktop's sidebar doesn't say it either.
            CompositionLocalProvider(LocalDesktopLayout provides true) {
                hermesTheme(AccentPalette.Blue)(ColorScheme.Dark) { NewChat(typed, places(research)) }
            }
        }
        for (lines in listOf(1, 7, 14)) {
            typed = (1..lines).joinToString("\n") { "line $it" }
            waitForIdle()
            mainClock.advanceTimeBy(500)
            onNode(hasText("Research · Attic") and hasClickAction()).assertIsDisplayed()
            tap(hasText("Research · Attic"))
            tap(hasText("Home") and isSelectable())
        }
        assertEquals(listOf("default", "default", "default"), given)
    }

    /** An empty chat with [typed] in its composer. */
    @Composable
    private fun NewChat(typed: String, places: GreetingPlaces) = ChatView(
        title = "New chat", state = ChatState(historyLoaded = true), picker = ModelPickerState(), connected = true, attachments = emptyList(),
        attachmentError = null, voiceChat = VoiceChatState(), dictation = DictationState(), suggestions = emptyList(), sprite = null, placeholder = "Message",
        notice = null, actions = remember(typed) { PreviewChatActions(typed) }, onOpenSidebar = {}, onNewChat = {}, onOpenMenu = {}, onOpenModels = {},
        onAttach = {}, onDictate = {}, onVoiceChat = {}, onOpenPets = {}, onViewImage = {}, onNotice = {},
        place = "Attic", profile = places.owner?.name, profileLabel = places.owner?.label, places = places,
    )

    @Test
    fun aLongMenuScrollsUnderTheButtonRatherThanMoveUpOverIt() {
        val many = (1..20).map { KnownProfile("no$it") }
        pill(many.first(), many, gateways = listOf(office), down = 420.dp) {
            tap(hasText("no1 · Attic"))
            fun bounds(what: SemanticsMatcher) = onNode(what).fetchSemanticsNode().boundsInWindow
            assertTrue(bounds(hasText("no1") and isSelectable()).top >= bounds(hasText("no1 · Attic")).bottom)
            onNode(hasText("no20") and isSelectable()).performScrollTo()
            assertTrue(bounds(hasText("no20") and isSelectable()).bottom <= 800f)
        }
    }
}
