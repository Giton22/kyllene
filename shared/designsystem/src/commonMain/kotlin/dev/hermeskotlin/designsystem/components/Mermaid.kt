package dev.hermeskotlin.designsystem.components

import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.onVisibilityChanged
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/** Only chat replies supply a renderer. Other Markdown surfaces keep plain code. */
fun interface DiagramRenderer {
    suspend fun render(source: String, dark: Boolean): ImageBitmap?
}

val LocalDiagramRenderer = staticCompositionLocalOf<@Composable () -> DiagramRenderer?> { { null } }

// Do not let the document supply Mermaid configuration via front matter or directives.
internal fun canPreview(language: String?, source: String, streaming: Boolean) =
    !streaming && language.equals("mermaid", ignoreCase = true) && source.length in 1..8192 &&
        source.isNotBlank() && !hasFrontMatter(source) && !source.contains("%%{") &&
        source.count { it == '\n' } < 200

private fun hasFrontMatter(source: String): Boolean = source.lineSequence()
    .map { line -> line.trimStart { it.isWhitespace() || it == '\uFEFF' } }
    .firstOrNull { it.isNotEmpty() && !it.startsWith("%%") }
    ?.startsWith("---") == true

internal data class Diagram(val source: String, val dark: Boolean)

// Serialize misses so a long reply never starts a fleet of browsers. Keep only the source key and decoded pixels.
private val rendering = Mutex()
val LocalDiagramCache = staticCompositionLocalOf<DiagramCache?> { null }

/** Owned by the visible chat. Switching conversations discards both the source keys and the pixels. */
class DiagramCache {
    private val images = linkedMapOf<Diagram, ImageBitmap>()

    // Called on the composition thread. No waiting behind unrelated misses on a cache hit.
    private fun cached(key: Diagram) = images.remove(key)?.also { images[key] = it }

    internal suspend fun preview(key: Diagram, renderer: DiagramRenderer): ImageBitmap? {
        cached(key)?.let { return it }
        delay(180)
        return rendering.withLock {
            cached(key)?.let { return@withLock it }
            val image = try {
                withTimeoutOrNull(8000) { renderer.render(key.source, key.dark) }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                null
            }
            if (image != null) {
                images[key] = image
                while (images.size > 24 || images.values.sumOf { it.width * it.height } > 4_000_000) {
                    images.remove(images.keys.first())
                }
            }
            image
        }
    }
}

@Composable
internal fun DiagramPreview(source: String, dark: Boolean) {
    val cache = LocalDiagramCache.current ?: return
    val renderer = LocalDiagramRenderer.current() ?: return
    val diagram = remember(source, dark) { Diagram(source, dark) }
    key(cache, diagram, renderer) {
        var visible by remember { mutableStateOf(false) }
        var expanded by remember { mutableStateOf(false) }
        var image by remember { mutableStateOf<ImageBitmap?>(null) }
        var reserved by remember { mutableStateOf(1.dp) }
        LaunchedEffect(visible) {
            if (!visible) {
                // Keep the scroll height without pinning evicted pixels in a long, still-composed reply.
                image = null
            } else if (image == null) {
                image = cache.preview(diagram, renderer)
            }
        }
        BoxWithConstraints(Modifier.fillMaxWidth().heightIn(min = if (image == null) reserved else 1.dp)
            .onVisibilityChanged(minFractionVisible = 0f) { visible = it }) {
            image?.let {
                val ratio = it.width.toFloat() / it.height
                // Fit the whole diagram first. Wide diagrams can be enlarged and panned.
                val fit = minOf(maxWidth, it.width.dp, (600 * ratio).dp)
                val width = if (expanded) maxOf(fit, minOf(it.width.dp, (1200 * ratio).dp)) else fit
                SideEffect { reserved = width / ratio }
                Box(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())) {
                    Image(it, null, Modifier.size(width, width / ratio).clickable { expanded = !expanded })
                }
            }
        }
    }
}
