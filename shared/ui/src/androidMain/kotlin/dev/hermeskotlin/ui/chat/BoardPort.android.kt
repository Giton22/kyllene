package dev.hermeskotlin.ui.chat

import android.net.Uri
import android.os.SystemClock
import android.view.View
import android.webkit.WebMessage
import android.webkit.WebMessagePort
import android.webkit.WebView
import java.net.URI
import org.json.JSONObject

/** One visible tap can draft text or open a declared source. Only Kyllene's own controls can send. */
internal class BoardPort(private val open: (String) -> Unit = {}, private val dispatch: BoardAction) {
    @Volatile private var sources = emptyMap<String, URI>()

    fun prepareSources(html: String) { sources = boardSources(html) }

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
        if (sources.isNotEmpty()) {
            val hosts = JSONObject(sources.mapValues { it.value.host })
            local.postMessage(WebMessage("sources\n$hosts"))
        }
    }

    internal fun receive(view: View, data: String?, respond: (String) -> Unit) {
        if (closed) return
        val recent = lastTap != 0L && SystemClock.uptimeMillis() - lastTap in 0..1500L
        lastTap = 0L
        if (!recent || data == null || !view.isShown || !view.hasWindowFocus()) {
            respond("failed")
            return
        }
        if (data.startsWith("source\n") && data.length <= 507) {
            val url = sources[data.removePrefix("source\n")]
            val opened = url != null && runCatching { open(url.toASCIIString()) }.isSuccess
            respond(if (opened) "opened" else "failed")
        } else {
            respond(BoardPrompt.parse(data)?.let(dispatch) ?: "failed")
        }
    }

    fun close() {
        closed = true
        port?.close()
        port = null
    }
}
