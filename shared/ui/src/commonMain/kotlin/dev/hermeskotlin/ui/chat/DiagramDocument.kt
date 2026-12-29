package dev.hermeskotlin.ui.chat

import androidx.compose.runtime.Composable
import dev.hermeskotlin.designsystem.components.DiagramRenderer
import dev.hermeskotlin.ui.resources.Res
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.io.encoding.Base64

@Composable
internal expect fun rememberDiagramRenderer(): DiagramRenderer?

// Misses are serialized by DiagramCache. Retain only the immutable bundle, never the page or its source.
private var bundledScripts: String? = null

// npm pack mermaid@13.0.0, package/dist/mermaid.min.js and package/LICENSE verbatim.
// Only these exact scripts may run, even if a label makes it through Mermaid's sanitization.
suspend fun diagramDocument(source: String, dark: Boolean) = withContext(Dispatchers.Default) {
    suspend fun script(name: String) = Res.readBytes("files/mermaid/$name.js").decodeToString()
    val scripts = bundledScripts ?: """<script>${script("mermaid.min")}</script><script>${script("preview")}</script>""".also { bundledScripts = it }
    val theme = if (dark) "dark" else "default"
    val data = Base64.encode(source.encodeToByteArray())
    """<!doctype html><meta charset="utf-8">
<meta http-equiv="Content-Security-Policy" content="default-src 'none'; base-uri 'none'; form-action 'none'; img-src data:; style-src 'unsafe-inline'; script-src 'sha256-v4VTMtkJyKXsmUwXPgEhEN6gCf8fxdVizXNqdtSXG8U=' 'sha256-yLQuH0yGhVc99QhxPZDlat/lahrJObrg8ffwF5FWwaM='">
<body data-source="$data" data-theme="$theme">$scripts"""
}
