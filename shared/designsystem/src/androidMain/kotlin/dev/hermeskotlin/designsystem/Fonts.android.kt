package dev.hermeskotlin.designsystem

import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight

internal actual val Geist = FontFamily(
    Font(R.font.geist_regular, FontWeight.Normal),
    Font(R.font.geist_medium, FontWeight.Medium),
    Font(R.font.geist_semibold, FontWeight.SemiBold),
)

internal actual val GeistMono = FontFamily(
    Font(R.font.geist_mono_regular, FontWeight.Normal),
    Font(R.font.geist_mono_medium, FontWeight.Medium),
)

private val families = mapOf(
    "sans-serif" to FontFamily.SansSerif,
    "serif" to FontFamily.Serif,
    "monospace" to FontFamily.Monospace,
)

actual val systemFontFamilies = families.keys.toList()
internal actual fun systemFontFamily(name: String): FontFamily = families.getValue(name)
