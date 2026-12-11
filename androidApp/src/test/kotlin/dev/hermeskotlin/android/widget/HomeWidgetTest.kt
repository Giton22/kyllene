package dev.hermeskotlin.android.widget

import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.view.View
import android.widget.FrameLayout
import android.widget.TextView
import androidx.core.net.toUri
import dev.hermeskotlin.android.HeraldActivity
import dev.hermeskotlin.android.R
import dev.hermeskotlin.core.gateway.GatewayList
import dev.hermeskotlin.core.gateway.GatewayRepository
import dev.hermeskotlin.core.gateway.SavedGateway
import dev.hermeskotlin.core.storage.InMemoryKeyValueStore
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class HomeWidgetTest {
    private val context = RuntimeEnvironment.getApplication()
    private val one = SavedGateway("https://one.example", name = "One")
    private val two = SavedGateway("https://two.example", name = "Two")
    private val three = SavedGateway("https://three.example", name = "Three")
    private val four = SavedGateway("https://four.example", name = "Four")

    /** The widget drawn for [list] at [heightDp], as a launcher shows it. */
    private fun drawn(list: GatewayList, heightDp: Float = 200f): View =
        HomeWidget.views(context, list, heightDp).apply(context, FrameLayout(context))

    private fun View.gateway(id: Int): TextView = findViewById(id)

    private fun shown(view: View, id: Int) = view.findViewById<View>(id).visibility == View.VISIBLE

    @Test
    fun theShortestWidgetKeepsItsActionsAndDropsTheRest() {
        // 70dp is the least a launcher may resize it to (home_widget_info.xml).
        assertEquals(WidgetFit(0, labels = false), widgetFit(70f, gateways = 2, fontScale = 1f))
        assertEquals(WidgetFit(0, labels = false), widgetFit(70f, gateways = 6, fontScale = 1f))
        assertEquals(WidgetFit(0, labels = false), widgetFit(70f, gateways = 6, fontScale = 2f))
    }

    @Test
    fun theLabelsGoBeforeARowOfGateways() {
        assertEquals(WidgetFit(1, labels = true), widgetFit(130f, gateways = 2, fontScale = 1f))
        assertEquals(WidgetFit(1, labels = false), widgetFit(110f, gateways = 2, fontScale = 1f))
        assertEquals(WidgetFit(2, labels = true), widgetFit(170f, gateways = 4, fontScale = 1f))
        assertEquals(WidgetFit(2, labels = false), widgetFit(150f, gateways = 4, fontScale = 1f))
        assertEquals(WidgetFit(1, labels = true), widgetFit(140f, gateways = 4, fontScale = 1f))
    }

    @Test
    fun largerTextTakesMoreRoom() {
        assertEquals(WidgetFit(2, labels = true), widgetFit(170f, gateways = 4, fontScale = 1f))
        assertEquals(WidgetFit(1, labels = true), widgetFit(170f, gateways = 4, fontScale = 2f))
    }

    @Test
    fun aShortWidgetShowsOnlyWhatFits() {
        val list = GatewayList(listOf(one, two, three, four), currentUrl = four.url, primaryUrl = one.url)
        val short = drawn(list, heightDp = 70f)
        assertEquals(false, shown(short, R.id.widget_gateways))
        assertEquals(false, shown(short, R.id.widget_new_chat_label))
        assertEquals(true, shown(short, R.id.widget_call))

        // One row: the gateway in use is still on it.
        val oneRow = drawn(list, heightDp = 140f)
        assertEquals(true, shown(oneRow, R.id.widget_gateways))
        assertEquals(false, shown(oneRow, R.id.widget_gateways_more))
        assertEquals("● Four", oneRow.gateway(R.id.widget_gateway_2).text.toString())

        val full = drawn(list, heightDp = 170f)
        assertEquals(true, shown(full, R.id.widget_gateways_more))
        assertEquals(true, shown(full, R.id.widget_new_chat_label))
    }

    @Test
    fun aGatewayDrawnBeforeAReorderStillSwitchesToTheOneItNames() {
        val before = drawn(GatewayList(listOf(one, two, three), currentUrl = three.url, primaryUrl = one.url))
        assertEquals("One", before.gateway(R.id.widget_gateway_0).text.toString())

        // Two becomes the primary and takes the first place; the launcher hasn't drawn the widget again yet.
        HomeWidget.views(context, GatewayList(listOf(one, two, three), currentUrl = three.url, primaryUrl = two.url), 200f)
        before.gateway(R.id.widget_gateway_0).performClick()

        val started = shadowOf(context).nextStartedActivity
        assertEquals(one.url, HomeWidget.gatewayAsked(started))
    }

    @Test
    fun aDeviceWithoutWidgetsDrawsNone() = runBlocking {
        shadowOf(context).removeSystemService(Context.APPWIDGET_SERVICE)

        HomeWidget.redraw(context, GatewayRepository(InMemoryKeyValueStore()))
    }

    @Test
    fun eachGatewayKeepsItsOwnTap() {
        val first = HomeWidget.gatewayIntent(context, one.url)
        assertTrue(first == HomeWidget.gatewayIntent(context, one.url))
        assertTrue(first != HomeWidget.gatewayIntent(context, two.url))
        assertEquals(one.url, HomeWidget.gatewayAsked(shadowOf(first).savedIntent))
    }

    @Test
    fun onlyTheWidgetsOwnTapAsksForAGateway() {
        val asked = shadowOf(HomeWidget.gatewayIntent(context, one.url)).savedIntent
        assertEquals(ComponentName(context, HomeWidget.SWITCH_ALIAS), asked.component)

        // The same address sent to the activity other apps can start asks for nothing.
        assertNull(HomeWidget.gatewayAsked(Intent(asked).setClass(context, HeraldActivity::class.java)))
        assertNull(HomeWidget.gatewayAsked(Intent(Intent.ACTION_VIEW, asked.data)))
        assertNull(HomeWidget.gatewayAsked(Intent(Intent.ACTION_VIEW, "hermes://new-chat".toUri(), context, HeraldActivity::class.java)))
    }
}
