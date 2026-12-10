package dev.hermeskotlin.ui.chat

import androidx.compose.runtime.Composable

internal data class DeviceChatFile(
    val id: String,
    val name: String,
    val isImage: Boolean,
    val modifiedAt: Double?,
    val readImage: suspend () -> ByteArray?,
    val open: suspend () -> Boolean,
)

internal const val DEVICE_CHAT_IMAGE_LIMIT_BYTES = 50 * 1024 * 1024

@Composable
internal expect fun rememberDeviceChatFiles(): suspend () -> List<DeviceChatFile>
