package dev.hermeskotlin.android

import android.content.Intent
import androidx.car.app.CarAppService
import androidx.car.app.Screen
import androidx.car.app.Session
import androidx.car.app.model.Action
import androidx.car.app.model.MessageTemplate
import androidx.car.app.model.Template
import androidx.car.app.validation.HostValidator

/** Lets Android Auto associate calls placed in Kyllene with its native in-call UI. */
internal class AutoCallService : CarAppService() {
    override fun createHostValidator(): HostValidator = HostValidator.Builder(this)
        .addAllowedHosts(androidx.car.app.R.array.hosts_allowlist_sample)
        .build()

    override fun onCreateSession(): Session = object : Session() {
        override fun onCreateScreen(intent: Intent): Screen = object : Screen(carContext) {
            @Suppress("DEPRECATION") // Use the header API available to Car App API level 1 hosts.
            override fun onGetTemplate(): Template = MessageTemplate.Builder(getString(R.string.car_call_start_on_phone))
                .setTitle(getString(R.string.app_name))
                .setHeaderAction(Action.APP_ICON)
                .build()
        }
    }
}
