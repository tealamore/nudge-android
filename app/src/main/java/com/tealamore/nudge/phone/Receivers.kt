package com.tealamore.nudge.phone

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.tealamore.nudge.NudgeApp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

private const val LONGEST_HOLD = 8_000L

/** Android may stop the app once a receiver returns, so this holds on while [work] is under way. */
internal fun BroadcastReceiver.stayFor(work: Job) {
    val hold: BroadcastReceiver.PendingResult? = goAsync()
    CoroutineScope(Dispatchers.Default).launch {
        withTimeoutOrNull(LONGEST_HOLD) { work.join() }
        hold?.finish()
    }
}

/** One of the app's own alarms went off. */
class AlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        NudgeApp.nudge(context).onAlarm()?.let { stayFor(it) }
    }
}

/** A button on a notification. An answer to an old question changes nothing. */
class AnswerReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val questionId = intent.getStringExtra(QUESTION_ID) ?: return
        val option = intent.getStringExtra(OPTION) ?: return
        // It's saved already, so one that takes longer goes later.
        NudgeApp.nudge(context).answer(questionId, option)?.let { stayFor(it) }
    }

    companion object {
        const val QUESTION_ID = "question_id"
        const val OPTION = "option"
    }
}

/** Android forgets every alarm in a restart, and the clock or time zone may have moved. */
class RestartReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED -> NudgeApp.nudge(context).restore()
            Intent.ACTION_TIME_CHANGED, Intent.ACTION_TIMEZONE_CHANGED -> NudgeApp.nudge(context).refresh()
        }
    }
}
