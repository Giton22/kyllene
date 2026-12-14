package dev.hermeskotlin.ui.sessions

import java.text.NumberFormat
import java.util.Locale

internal actual fun quotaPercent(tenths: Int, locale: String): String =
    NumberFormat.getNumberInstance(Locale.forLanguageTag(locale)).apply {
        minimumFractionDigits = 1
        maximumFractionDigits = 1
    }.format(tenths / 10.0)
