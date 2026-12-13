package dev.hermeskotlin.ui.chat

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import dev.hermeskotlin.ui.rememberDesktopWeb

/** An HTML file in the app's own browser, where the runtime has one; false means the viewer keeps the source. */
@Composable
internal actual fun HtmlBody(html: String, theme: WidgetTheme, modifier: Modifier): Boolean {
    val web = rememberDesktopWeb() ?: return false
    val document = remember(html, theme) { htmlDocument(html, theme) }
    // The wheel is the page's: a full-screen file has no chat around it to scroll.
    web.Widget(document, "HTML file", modifier, keepsWheel = { _, _ -> true }, onTitle = {}, onFailure = {})
    return true
}
