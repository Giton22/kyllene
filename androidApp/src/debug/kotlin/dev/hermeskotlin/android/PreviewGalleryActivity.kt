package dev.hermeskotlin.android

import android.graphics.Color
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import dev.hermeskotlin.ui.preview.HeraldPreview
import dev.hermeskotlin.ui.preview.PreviewScene
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Debug builds only: shows one sample screen full-screen, for the README screenshots.
 * `adb shell am start -n dev.herald.android/dev.hermeskotlin.android.PreviewGalleryActivity --es scene Reply --ez dark true`
 * (and `--es accent Violet` for another accent preset, `--ez glow false` with the Glow setting off).
 */
class PreviewGalleryActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        val dark = intent.getBooleanExtra("dark", true)
        val style = if (dark) SystemBarStyle.dark(Color.TRANSPARENT) else SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT)
        enableEdgeToEdge(statusBarStyle = style, navigationBarStyle = style)
        super.onCreate(savedInstanceState)
        val scene = PreviewScene.entries.firstOrNull { it.name == intent.getStringExtra("scene") } ?: PreviewScene.Reply
        val accent = intent.getStringExtra("accent")
        val glow = intent.getBooleanExtra("glow", true)
        setContent {
            if (accent != null) HeraldPreview(scene, dark, accent, glow, galleryMediaLoader = ::loadGalleryPicture)
            else HeraldPreview(scene, dark, glow = glow, galleryMediaLoader = ::loadGalleryPicture)
        }
    }

    private suspend fun loadGalleryPicture(source: String): ByteArray? = when (val name = source.removePrefix("/preview/")) {
        "alpine-lake.jpg", "red-rocks.jpg", "tidal-coast.jpg" ->
            withContext(Dispatchers.IO) { assets.open("gallery/$name").use { it.readBytes() } }
        else -> null
    }
}
