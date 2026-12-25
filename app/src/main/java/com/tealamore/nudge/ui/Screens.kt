package com.tealamore.nudge.ui

import android.content.Context
import android.text.format.DateFormat
import android.text.format.DateUtils
import android.view.View
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import java.time.Instant
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.util.Locale

/** "8:05 PM", with the date when it wasn't today. */
fun Context.day(at: Instant): String = DateUtils.formatDateTime(
    this, at.toEpochMilli(),
    DateUtils.FORMAT_SHOW_TIME or if (DateUtils.isToday(at.toEpochMilli())) 0 else DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_ABBREV_MONTH
)

/** "Dec 21". A date the app can't read is shown as it came. */
fun shortDate(date: String): String = try {
    LocalDate.parse(date).format(DateTimeFormatter.ofPattern(DateFormat.getBestDateTimePattern(Locale.getDefault(), "MMMd")))
} catch (e: DateTimeParseException) {
    date
}

/** Keeps a screen clear of the status bar, the navigation bar and the keyboard. */
fun View.padForSystemBars() {
    ViewCompat.setOnApplyWindowInsetsListener(this) { view, insets ->
        val space = insets.getInsets(
            WindowInsetsCompat.Type.systemBars() or
                WindowInsetsCompat.Type.displayCutout() or
                WindowInsetsCompat.Type.ime()
        )
        view.updatePadding(left = space.left, top = space.top, right = space.right, bottom = space.bottom)
        WindowInsetsCompat.CONSUMED
    }
}
