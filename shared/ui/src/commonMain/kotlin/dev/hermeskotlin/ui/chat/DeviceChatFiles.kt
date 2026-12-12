package dev.hermeskotlin.ui.chat

import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.ImageBitmap

internal data class DeviceChatFile(
    val id: String,
    val name: String,
    val isImage: Boolean,
    val modifiedAt: Double?,
    val thumbnail: suspend () -> ImageBitmap?,
    val open: suspend () -> Boolean,
)

internal const val THUMBNAIL_EDGE = 360

@Composable
internal expect fun rememberDeviceChatFiles(): suspend () -> List<DeviceChatFile>
