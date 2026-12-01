package dev.hermeskotlin.ui.bots

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.platform.LocalContext
import dev.hermeskotlin.ui.chat.decodeUpright
import dev.hermeskotlin.ui.chat.readAtMost
import dev.hermeskotlin.ui.resources.Res
import dev.hermeskotlin.ui.resources.wallpaper_not_an_image
import dev.hermeskotlin.ui.resources.wallpaper_read_failed
import dev.hermeskotlin.ui.resources.wallpaper_too_large
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.jetbrains.compose.resources.getString

@Composable
actual fun rememberBotPhotoPicker(onPicked: (ByteArray) -> Unit, onError: (String) -> Unit): () -> Unit {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    val picked by rememberUpdatedState(onPicked)
    val failed by rememberUpdatedState(onError)
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val image = withContext(Dispatchers.IO) {
                runCatching {
                    val original = context.contentResolver.openInputStream(uri)?.use { it.readAtMost(MAX_BOT_PHOTO_BYTES) }
                        ?: error(getString(Res.string.wallpaper_too_large))
                    // Decoded large enough that the square cut from a wide photo stays sharp.
                    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeByteArray(original, 0, original.size, bounds)
                    val bitmap = decodeUpright(original, botPhotoDecodeEdge(bounds.outWidth, bounds.outHeight))
                        ?: error(getString(Res.string.wallpaper_not_an_image))
                    val (left, top, side) = centreSquare(bitmap.width, bitmap.height)
                    val square = Bitmap.createScaledBitmap(Bitmap.createBitmap(bitmap, left, top, side, side), BOT_PHOTO_EDGE, BOT_PHOTO_EDGE, true)
                    ByteArrayOutputStream().also { square.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
                }
            }
            image.onSuccess(picked).onFailure { failed(it.message ?: getString(Res.string.wallpaper_read_failed)) }
        }
    }
    return { launcher.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) }
}
