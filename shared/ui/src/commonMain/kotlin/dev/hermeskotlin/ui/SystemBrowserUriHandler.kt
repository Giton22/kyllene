package dev.hermeskotlin.ui

import androidx.compose.ui.platform.UriHandler

/** Lets a caller bypass the platform's in-app link handling when opening a separate website. */
interface SystemBrowserUriHandler : UriHandler {
    fun openInSystemBrowser(uri: String)
}
