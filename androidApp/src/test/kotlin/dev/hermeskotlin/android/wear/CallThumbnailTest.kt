package dev.hermeskotlin.android.wear

import android.app.Application
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import dev.hermeskotlin.wearlink.CallPicture
import java.io.ByteArrayOutputStream
import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class CallThumbnailTest {
    @Test
    fun transparentPixelsSurviveTheThumbnail() {
        val bitmap = Bitmap.createBitmap(32, 24, Bitmap.Config.ARGB_8888)
        bitmap.setPixel(16, 12, Color.RED)
        val bytes = checkNotNull(callThumbnail(bitmap.png()))
        val result = checkNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size))
        assertEquals(Color.TRANSPARENT, result.getPixel(0, 0))
        assertEquals(Color.RED, result.getPixel(16, 12))
    }

    @Test
    fun aLargeTransparentImageFitsTheMessageWithoutStretching() {
        val random = Random(42)
        val pixels = IntArray(160 * 140) { random.nextInt() }.apply { this[0] = Color.TRANSPARENT }
        val source = Bitmap.createBitmap(pixels, 160, 140, Bitmap.Config.ARGB_8888).png()
        assertTrue(source.size > CallPicture.MAX_IMAGE_BYTES)
        val bytes = checkNotNull(callThumbnail(source))
        assertTrue(bytes.size <= CallPicture.MAX_IMAGE_BYTES)
        val result = checkNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size))
        assertEquals(96, result.width)
        assertEquals(84, result.height)
        assertTrue(result.hasAlpha())
    }

    private fun Bitmap.png(): ByteArray = ByteArrayOutputStream().use {
        check(compress(Bitmap.CompressFormat.PNG, 100, it))
        it.toByteArray()
    }
}
