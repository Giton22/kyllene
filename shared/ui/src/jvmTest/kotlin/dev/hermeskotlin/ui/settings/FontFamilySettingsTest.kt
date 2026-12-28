package dev.hermeskotlin.ui.settings

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isSelectable
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.runComposeUiTest
import com.composeunstyled.theme.ColorScheme
import dev.hermeskotlin.core.settings.AppSettings
import dev.hermeskotlin.designsystem.AccentPalette
import dev.hermeskotlin.designsystem.body
import dev.hermeskotlin.designsystem.code
import dev.hermeskotlin.designsystem.hermesTheme
import dev.hermeskotlin.designsystem.systemFontFamilies
import dev.hermeskotlin.designsystem.typography
import com.composeunstyled.theme.Theme
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull

@OptIn(ExperimentalTestApi::class)
class FontFamilySettingsTest {
    @Test
    fun aMissingFontFallsBackAndChoosingAnotherLeavesCodeAlone() = runComposeUiTest {
        var settings by mutableStateOf(AppSettings(fontFamily = "Unavailable font for test"))
        var textStyle: androidx.compose.ui.text.TextStyle? = null
        var codeStyle: androidx.compose.ui.text.TextStyle? = null
        setContent {
            hermesTheme(AccentPalette.Blue, settings.fontFamily)(ColorScheme.Light) {
                textStyle = Theme[typography][body]
                codeStyle = Theme[typography][code]
                SettingsView(settings, GatewayInfo(), "https://fixture.example", { settings = it(settings) }, {}, {}, {})
            }
        }
        val picker = onNodeWithText("Font family")
        picker.performScrollTo().performClick()
        val original = textStyle
        val mono = codeStyle
        val choice = systemFontFamilies.first()
        onNode(hasText(choice) and isSelectable()).performClick()
        waitForIdle()
        assertEquals(choice, settings.fontFamily)
        assertNotEquals(original, textStyle)
        assertEquals(mono, codeStyle)
        picker.performScrollTo().performClick()
        onNode(hasText("Geist") and isSelectable()).performClick()
        waitForIdle()
        assertNull(settings.fontFamily)
        assertEquals(original, textStyle)
    }
}
