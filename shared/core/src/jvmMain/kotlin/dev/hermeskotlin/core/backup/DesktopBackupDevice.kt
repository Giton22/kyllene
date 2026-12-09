package dev.hermeskotlin.core.backup

import java.io.File
import java.net.InetAddress

/** `linux`, `macos` or `windows`: what a backup made here says it's from. */
fun desktopPlatform(): String {
    val os = System.getProperty("os.name").orEmpty().lowercase()
    return when {
        os.startsWith("mac") || os.startsWith("darwin") -> "macos"
        os.startsWith("windows") -> "windows"
        else -> "linux"
    }
}

/**
 * This computer's name, for a backup's device label: what the system has at hand first, and a lookup only when it
 * has nothing. `desktop` when there's no telling.
 */
fun desktopHostName(): String =
    sequenceOf(
        { System.getenv("COMPUTERNAME") },
        { System.getenv("HOSTNAME") },
        { File("/etc/hostname").takeIf { it.isFile }?.readText() },
        { InetAddress.getLocalHost().hostName },
    ).firstNotNullOfOrNull { read -> runCatching { read()?.trim()?.takeIf { it.isNotEmpty() } }.getOrNull() }
        // A full name's first part is the computer's own.
        ?.substringBefore('.')?.takeIf { it.isNotEmpty() }
        ?: "desktop"
