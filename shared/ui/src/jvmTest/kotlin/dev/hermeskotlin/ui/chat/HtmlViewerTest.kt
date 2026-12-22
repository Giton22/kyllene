package dev.hermeskotlin.ui.chat

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runDesktopComposeUiTest
import com.composeunstyled.theme.ColorScheme
import dev.hermeskotlin.core.media.GatewayFile
import dev.hermeskotlin.designsystem.HermesTheme
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalTestApi::class)
class HtmlViewerTest {
    @Test
    fun legacyHtmlExplainsTheEncodingRequirement() = runDesktopComposeUiTest(width = 800, height = 600) {
        val page = "<meta charset=windows-1252><p>Caf".encodeToByteArray() + 0xe9.toByte() + "</p>".encodeToByteArray()
        setContent {
            HermesTheme(ColorScheme.Dark) {
                FileViewerPage(GatewayFile("/legacy.html"), {}, load = { error("Unexpected text request") },
                    download = { error("Already fetched") }, htmlPreview = { FileDownload.Ready(page) })
            }
        }
        waitForIdle()
        onNodeWithText("HTML preview requires UTF-8 text.").assertExists()
        onNodeWithText("Save").assertExists()
        onNodeWithText("Open in app").assertExists()
    }

    @Test
    fun overLimitActionsOnlyDownloadOnClick() = runDesktopComposeUiTest(width = 800, height = 600) {
        var downloads = 0
        setContent {
            HermesTheme(ColorScheme.Dark) {
                FileViewerPage(GatewayFile("/big.html"), {}, load = { error("Unexpected text request") },
                    download = { downloads++; FileDownload.Failed(FileProblem.Unreachable) },
                    htmlPreview = { FileDownload.Failed(FileProblem.TooLargeToPreview) })
            }
        }
        waitForIdle()
        assertEquals(0, downloads)
        onNodeWithText("Save").performClick()
        waitForIdle()
        assertEquals(1, downloads)
        onNodeWithText("Open in app").performClick()
        waitForIdle()
        assertEquals(2, downloads)
    }
}
