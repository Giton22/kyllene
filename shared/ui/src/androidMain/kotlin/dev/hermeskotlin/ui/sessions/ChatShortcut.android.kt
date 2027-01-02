package dev.hermeskotlin.ui.sessions

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat
import dev.hermeskotlin.core.chat.AppLink
import dev.hermeskotlin.core.sessions.SessionSummary

/** The activity every chat link opens, whichever app icon alias is the launcher entry. */
private const val HERALD_ACTIVITY = "dev.hermeskotlin.android.HeraldActivity"

@Composable
internal actual fun rememberChatShortcut(): ChatShortcut {
    val context = LocalContext.current
    return remember(context) {
        ChatShortcut(
            available = runCatching { ShortcutManagerCompat.isRequestPinShortcutSupported(context) }.getOrDefault(false),
            add = { session -> requestChatShortcut(context, session) },
        )
    }
}

/** Asks the launcher to pin [session]'s chat to the home screen; false when it didn't take the request. */
internal fun requestChatShortcut(context: Context, session: SessionSummary): Boolean =
    runCatching {
        ShortcutManagerCompat.requestPinShortcut(context, chatShortcutInfo(context, session), null)
    }.getOrDefault(false)

/** The shortcut Android pins: the chat's title over the app's icon, opening `hermes://session/<id>`. */
internal fun chatShortcutInfo(context: Context, session: SessionSummary): ShortcutInfoCompat {
    val label = chatShortcutLabel(session)
    val icon = context.applicationInfo.icon.takeIf { it != 0 } ?: android.R.drawable.sym_def_app_icon
    return ShortcutInfoCompat.Builder(context, chatShortcutId(session.id))
        // Under the app icon's launcher entry by name, as bot shortcuts are: the user may have picked another
        // icon alias, and Android would otherwise attach the shortcut to the old entry.
        .apply { context.packageManager.getLaunchIntentForPackage(context.packageName)?.component?.let(::setActivity) }
        .setShortLabel(label)
        .setLongLabel(label)
        .setIcon(IconCompat.createWithResource(context, icon))
        .setIntent(chatShortcutIntent(context, session.id))
        .build()
}

/** A shortcut id of its own per chat, so pinning a second chat leaves the first one alone. */
internal fun chatShortcutId(sessionId: String): String = "chat:$sessionId"

/** The menu's label: the chat's name, on one line. */
internal fun chatShortcutLabel(session: SessionSummary): String =
    session.displayTitle.lineSequence().firstOrNull { it.isNotBlank() }?.trim().orEmpty().ifBlank { "Untitled session" }

/** Opens [sessionId] in Kyllene, whether the app is closed now or another chat is open. */
internal fun chatShortcutIntent(context: Context, sessionId: String): Intent {
    val uri = Uri.Builder().scheme(AppLink.SCHEME).authority("session").appendPath(sessionId).build()
    return Intent(Intent.ACTION_VIEW)
        .setComponent(ComponentName(context.packageName, HERALD_ACTIVITY))
        .setData(uri)
        .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
}
