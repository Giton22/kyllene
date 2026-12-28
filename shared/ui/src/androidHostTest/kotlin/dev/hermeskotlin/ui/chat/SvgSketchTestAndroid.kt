package dev.hermeskotlin.ui.chat

import androidx.compose.ui.graphics.toPixelMap
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SvgSketchTestAndroid {
    @Test
    fun scalesLargeSketchesBeforeDrawing() {
        val svg = """<svg xmlns="http://www.w3.org/2000/svg" width="8000" height="4000">
            <rect width="8000" height="4000" fill="red"/>
        </svg>"""
        val image = assertNotNull(decodeSvg(svg.encodeToByteArray(), 240))
        assertEquals(240, image.width)
        assertEquals(120, image.height)
        assertTrue(image.toPixelMap()[120, 60].red > 0.9f)
    }
}
