package dev.hermeskotlin.ui.chat

import android.app.SearchManager
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.net.Uri
import androidx.compose.foundation.text.contextmenu.data.ProcessTextKey
import androidx.compose.foundation.text.contextmenu.data.TextContextMenuComponent
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext

@Composable
internal actual fun rememberWebSearch(): ((String) -> Unit)? {
    val context = LocalContext.current
    return remember(context) { { text -> context.searchTheWeb(text) } }
}

/** Searches for [text], falling back to a search URL when no app takes the search intent. */
internal fun Context.searchTheWeb(text: String) {
    try {
        startActivity(webSearchIntent(text).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    } catch (_: ActivityNotFoundException) {
        runCatching { startActivity(webSearchUrlIntent(text).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
    }
}

/** The intent the system's own Web search item sends, with [text] as its query. */
internal fun webSearchIntent(text: String): Intent =
    Intent(Intent.ACTION_WEB_SEARCH).putExtra(SearchManager.QUERY, text)

/** Where a search goes when the phone has no app for [Intent.ACTION_WEB_SEARCH]. */
internal fun webSearchUrlIntent(text: String): Intent =
    Intent(Intent.ACTION_VIEW, Uri.parse("https://www.google.com/search?q=" + Uri.encode(text)))

internal actual fun isProcessTextHandler(component: TextContextMenuComponent): Boolean =
    component.key is ProcessTextKey

@Composable
internal actual fun rememberProcessTextHandlers(): List<ProcessTextHandler> {
    val context = LocalContext.current
    return remember(context) {
        context.processTextActivities().map { info ->
            val label = info.loadLabel(context.packageManager).toString()
            val className = info.activityInfo.packageName to info.activityInfo.name
            ProcessTextHandler(label) { text ->
                runCatching { context.startActivity(processTextIntent(className.first, className.second, text)) }
            }
        }
    }
}

/** The phone's PROCESS_TEXT handlers, taken the way Compose takes them: exported, or the app's own. */
internal fun Context.processTextActivities(): List<ResolveInfo> {
    val query = Intent(Intent.ACTION_PROCESS_TEXT).setType("text/plain")
    return runCatching { packageManager.queryIntentActivities(query, 0) }.getOrDefault(emptyList()).filter { info ->
        val activity = info.activityInfo
        activity.packageName == packageName ||
            (activity.exported &&
                (activity.permission == null ||
                    checkSelfPermission(activity.permission) == PackageManager.PERMISSION_GRANTED))
    }
}

/**
 * The intent a PROCESS_TEXT handler is started with, the one Compose's own PROCESS_TEXT items send: [text] as the
 * processed text, and, as Compose puts it, whether the text is editable (the chat's selection is not).
 */
internal fun processTextIntent(packageName: String, activityName: String, text: String): Intent =
    Intent(Intent.ACTION_PROCESS_TEXT)
        .setType("text/plain")
        .putExtra(Intent.EXTRA_PROCESS_TEXT, text)
        .putExtra(Intent.EXTRA_PROCESS_TEXT_READONLY, false)
        .setClassName(packageName, activityName)
