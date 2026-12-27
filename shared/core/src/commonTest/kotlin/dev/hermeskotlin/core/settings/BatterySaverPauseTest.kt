package dev.hermeskotlin.core.settings

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class BatterySaverPauseTest {

    @Test
    fun notificationsAnywherePausesWhileBatterySaverIsOn() {
        assertTrue(AppSettings(pushAnywhere = true).pausedByBatterySaver(batterySaver = true))
    }

    @Test
    fun itKeepsRunningOnceBatterySaverEnds() {
        assertFalse(AppSettings(pushAnywhere = true).pausedByBatterySaver(batterySaver = false))
    }

    @Test
    fun theUserCanKeepItRunningInBatterySaver() {
        assertFalse(AppSettings(pushAnywhere = true, pushInBatterySaver = true).pausedByBatterySaver(batterySaver = true))
    }

    @Test
    fun withNotificationsAnywhereOffThereIsNothingToPause() {
        assertFalse(AppSettings(pushAnywhere = false).pausedByBatterySaver(batterySaver = true))
    }

    @Test
    fun pausingIsTheDefault() {
        assertFalse(AppSettings().pushInBatterySaver)
        assertEquals(true, AppSettings(pushAnywhere = true).pausedByBatterySaver(batterySaver = true))
    }
}
