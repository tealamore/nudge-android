package com.tealamore.nudge.phone

import android.content.Context
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import com.tealamore.nudge.NudgeApp
import java.time.Duration

/**
 * Asks Android every few hours whether you're home, because its own watch can end without a word.
 * The assistant then hears that the phone still knows, and that it isn't just off. The watch for the car can end too.
 */
class HomeWorker(context: Context, params: WorkerParameters) : Worker(context, params) {

    override fun doWork(): Result {
        NudgeApp.nudge(applicationContext).run {
            home.check()
            ride.check()
        }
        return Result.success()
    }

    companion object {
        const val NAME = "home"

        /** After a restart. Looking can take longer than Android gives a receiver. */
        fun checkNow(context: Context) {
            WorkManager.getInstance(context).enqueue(OneTimeWorkRequestBuilder<HomeWorker>().build())
        }

        fun schedule(context: Context, wanted: Boolean) {
            val work = WorkManager.getInstance(context)
            if (!wanted) work.cancelUniqueWork(NAME)
            else work.enqueueUniquePeriodicWork(
                NAME, ExistingPeriodicWorkPolicy.KEEP, PeriodicWorkRequestBuilder<HomeWorker>(Duration.ofHours(3)).build()
            )
        }
    }
}
