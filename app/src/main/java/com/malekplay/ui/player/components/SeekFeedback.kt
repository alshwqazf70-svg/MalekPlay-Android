package com.malekplay.ui.player.components

import java.text.NumberFormat
import java.util.Locale

internal fun formatSeekSeconds(milliseconds: Long, locale: Locale): String =
    NumberFormat.getNumberInstance(locale).apply {
        isGroupingUsed = false
        maximumFractionDigits = 3
        minimumFractionDigits = 0
    }.format(milliseconds.coerceAtLeast(0L) / 1000.0)
