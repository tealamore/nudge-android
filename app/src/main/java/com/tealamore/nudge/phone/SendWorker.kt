package com.tealamore.nudge.phone

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import com.tealamore.nudge.NudgeApp
import java.time.Duration

/**
 * Sends saved answers, and whether you're home or in a car, later, when the first try didn't get through. Android runs it once there is
 * a network, even if the app was closed or the phone restarted, and again until nothing is left.
 */
class SendWorker(context: Context, params: WorkerParameters) : Worker(context, params) {

    override fun doWork(): Result {
        val assistant = NudgeApp.nudge(applicationContext).assistant
        if (assistant.state.value.unsent.isEmpty() && !assistant.homeIsNews && !assistant.rideIsNews) return Result.success()
        return if (assistant.sync()) Result.retry() else Result.success()
    }

    companion object {
        const val NAME = "send-answers"

        fun schedule(context: Context) {
            val work = OneTimeWorkRequestBuilder<SendWorker>()
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                // The app tries at once by itself. This is for when that fails.
                .setInitialDelay(Duration.ofSeconds(30))
                .setBackoffCriteria(BackoffPolicy.LINEAR, Duration.ofMinutes(5))
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(NAME, ExistingWorkPolicy.REPLACE, work)
        }
    }
}
