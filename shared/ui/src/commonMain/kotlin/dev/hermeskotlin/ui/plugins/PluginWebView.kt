package dev.hermeskotlin.ui.plugins

import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf

/**
 * Last observed `session_authority` flag for the active gateway, remembered across transient WebSocket reconnects
 * so Android native-token opens on a gateway-hosted Webapp still hand off to the browser instead of mounting WebView.
 */
internal val LocalWebappGateway = compositionLocalOf<Boolean?> { null }

/**
 * A plugin's page from the gateway, full-screen: the same page the dashboard serves ([url] is on the
 * gateway's own origin), opened with the app's sign-in lent to it, so the gateway sees the session every
 * other call uses and nothing asks to sign in again. [gateway] is the gateway the app is signed in to,
 * whose session the app renews for the page. Viewing only (no controls beyond closing); managing plugins
 * (installing, switching them on) stays where it lives today.
 */
@Composable
expect fun PluginWebView(url: String, gateway: String, title: String, onClose: () -> Unit)
