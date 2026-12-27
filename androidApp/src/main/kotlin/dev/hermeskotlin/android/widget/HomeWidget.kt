package dev.hermeskotlin.android.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.util.SizeF
import android.view.View
import android.widget.RemoteViews
import androidx.core.net.toUri
import dev.hermeskotlin.android.HeraldActivity
import dev.hermeskotlin.android.R
import dev.hermeskotlin.core.gateway.GatewayList
import dev.hermeskotlin.core.gateway.GatewayRepository
import dev.hermeskotlin.core.gateway.shortlist
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import kotlin.math.ceil
import kotlin.math.max

/**
 * The home-screen widget: New chat, Dictate and Call Hermes on the gateway in use (the launcher shortcuts'
 * `hermes://` links), and, with more than one gateway saved, up to six of them to switch to in a tap.
 * Drawn with plain RemoteViews, with as much of it as each placed widget's height has room for ([widgetFit]);
 * [HomeWidgets] draws it again whenever the saved gateways change.
 */
class HomeWidget : AppWidgetProvider(), KoinComponent {
    private val gateways: GatewayRepository by inject()
    private val scope: CoroutineScope by inject()

    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) = draw(context, ids)

    /** Resized: what fits has changed. */
    override fun onAppWidgetOptionsChanged(context: Context, manager: AppWidgetManager, id: Int, newOptions: Bundle) =
        draw(context, intArrayOf(id))

    private fun draw(context: Context, ids: IntArray) {
        // The saved gateways are read from storage once per process; a widget placed first thing waits for them.
        val pending = goAsync()
        scope.launch {
            try {
                redraw(context, gateways, ids)
            } finally {
                pending.finish()
            }
        }
    }

    companion object {
        private val drawing = Mutex()

        /**
         * Draws the placed widgets, [ids] or all of them, for the saved gateways as they are now. One redraw at a
         * time, each reading the gateways as it draws, so one started earlier can't finish later with an older list.
         */
        suspend fun redraw(context: Context, gateways: GatewayRepository, ids: IntArray? = null) {
            // A device without home-screen widgets (some TVs and cars) has no manager.
            val manager = context.getSystemService(AppWidgetManager::class.java) ?: return
            drawing.withLock {
                val list = gateways.all()
                (ids ?: manager.getAppWidgetIds(ComponentName(context, HomeWidget::class.java)))
                    .forEach { manager.updateAppWidget(it, views(context, list, manager.getAppWidgetOptions(it))) }
            }
        }

        /**
         * The saved gateway, by address, that [intent] asks the app to switch to, or null when it asks for none.
         * Only a tap on the widget can ask: it comes in through [SWITCH_ALIAS], which no other app can start, so
         * the same address sent to the app's public activity is ignored.
         */
        fun gatewayAsked(intent: Intent): String? = intent.data
            ?.takeIf { intent.component?.className == SWITCH_ALIAS && it.scheme == GATEWAY_SCHEME }
            ?.getQueryParameter(GATEWAY_URL)

        /** One widget's views: from Android 12 one per size the launcher may give it, which then picks. */
        private fun views(context: Context, list: GatewayList, options: Bundle): RemoteViews {
            val sizes = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                @Suppress("DEPRECATION")
                options.getParcelableArrayList<SizeF>(AppWidgetManager.OPTION_APPWIDGET_SIZES).orEmpty()
            } else {
                emptyList()
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && sizes.isNotEmpty()) {
                return RemoteViews(sizes.associateWith { views(context, list, it.height) })
            }
            // Before Android 12 a launcher reports a range. The shortest (the landscape height) always fits.
            val height = options.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT).takeIf { it > 0 } ?: SHORTEST_DP
            return views(context, list, height.toFloat())
        }

        /** The widget as [heightDp] has room for it. */
        internal fun views(context: Context, list: GatewayList, heightDp: Float): RemoteViews =
            RemoteViews(context.packageName, R.layout.home_widget).apply {
                setOnClickPendingIntent(R.id.widget_new_chat, link(context, "hermes://new-chat", 0))
                setOnClickPendingIntent(R.id.widget_dictate, link(context, "hermes://new-chat-voice", 1))
                setOnClickPendingIntent(R.id.widget_call, link(context, "hermes://voice-chat", 2))
                val saved = list.shortlist(GATEWAY_VIEWS.size)
                val fit = widgetFit(heightDp, saved.size, context.resources.configuration.fontScale)
                // With room for one row only, the one in use is still on it.
                val shown = list.shortlist(fit.gatewayRows * GATEWAYS_PER_ROW)
                ACTION_LABELS.forEach { setViewVisibility(it, if (fit.labels) View.VISIBLE else View.GONE) }
                setViewVisibility(R.id.widget_gateways, if (shown.isEmpty()) View.GONE else View.VISIBLE)
                setViewVisibility(R.id.widget_gateways_more, if (shown.size > GATEWAYS_PER_ROW) View.VISIBLE else View.GONE)
                GATEWAY_VIEWS.forEachIndexed { i, id ->
                    val gateway = shown.getOrNull(i)
                    setViewVisibility(id, if (gateway == null) View.GONE else View.VISIBLE)
                    if (gateway == null) return@forEachIndexed
                    // The one in use is marked, as the gateways sheet checks it.
                    val inUse = gateway.url == list.currentUrl
                    setTextViewText(id, if (inUse) "● ${gateway.label}" else gateway.label)
                    setContentDescription(id, context.getString(if (inUse) R.string.widget_gateway_in_use else R.string.widget_gateway_switch, gateway.label))
                    setOnClickPendingIntent(id, gatewayIntent(context, gateway.url))
                }
            }

        private fun link(context: Context, uri: String, code: Int): PendingIntent = PendingIntent.getActivity(
            context,
            code,
            Intent(Intent.ACTION_VIEW, uri.toUri(), context, HeraldActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        /**
         * The tap that switches to the saved gateway at [url]. The address is in the intent's data, which is what
         * tells one PendingIntent from another: each gateway keeps its own, wherever it's drawn, so a tap on a
         * widget the launcher hasn't drawn again yet still switches to the gateway its label names.
         */
        internal fun gatewayIntent(context: Context, url: String): PendingIntent = PendingIntent.getActivity(
            context,
            GATEWAY_REQUEST,
            Intent(Intent.ACTION_VIEW, Uri.Builder().scheme(GATEWAY_SCHEME).authority("gateway").appendQueryParameter(GATEWAY_URL, url).build())
                .setComponent(ComponentName(context, SWITCH_ALIAS))
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        /** The gateways the widget has room for, in two rows of three; the rest are a tap further, in the app. */
        private val GATEWAY_VIEWS = listOf(
            R.id.widget_gateway_0, R.id.widget_gateway_1, R.id.widget_gateway_2,
            R.id.widget_gateway_3, R.id.widget_gateway_4, R.id.widget_gateway_5,
        )
        private val ACTION_LABELS = listOf(R.id.widget_new_chat_label, R.id.widget_dictate_label, R.id.widget_call_label)
        internal const val GATEWAYS_PER_ROW = 3

        /** Past the actions' request codes. */
        private const val GATEWAY_REQUEST = 100

        /** The manifest's alias of the app's activity for a gateway tapped on the widget; not exported. */
        internal const val SWITCH_ALIAS = "dev.hermeskotlin.android.WidgetGatewaySwitch"
        private const val GATEWAY_SCHEME = "widget"
        private const val GATEWAY_URL = "url"

        /** home_widget_info.xml's minResizeHeight. */
        private const val SHORTEST_DP = 70
    }
}

/** What of the widget a height has room for: how many rows of gateways, and whether the actions keep their labels. */
internal data class WidgetFit(val gatewayRows: Int, val labels: Boolean)

/**
 * The most of the widget that fits [heightDp] with [gateways] to show, at the system's [fontScale]. The actions
 * are always there. Short of room, their labels go first (the icons say the same, and are read out by name),
 * then the second row of gateways, then the first. The heights are home_widget.xml's and its styles'.
 */
internal fun widgetFit(heightDp: Float, gateways: Int, fontScale: Float): WidgetFit {
    val rowsWanted = ceil(gateways / HomeWidget.GATEWAYS_PER_ROW.toFloat()).toInt()
    // A line of text is about 1.4 times its size, the font's own padding included.
    val row = max(32f, 13f * 1.4f * fontScale + 8f) + 6f
    val label = 4f + 12f * 1.4f * fontScale
    val actions = 20f + 6f + 40f + 4f
    return (rowsWanted downTo 0)
        .flatMap { rows -> listOf(WidgetFit(rows, labels = true), WidgetFit(rows, labels = false)) }
        .firstOrNull { actions + it.gatewayRows * row + (if (it.labels) label else 0f) <= heightDp }
        ?: WidgetFit(0, labels = false)
}

/** Draws the home-screen widgets again whenever the saved gateways, or the one in use, change. */
class HomeWidgets(private val context: Context, private val gateways: GatewayRepository, private val scope: CoroutineScope) {
    fun start() {
        scope.launch {
            // Read first: the list is empty until then, which would take the gateways off a widget showing them.
            gateways.all()
            gateways.list.collect { HomeWidget.redraw(context, gateways) }
        }
    }
}
