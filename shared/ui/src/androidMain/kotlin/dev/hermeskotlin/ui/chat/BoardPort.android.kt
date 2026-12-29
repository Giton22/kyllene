package dev.hermeskotlin.ui.chat

import android.net.Uri
import android.os.SystemClock
import android.view.View
import android.webkit.WebMessage
import android.webkit.WebMessagePort
import android.webkit.WebView

/** One visible tap can fill the composer once. Only Kyllene's own controls can send. */
internal class BoardPort(private val dispatch: BoardAction) {
    private var port: WebMessagePort? = null
    private var lastTap = 0L
    private var closed = false

    fun tap(time: Long) { lastTap = time }

    fun attach(view: WebView, origin: String) {
        if (closed || port != null) return
        val (local, remote) = view.createWebMessageChannel()
        port = local
        local.setWebMessageCallback(object : WebMessagePort.WebMessageCallback() {
            override fun onMessage(source: WebMessagePort, message: WebMessage) {
                if (source === port) receive(view, message.data) { source.postMessage(WebMessage(it)) }
            }
        })
        view.postWebMessage(WebMessage("ky-board", arrayOf(remote)), Uri.parse(origin))
    }

    internal fun receive(view: View, data: String?, respond: (String) -> Unit) {
        if (closed) return
        val prompt = data?.let(BoardPrompt::parse)
        val recent = lastTap != 0L && SystemClock.uptimeMillis() - lastTap in 0..1500L
        lastTap = 0L
        if (!recent || prompt == null || !view.isShown || !view.hasWindowFocus()) {
            respond("failed")
            return
        }
        respond(dispatch(prompt))
    }

    fun close() {
        closed = true
        port?.close()
        port = null
    }
}
