package dev.hermeskotlin.ui.chat

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.BitmapFactory
import android.webkit.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import dev.hermeskotlin.designsystem.components.DiagramRenderer
import dev.hermeskotlin.designsystem.components.DiagramRejected
import kotlinx.coroutines.*
import kotlin.io.encoding.Base64

@Composable
internal actual fun rememberDiagramRenderer(): DiagramRenderer? {
    val context = LocalContext.current.applicationContext
    return remember(context) { AndroidDiagramRenderer(context) }
}

private class AndroidDiagramRenderer(private val context: Context) : DiagramRenderer {
    @SuppressLint("SetJavaScriptEnabled")
    override suspend fun render(source: String, dark: Boolean) = withContext(Dispatchers.Main.immediate) {
        val page = withContext(Dispatchers.Default) { diagramDocument(source, dark).encodeToByteArray() }
        val url = "https://${java.util.UUID.randomUUID()}.invalid/"
        val ready = CompletableDeferred<Boolean>()
        val view = WebView(context)
        val png = try {
            view.settings.apply {
                allowFileAccess = false
                allowContentAccess = false
                blockNetworkLoads = true
                cacheMode = WebSettings.LOAD_NO_CACHE
                domStorageEnabled = false
                javaScriptEnabled = true
            }
            view.webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) = true
                override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest) =
                    if (request.isForMainFrame && request.url.toString() == url) {
                        WebResourceResponse("text/html", "utf-8", 200, "OK",
                            mapOf("Cache-Control" to "no-store", "Connection-Allowlist" to "()"), page.inputStream())
                    } else WebResourceResponse("text/plain", "utf-8", null)
                override fun onPageFinished(view: WebView, url: String) { ready.complete(true) }
                override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                    ready.complete(false)
                    return true
                }
            }
            // A fresh, unreachable origin avoids both shared credentials and Chromium's data URL limit.
            view.loadUrl(url)
            if (!ready.await()) return@withContext null
            var value: String
            do {
                delay(80)
                val result = CompletableDeferred<String>()
                view.evaluateJavascript("window.previewResult || null") { result.complete(it ?: "null") }
                value = result.await()
            } while (value == "null")
            value.trim('"')
        } finally {
            view.destroy()
        }
        withContext(Dispatchers.Default) {
            if (png == "failed") throw DiagramRejected()
            if (png.length > 7_000_000) return@withContext null
            val bytes = Base64.decode(png)
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap()
        }
    }
}
