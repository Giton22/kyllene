package dev.hermeskotlin.ui.chat

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier

/**
 * An HTML file's page, drawn by the platform's own browser (the WebView on Android, the desktop's web host
 * where the runtime has one); false means there was none, and the caller shows the source. The page cannot
 * fetch: no scripts run, and a picture shows only if the file carries it.
 */
@Composable
internal expect fun HtmlBody(html: String, theme: WidgetTheme, modifier: Modifier): Boolean
