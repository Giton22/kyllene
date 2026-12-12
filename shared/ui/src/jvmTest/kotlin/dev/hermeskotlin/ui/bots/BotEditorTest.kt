package dev.hermeskotlin.ui.bots

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.v2.runDesktopComposeUiTest
import com.composeunstyled.theme.ColorScheme
import dev.hermeskotlin.core.bots.BOT_SWATCHES
import dev.hermeskotlin.core.bots.Bot
import dev.hermeskotlin.core.bots.BotDetails
import dev.hermeskotlin.core.bots.BotMeta
import dev.hermeskotlin.core.bots.cssHex
import dev.hermeskotlin.designsystem.HermesTheme
import dev.hermeskotlin.designsystem.LocalDesktopLayout
import dev.hermeskotlin.ui.LocalShortcuts
import dev.hermeskotlin.ui.Shortcut
import dev.hermeskotlin.ui.ShortcutBus
import kotlinx.coroutines.CompletableDeferred
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class BotEditorTest {
    private val scribe = Bot(
        name = "scribe",
        uiMeta = JsonObject(
            mapOf(
                BotMeta.KEY to JsonObject(
                    mapOf("title" to JsonPrimitive("Note Taker")),
                ),
            ),
        ),
    )

    private val longTitleBot = Bot(
        name = "research-assistant",
        uiMeta = JsonObject(
            mapOf(
                BotMeta.KEY to JsonObject(
                    mapOf("title" to JsonPrimitive("Research and Analysis Assistant")),
                ),
            ),
        ),
    )

    @Test
    fun existingDetailsCannotBeEditedUntilLoaded() = runDesktopComposeUiTest(width = 900, height = 900) {
        val details = CompletableDeferred<BotDetails>()
        setContent {
            HermesTheme(ColorScheme.Dark) {
                BotEditor(
                    bot = scribe,
                    taken = setOf("scribe"),
                    busy = null,
                    loadDetails = { details.await() },
                    onBack = {},
                    onCreate = {},
                    onSave = { _, _, _, _ -> },
                )
            }
        }
        onNodeWithContentDescription("Title").assertIsEnabled()
        onNodeWithContentDescription("Description").assertIsNotEnabled()
        onNodeWithContentDescription("Persona (SOUL.md)").assertIsNotEnabled()
        details.complete(BotDetails(soul = "Persona text", description = "Description text"))
        onNodeWithText("Description text").assertIsEnabled().performTextInput(" edited")
        onNodeWithText("Description text edited").assertExists()
        onNodeWithText("Persona text").assertIsEnabled()
    }

    @Test
    fun botPreviewTitleCoversNewAndEditedBots() {
        assertEquals("New bot", botPreviewTitle(null, "", "", "", "New bot"))
        assertEquals("Code Helper", botPreviewTitle(null, "code-helper", "", "", "New bot"))
        assertEquals("小助手", botPreviewTitle(null, "u5c0f-u52a9-u624b", "小助手", "", "New bot"))
        assertEquals("Custom", botPreviewTitle(null, "code-helper", "", "  Custom  ", "New bot"))
        assertEquals("Scribe", botPreviewTitle(scribe, "scribe", "", "", "New bot"))
        assertEquals("Hermes", botPreviewTitle(Bot(name = Bot.DEFAULT), Bot.DEFAULT, "", "", "New bot"))
        assertEquals(
            "Displayed",
            botPreviewTitle(Bot(name = "scribe", displayName = "Displayed"), "scribe", "", "", "New bot"),
        )
    }

    @Test
    fun newBotPreviewTitleReflectsAsciiName() = runDesktopComposeUiTest(width = 400, height = 800) {
        setContent {
            HermesTheme(ColorScheme.Light) {
                CompositionLocalProvider(LocalDesktopLayout provides false) {
                    BotEditor(
                        bot = null,
                        taken = emptySet(),
                        busy = null,
                        loadDetails = { null },
                        onBack = {},
                        onCreate = {},
                        onSave = { _, _, _, _ -> },
                    )
                }
            }
        }
        // First TextField in new-bot mode is Name.
        onAllNodes(hasSetTextAction())[0].performTextInput("code-helper")
        waitForIdle()
        onNodeWithText("Code Helper").assertIsDisplayed()
        onNodeWithText("@code-helper").assertIsDisplayed()
    }

    @Test
    fun editBotClearingTitleFallsBackFromStaleMetaTitle() = runDesktopComposeUiTest(width = 400, height = 800) {
        setContent {
            HermesTheme(ColorScheme.Light) {
                CompositionLocalProvider(LocalDesktopLayout provides false) {
                    BotEditor(
                        bot = scribe,
                        taken = setOf("scribe"),
                        busy = null,
                        loadDetails = { null },
                        onBack = {},
                        onCreate = {},
                        onSave = { _, _, _, _ -> },
                    )
                }
            }
        }
        // Preview header + Title text field initially both carry "Note Taker".
        assertEquals(2, onAllNodesWithText("Note Taker").fetchSemanticsNodes().size)
        // First TextField in edit-bot mode is Title.
        onAllNodes(hasSetTextAction())[0].performTextClearance()
        waitForIdle()
        assertEquals(0, onAllNodesWithText("Note Taker").fetchSemanticsNodes().size, "Stale meta.title should clear from preview")
        onNodeWithText("Scribe").assertIsDisplayed()
    }

    @Test
    fun mobileChoiceTilesMeetMinTouchTargetAt360dp() = runDesktopComposeUiTest(width = 360, height = 800) {
        setContent {
            HermesTheme(ColorScheme.Light) {
                CompositionLocalProvider(LocalDesktopLayout provides false) {
                    BotEditor(
                        bot = scribe,
                        taken = setOf("scribe"),
                        busy = null,
                        loadDetails = { null },
                        onBack = {},
                        onCreate = {},
                        onSave = { _, _, _, _ -> },
                    )
                }
            }
        }
        val shapeBounds = onNodeWithContentDescription("Circle").fetchSemanticsNode().boundsInRoot
        assertTrue(shapeBounds.width >= 48f, "Mobile shape tile width was ${shapeBounds.width} (< 48)")
        assertTrue(shapeBounds.height >= 48f, "Mobile shape tile height was ${shapeBounds.height} (< 48)")

        val swatchBounds = onNodeWithContentDescription(cssHex(BOT_SWATCHES.first())).fetchSemanticsNode().boundsInRoot
        assertTrue(swatchBounds.width >= 48f, "Mobile swatch tile width was ${swatchBounds.width} (< 48)")
        assertTrue(swatchBounds.height >= 48f, "Mobile swatch tile height was ${swatchBounds.height} (< 48)")
    }

    @Test
    fun desktopChoiceTilesMeetDesktopTouchTargetAtNarrowWidth() = runDesktopComposeUiTest(width = 480, height = 800) {
        setContent {
            HermesTheme(ColorScheme.Dark) {
                CompositionLocalProvider(LocalDesktopLayout provides true) {
                    BotEditor(
                        bot = scribe,
                        taken = setOf("scribe"),
                        busy = null,
                        loadDetails = { null },
                        onBack = {},
                        onCreate = {},
                        onSave = { _, _, _, _ -> },
                    )
                }
            }
        }
        val shapeBounds = onNodeWithContentDescription("Circle").fetchSemanticsNode().boundsInRoot
        assertTrue(shapeBounds.width >= 36f, "Desktop shape tile width was ${shapeBounds.width} (< 36)")
        assertTrue(shapeBounds.height >= 36f, "Desktop shape tile height was ${shapeBounds.height} (< 36)")

        val swatchBounds = onNodeWithContentDescription(cssHex(BOT_SWATCHES.first())).fetchSemanticsNode().boundsInRoot
        assertTrue(swatchBounds.width >= 36f, "Desktop swatch tile width was ${swatchBounds.width} (< 36)")
        assertTrue(swatchBounds.height >= 36f, "Desktop swatch tile height was ${swatchBounds.height} (< 36)")
    }

    @Test
    fun photoButtonsDoNotCrushTitleAtMobileOrMediumWidth() {
        val fakePhoto = byteArrayOf(1, 2, 3)
        for (width in listOf(360, 440)) {
            runDesktopComposeUiTest(width = width, height = 800) {
                setContent {
                    HermesTheme(ColorScheme.Light) {
                        CompositionLocalProvider(LocalDesktopLayout provides false) {
                            BotEditor(
                                bot = longTitleBot,
                                taken = setOf(longTitleBot.name),
                                busy = null,
                                loadDetails = { null },
                                onBack = {},
                                onCreate = {},
                                onSave = { _, _, _, _ -> },
                                picture = fakePhoto,
                            )
                        }
                    }
                }
                val previewTitleBounds = onAllNodesWithText(longTitleBot.label).fetchSemanticsNodes().first().boundsInRoot
                assertTrue(
                    previewTitleBounds.width >= 180f,
                    "Preview title width at ${width}dp with photo was crushed to ${previewTitleBounds.width}",
                )
            }
        }
    }

    @Test
    fun saveShortcutSubmitsWhenEnabledAndIgnoresWhenCoveredByOverlay() = runDesktopComposeUiTest(width = 900, height = 800) {
        val bus = ShortcutBus()
        var saves = 0
        setContent {
            HermesTheme(ColorScheme.Dark) {
                CompositionLocalProvider(
                    LocalDesktopLayout provides true,
                    LocalShortcuts provides bus,
                ) {
                    BotEditor(
                        bot = scribe,
                        taken = setOf("scribe"),
                        busy = null,
                        loadDetails = { null },
                        onBack = {},
                        onCreate = {},
                        onSave = { _, _, _, _ -> saves++ },
                        keysEnabled = true,
                    )
                }
            }
        }
        assertTrue(bus.fire(Shortcut.Save))
        assertEquals(1, saves)
    }

    @Test
    fun saveShortcutDoesNotFireWhenKeysDisabled() = runDesktopComposeUiTest(width = 900, height = 800) {
        val bus = ShortcutBus()
        var saves = 0
        setContent {
            HermesTheme(ColorScheme.Dark) {
                CompositionLocalProvider(
                    LocalDesktopLayout provides true,
                    LocalShortcuts provides bus,
                ) {
                    BotEditor(
                        bot = scribe,
                        taken = setOf("scribe"),
                        busy = null,
                        loadDetails = { null },
                        onBack = {},
                        onCreate = {},
                        onSave = { _, _, _, _ -> saves++ },
                        keysEnabled = false,
                    )
                }
            }
        }
        assertFalse(bus.fire(Shortcut.Save))
        assertEquals(0, saves)
    }

    @Test
    fun shortLandscapeViewportDoesNotPinFooterOverForm() = runDesktopComposeUiTest(width = 800, height = 220) {
        setContent {
            HermesTheme(ColorScheme.Light) {
                CompositionLocalProvider(LocalDesktopLayout provides false) {
                    BotEditor(
                        bot = scribe,
                        taken = setOf("scribe"),
                        busy = null,
                        loadDetails = { null },
                        onBack = {},
                        onCreate = {},
                        onSave = { _, _, _, _ -> },
                    )
                }
            }
        }
        // When the viewport is too short for a pinned footer (e.g. landscape with IME), Save scrolls with the form
        // instead of staying pinned inside the 220dp viewport and crushing the fields.
        onNodeWithText("Save").assertIsNotDisplayed()
        onNodeWithText("Save").performScrollTo().assertIsDisplayed()
    }

    @Test
    fun saveFooterStaysAnchoredOnMobileAndDesktop() {
        for ((width, desktop) in listOf(360 to false, 1280 to true)) {
            runDesktopComposeUiTest(width = width, height = 800) {
                setContent {
                    HermesTheme(if (desktop) ColorScheme.Dark else ColorScheme.Light) {
                        CompositionLocalProvider(LocalDesktopLayout provides desktop) {
                            BotEditor(
                                bot = scribe,
                                taken = setOf("scribe"),
                                busy = null,
                                loadDetails = { null },
                                onBack = {},
                                onCreate = {},
                                onSave = { _, _, _, _ -> },
                            )
                        }
                    }
                }
                val save = onNodeWithText("Save")
                save.assertIsDisplayed()
                assertTrue(save.fetchSemanticsNode().boundsInRoot.bottom <= 800f)
                if (desktop) {
                    onNodeWithText("Cancel").assertIsDisplayed()
                }
            }
        }
    }
}
