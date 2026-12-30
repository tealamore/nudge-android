package com.tealamore.nudge.phone

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import java.time.Instant

/** One alarm, for whatever comes next: the notification while you play, or a question that runs out. */
class Alarms(private val context: Context) {

    private val manager = context.getSystemService(AlarmManager::class.java)

    fun set(at: Instant?) {
        when {
            at == null -> manager.cancel(intent)
            // Also with the phone asleep, or 30 minutes could turn into an hour.
            manager.canScheduleExactAlarms() ->
                manager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at.toEpochMilli(), intent)
            else -> manager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at.toEpochMilli(), intent)
        }
    }

    private val intent: PendingIntent
        get() = PendingIntent.getBroadcast(
            context,
            0,
            Intent(context, AlarmReceiver::class.java).setAction(TICK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

    companion object {
        const val TICK = "com.tealamore.nudge.TICK"
    }
}
