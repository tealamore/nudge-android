package com.tealamore.nudge.phone

import android.app.AlarmManager
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.location.LocationManager
import android.media.AudioManager
import android.media.RingtoneManager
import android.net.Uri
import android.provider.Settings
import androidx.annotation.StringRes
import com.tealamore.nudge.NudgeApp
import com.tealamore.nudge.R

/** Something on the phone that would keep a break from ringing, or the app from knowing whether you're home or in a car, and where to change it. */
enum class Problem(@StringRes val message: Int) {
    NOTIFICATIONS_OFF(R.string.problem_notifications),
    RING_CHANNEL_OFF(R.string.problem_ring_channel),
    ALARMS_OFF(R.string.problem_alarms),
    FULL_SCREEN_OFF(R.string.problem_full_screen),
    ALARM_VOLUME_ZERO(R.string.problem_volume),
    ALARM_SOUND_NONE(R.string.problem_sound),
    HOME_NOT_ALLOWED(R.string.problem_home),
    LOCATION_OFF(R.string.problem_location),
    RIDE_NOT_ALLOWED(R.string.problem_ride);

    fun fix(context: Context): Intent {
        val app = Uri.fromParts("package", context.packageName, null)
        return when (this) {
            NOTIFICATIONS_OFF -> Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
            RING_CHANNEL_OFF -> Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
                .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                .putExtra(Settings.EXTRA_CHANNEL_ID, Notifications.RING_CHANNEL)
            ALARMS_OFF -> Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, app)
            FULL_SCREEN_OFF -> Intent(Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT, app)
            ALARM_VOLUME_ZERO, ALARM_SOUND_NONE -> Intent(Settings.ACTION_SOUND_SETTINGS)
            HOME_NOT_ALLOWED, RIDE_NOT_ALLOWED -> Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, app)
            LOCATION_OFF -> Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)
        }
    }

    companion object {
        fun find(context: Context): List<Problem> {
            val notifications = context.getSystemService(NotificationManager::class.java)
            val ring = notifications.getNotificationChannel(Notifications.RING_CHANNEL)
            return buildList {
                if (!notifications.areNotificationsEnabled()) {
                    add(NOTIFICATIONS_OFF)
                } else if (ring != null && ring.importance < NotificationManager.IMPORTANCE_HIGH) {
                    add(RING_CHANNEL_OFF)
                }
                if (!context.getSystemService(AlarmManager::class.java).canScheduleExactAlarms()) add(ALARMS_OFF)
                if (!mayUseFullScreen(notifications)) add(FULL_SCREEN_OFF)
                if (context.getSystemService(AudioManager::class.java).getStreamVolume(AudioManager.STREAM_ALARM) == 0) {
                    add(ALARM_VOLUME_ZERO)
                }
                // The ring uses the phone's own alarm sound, which can be set to none.
                if (RingtoneManager.getActualDefaultRingtoneUri(context, RingtoneManager.TYPE_ALARM) == null) {
                    add(ALARM_SOUND_NONE)
                }
                val home = NudgeApp.nudge(context).home
                if (home.state.value.isSet) {
                    if (!home.allowed) add(HOME_NOT_ALLOWED)
                    // Location can be on without Google's Location Accuracy, and then nothing watches.
                    else if (home.state.value.atHome == null || !context.getSystemService(LocationManager::class.java).isLocationEnabled) {
                        add(LOCATION_OFF)
                    }
                }
                val ride = NudgeApp.nudge(context).ride
                if (ride.state.value.isOn && !ride.allowed) add(RIDE_NOT_ALLOWED)
            }
        }

        /** Android 14 and later let you switch this off for an app. */
        private fun mayUseFullScreen(manager: NotificationManager) =
            android.os.Build.VERSION.SDK_INT < 34 || manager.canUseFullScreenIntent()
    }
}
