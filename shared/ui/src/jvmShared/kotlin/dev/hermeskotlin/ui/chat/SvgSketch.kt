package dev.hermeskotlin.ui.chat

import java.io.StringReader
import javax.xml.parsers.SAXParserFactory
import kotlin.math.roundToInt
import org.xml.sax.Attributes
import org.xml.sax.InputSource
import org.xml.sax.helpers.DefaultHandler

internal class SvgSketch(val source: String, val width: Float, val height: Float, maxEdge: Int) {
    val scale = maxEdge / maxOf(width, height)
    val pixelsWide = (width * scale).roundToInt().coerceAtLeast(1)
    val pixelsHigh = (height * scale).roundToInt().coerceAtLeast(1)
}

private val drawingElements = setOf(
    "g", "rect", "circle", "ellipse", "line", "polyline", "polygon", "path", "text", "tspan", "title", "desc",
)

// Both renderers get the same static subset. No entities, embedded files, recursive references or scripts.
internal fun readSketch(bytes: ByteArray, maxEdge: Int): SvgSketch {
    val source = bytes.decodeToString(throwOnInvalidSequence = true).removePrefix("\uFEFF")
    require("<!DOCTYPE" !in source && '\u0000' !in source)
    var sketch: SvgSketch? = null
    var depth = 0
    var nodes = 0
    SAXParserFactory.newInstance().newSAXParser().parse(InputSource(StringReader(source)), object : DefaultHandler() {
        override fun processingInstruction(target: String, data: String?) = error("Unsupported instruction")

        override fun startElement(uri: String?, localName: String?, name: String, attributes: Attributes) {
            require(++depth <= 32 && ++nodes <= 4096)
            for (index in 0 until attributes.length) {
                val key = attributes.getQName(index).substringAfterLast(':')
                require(key != "href" && !key.startsWith("on") && !attributes.getValue(index).contains("url(", true))
            }
            if (depth > 1) {
                require(name in drawingElements)
                return
            }
            require(name == "svg")
            val box = attributes.getValue("viewBox")?.trim()?.split(Regex("[,\\s]+"))?.map { it.toFloat() }
            if (box != null) require(box.size == 4 && box.all { it.isFinite() } && box[2] > 0 && box[3] > 0)
            fun dimension(key: String, index: Int): Float {
                val raw = attributes.getValue(key)
                val size = if (raw == null || raw == "100%") requireNotNull(box)[index] else raw.removeSuffix("px").toFloat()
                require(size in 0.01f..100000f)
                return size
            }
            sketch = SvgSketch(source, dimension("width", 2), dimension("height", 3), maxEdge)
        }

        override fun endElement(uri: String?, localName: String?, name: String) {
            depth--
        }
    })
    return requireNotNull(sketch)
}
