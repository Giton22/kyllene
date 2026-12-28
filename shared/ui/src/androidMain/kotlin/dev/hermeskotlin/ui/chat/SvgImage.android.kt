package dev.hermeskotlin.ui.chat

import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import com.caverock.androidsvg.SVG

internal actual fun decodeSvg(bytes: ByteArray, maxEdge: Int): ImageBitmap? = try {
    val sketch = readSketch(bytes, maxEdge)
    val svg = SVG.getFromString(sketch.source)
    val bitmap = Bitmap.createBitmap(sketch.pixelsWide, sketch.pixelsHigh, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(bitmap)
    canvas.scale(sketch.scale, sketch.scale)
    svg.renderToCanvas(canvas, android.graphics.RectF(0f, 0f, sketch.width, sketch.height))
    bitmap.asImageBitmap()
} catch (_: Exception) {
    null
}
