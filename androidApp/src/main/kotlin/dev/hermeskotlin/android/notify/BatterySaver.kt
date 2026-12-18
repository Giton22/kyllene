package dev.hermeskotlin.android.notify

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.PowerManager
import androidx.core.content.ContextCompat
import dev.hermeskotlin.core.settings.SettingsStore
import dev.hermeskotlin.core.settings.pausedByBatterySaver
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged

/**
 * Whether Android's Battery Saver is on, and from that whether Notifications anywhere is paused for it
 * ([pausedByBatterySaver]). Android sends the change only to a receiver registered in code, so it is registered for the
 * life of the process, like [AppVisibility]'s callbacks.
 */
class BatterySaver(context: Context, private val settings: SettingsStore) {

    private val power = context.getSystemService(Context.POWER_SERVICE) as PowerManager

    private val _on = MutableStateFlow(power.isPowerSaveMode)

    /** Battery Saver is on right now. */
    val on: StateFlow<Boolean> = _on.asStateFlow()

    /** Notifications anywhere is on and stands still because Battery Saver is on and the user didn't opt out. */
    val paused: Flow<Boolean> = combine(_on, settings.settings) { saver, prefs ->
        prefs?.pausedByBatterySaver(saver) == true
    }.distinctUntilChanged()

    /** [paused] as it is right now, for the notification a service starts with. */
    fun pausedNow(): Boolean = settings.settings.value?.pausedByBatterySaver(_on.value) == true

    init {
        ContextCompat.registerReceiver(
            context.applicationContext,
            object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) {
                    _on.value = power.isPowerSaveMode
                }
            },
            IntentFilter(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        // A change between reading it above and registering the receiver.
        _on.value = power.isPowerSaveMode
    }
}
