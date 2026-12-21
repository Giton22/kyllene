package dev.hermeskotlin.desktop.web

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import dev.hermeskotlin.designsystem.components.DiagramRejected
import dev.hermeskotlin.ui.chat.diagramDocument
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.cef.CefApp
import org.cef.browser.*
import org.cef.callback.CefQueryCallback
import org.cef.handler.CefMessageRouterHandlerAdapter
import org.jetbrains.skia.Image
import kotlin.io.encoding.Base64

private const val DIAGRAM_URL = "https://diagram.invalid/"

// Use the widget's in-memory document and network restrictions, with a private browser context.
// The only message accepted is the finished image. There are no actions or app data to request.
internal suspend fun CefApp.renderDiagram(source: String, dark: Boolean): ImageBitmap? {
    val document = diagramDocument(source, dark)
    val result = CompletableDeferred<String?>()
    val context = CefRequestContext.createContext(null) ?: return null
    val client = createClient()
    val encoded = try {
        client.lockDown({ document }, { result.complete(null) }, DIAGRAM_URL)
        val router = CefMessageRouter.create()
        router.addHandler(object : CefMessageRouterHandlerAdapter() {
            override fun onQuery(
                browser: CefBrowser, frame: CefFrame, queryId: Long, request: String,
                persistent: Boolean, callback: CefQueryCallback,
            ): Boolean {
                if (!frame.isMain || frame.url != DIAGRAM_URL || persistent) return false
                result.complete(request.takeIf { it.length <= 7_000_000 })
                callback.success("")
                return true
            }
        }, true)
        client.addMessageRouter(router)
        val page = OffscreenBrowser(client, DIAGRAM_URL, transparent = true, context = context)
        try {
            result.await()
        } finally {
            page.close()
        }
    } finally {
        client.dispose()
        context.dispose()
    } ?: return null
    if (encoded == "failed") throw DiagramRejected()
    return withContext(Dispatchers.Default) {
        Image.makeFromEncoded(Base64.decode(encoded)).use { it.toComposeImageBitmap() }
    }
}
