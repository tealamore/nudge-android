package com.tealamore.nudge.phone

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import com.tealamore.nudge.ui.MainActivity
import java.time.Instant

/**
 * The ring has an alarm of its own, set the way a clock app sets one, so it goes off on time even
 * in deep sleep. Everything smaller (the heads-up, a question running out) shares a second one.
 */
class Alarms(private val context: Context) {

    private val manager = context.getSystemService(AlarmManager::class.java)

    fun set(ringAt: Instant?, tickAt: Instant?) {
        setRing(ringAt)
        setTick(tickAt.takeIf { it != ringAt })
    }

    private fun setRing(at: Instant?) {
        val intent = intent(RING)
        when {
            at == null -> manager.cancel(intent)
            manager.canScheduleExactAlarms() -> {
                val open = PendingIntent.getActivity(
                    context, 0, Intent(context, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
                )
                manager.setAlarmClock(AlarmManager.AlarmClockInfo(at.toEpochMilli(), open), intent)
            }
            // Late is better than never. The main screen says that rings may be late.
            else -> manager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at.toEpochMilli(), intent)
        }
    }

    private fun setTick(at: Instant?) {
        val intent = intent(TICK)
        when {
            at == null -> manager.cancel(intent)
            manager.canScheduleExactAlarms() ->
                manager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at.toEpochMilli(), intent)
            else -> manager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at.toEpochMilli(), intent)
        }
    }

    private fun intent(action: String): PendingIntent = PendingIntent.getBroadcast(
        context,
        0,
        Intent(context, AlarmReceiver::class.java).setAction(action),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
    )

    companion object {
        const val RING = "com.tealamore.nudge.RING"
        const val TICK = "com.tealamore.nudge.TICK"
    }
}
