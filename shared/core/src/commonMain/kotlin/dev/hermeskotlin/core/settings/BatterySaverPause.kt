package dev.hermeskotlin.core.settings

/**
 * Whether Notifications anywhere stands still for now: it is on, Android's Battery Saver is too, and the user didn't
 * ask for it to keep running then ([AppSettings.pushInBatterySaver]). A pause, not turning it off: the phone stays
 * registered with the gateway and keeps its Inbox subscriptions.
 */
fun AppSettings.pausedByBatterySaver(batterySaver: Boolean): Boolean =
    batterySaver && pushAnywhere && !pushInBatterySaver
