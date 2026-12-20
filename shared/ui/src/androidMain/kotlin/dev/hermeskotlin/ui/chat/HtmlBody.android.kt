package dev.hermeskotlin.ui.chat

import android.graphics.Color as AndroidColor
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView

@Composable
internal actual fun HtmlBody(html: String, theme: WidgetTheme, modifier: Modifier): Boolean {
    val context = LocalContext.current
    val document = remember(html, theme) { htmlDocument(html, theme) }
    val failed = remember(html) { mutableStateOf(false) }
    if (failed.value) return false
    val view = remember(context, html) {
        try {
            WebView(context).apply {
                // A file being looked at is not a page to run: nothing loads from anywhere but the file itself.
                settings.javaScriptEnabled = false
                settings.allowFileAccess = false
                settings.allowContentAccess = false
                settings.blockNetworkLoads = true
                setBackgroundColor(AndroidColor.TRANSPARENT)
                // A link must not replace the file being looked at.
                webViewClient = object : WebViewClient() {
                    override fun onRenderProcessGone(view: WebView, detail: android.webkit.RenderProcessGoneDetail): Boolean {
                        failed.value = true
                        return true
                    }

                    override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?) = true
                }
            }
        } catch (_: RuntimeException) {
            null
        }
    } ?: return false
    DisposableEffect(view) {
        onDispose {
            view.stopLoading()
            view.destroy()
        }
    }
    AndroidView(factory = { view }, modifier = modifier, update = { shown ->
        // By identity: the document is remembered, and comparing its text would read every file in full.
        if (shown.tag !== document) {
            shown.tag = document
            shown.loadDataWithBaseURL(null, document, "text/html", "utf-8", null)
        }
    })
    return true
}
