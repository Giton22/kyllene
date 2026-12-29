package dev.hermeskotlin.ui.chat

import android.app.AlertDialog
import android.net.Uri
import android.os.SystemClock
import android.view.View
import android.webkit.WebMessage
import android.webkit.WebMessagePort
import android.webkit.WebView

/** A short-lived, per-document capability: a tap can only ASK, never send by itself. */
internal class BoardPort(private val dispatch: BoardAction, private val send: String, private val edit: String) {
    private var port: WebMessagePort? = null
    private var confirmation: AlertDialog? = null
    private var lastTap = 0L
    private var busy = false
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
        if (closed || busy) return
        val prompt = data?.let(BoardPrompt::parse)
        val recent = lastTap != 0L && SystemClock.uptimeMillis() - lastTap in 0..1500L
        lastTap = 0L
        if (!recent || prompt == null || !view.isShown || !view.hasWindowFocus()) {
            respond("failed")
            return
        }
        busy = true
        fun finish(result: String) {
            if (closed || !busy) return
            busy = false
            respond(result)
        }
        val dialog = AlertDialog.Builder(view.context)
            .setTitle("Hermes GenUI")
            .setMessage(prompt.text)
            .setNegativeButton(android.R.string.cancel) { _, _ -> finish("failed") }
            .setOnCancelListener { finish("failed") }
            .setPositiveButton(if (prompt.draft) edit else send) { _, _ ->
                if (!closed && view.isShown) dispatch(prompt, ::finish) else finish("closed")
            }.show()
        confirmation = dialog
        // Do not keep an actionable prompt around past GenUI's acknowledgement deadline.
        val expire = Runnable { if (dialog.isShowing) dialog.cancel() }
        view.postDelayed(expire, 25_000L)
        dialog.setOnDismissListener {
            view.removeCallbacks(expire)
            if (confirmation === dialog) confirmation = null
        }
    }

    fun close() {
        closed = true
        port?.close()
        port = null
        confirmation?.dismiss()
        confirmation = null
    }
}
