package dev.hermeskotlin.ui.chat

import android.graphics.Bitmap
import android.graphics.Color
import android.media.ExifInterface
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AttachmentOrientationTest {
    @Test
    fun mirroredQuarterTurnsPutTheTopLeftCornerOnOppositeCorners() {
        val photo = Bitmap.createBitmap(32, 64, Bitmap.Config.ARGB_8888)
        photo.eraseColor(Color.BLACK)
        for (y in 0..15) for (x in 0..15) photo.setPixel(x, y, Color.WHITE)
        val file = File.createTempFile("orientation", ".jpg")
        try {
            file.outputStream().use { photo.compress(Bitmap.CompressFormat.JPEG, 100, it) }
            for (orientation in listOf(ExifInterface.ORIENTATION_TRANSPOSE, ExifInterface.ORIENTATION_TRANSVERSE)) {
                ExifInterface(file.path).apply {
                    setAttribute(ExifInterface.TAG_ORIENTATION, orientation.toString())
                    saveAttributes()
                }
                val image = assertNotNull(decodeUpright(file.readBytes(), 64))
                assertEquals(64, image.width)
                assertEquals(32, image.height)
                val transpose = orientation == ExifInterface.ORIENTATION_TRANSPOSE
                assertEquals(transpose, Color.red(image.getPixel(8, 8)) > 200)
                assertEquals(!transpose, Color.red(image.getPixel(55, 23)) > 200)
            }
        } finally {
            file.delete()
        }
    }
}
