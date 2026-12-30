package com.tealamore.nudge.phone

import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.location.LocationManager
import android.net.Uri
import android.provider.Settings
import androidx.annotation.StringRes
import com.tealamore.nudge.NudgeApp
import com.tealamore.nudge.R

/** Something on the phone that would keep a notification from showing, or the app from knowing whether you're home, and where to change it. */
enum class Problem(@StringRes val message: Int) {
    NOTIFICATIONS_OFF(R.string.problem_notifications),
    HOME_NOT_ALLOWED(R.string.problem_home),
    LOCATION_OFF(R.string.problem_location);

    fun fix(context: Context): Intent {
        val app = Uri.fromParts("package", context.packageName, null)
        return when (this) {
            NOTIFICATIONS_OFF -> Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
            HOME_NOT_ALLOWED -> Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, app)
            LOCATION_OFF -> Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)
        }
    }

    companion object {
        fun find(context: Context): List<Problem> {
            return buildList {
                if (!context.getSystemService(NotificationManager::class.java).areNotificationsEnabled()) add(NOTIFICATIONS_OFF)
                val home = NudgeApp.nudge(context).home
                if (home.state.value.isSet) {
                    if (!home.allowed) add(HOME_NOT_ALLOWED)
                    // Location can be on without Google's Location Accuracy, and then nothing watches.
                    else if (home.state.value.atHome == null || !context.getSystemService(LocationManager::class.java).isLocationEnabled) {
                        add(LOCATION_OFF)
                    }
                }
            }
        }
    }
}
