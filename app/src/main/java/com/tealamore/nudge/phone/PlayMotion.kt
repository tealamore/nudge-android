package com.tealamore.nudge.phone

import android.Manifest
import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.SystemClock
import android.util.Log
import com.google.android.gms.common.api.ApiException
import com.google.android.gms.location.ActivityRecognition
import com.google.android.gms.location.ActivityTransition
import com.google.android.gms.location.ActivityTransitionRequest
import com.google.android.gms.location.ActivityTransitionResult
import com.google.android.gms.location.DetectedActivity
import com.google.android.gms.tasks.Tasks
import com.tealamore.nudge.NudgeApp
import java.time.Duration
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/** Google Play services tells riding from walking by the phone's motion sensors, for all your apps together. */
class PlayMotion(private val context: Context) : Motion {

    override val allowed
        get() = context.checkSelfPermission(Manifest.permission.ACTIVITY_RECOGNITION) == PackageManager.PERMISSION_GRANTED

    @SuppressLint("MissingPermission")
    override fun watch(): Boolean = try {
        val client = ActivityRecognition.getClient(context)
        Tasks.await(client.requestActivityTransitionUpdates(ActivityTransitionRequest(CHANGES), intent()), LONGEST_WAIT, TimeUnit.SECONDS)
        true
    } catch (e: ExecutionException) {
        Log.w("Nudge", "Nothing watches whether you're in a car: ${(e.cause as? ApiException)?.statusCode ?: "no reason"}")
        false
    } catch (e: TimeoutException) {
        Log.w("Nudge", "Nothing watches whether you're in a car: no answer")
        false
    }

    @SuppressLint("MissingPermission")
    override fun stop() {
        if (allowed) ActivityRecognition.getClient(context).removeActivityTransitionUpdates(intent())
    }

    /** Play services writes what happened into it, so it can't be immutable. Only this app's own receiver gets it. */
    private fun intent(): PendingIntent = PendingIntent.getBroadcast(
        context, 0, Intent(context, MotionReceiver::class.java), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
    )

    private companion object {
        const val LONGEST_WAIT = 20L

        /** Walking is there in case Android misses that you got out. */
        val CHANGES = listOf(
            DetectedActivity.IN_VEHICLE to ActivityTransition.ACTIVITY_TRANSITION_ENTER,
            DetectedActivity.IN_VEHICLE to ActivityTransition.ACTIVITY_TRANSITION_EXIT,
            DetectedActivity.WALKING to ActivityTransition.ACTIVITY_TRANSITION_ENTER
        ).map { (activity, change) ->
            ActivityTransition.Builder().setActivityType(activity).setActivityTransition(change).build()
        }
    }
}

/** You got into a car or out of it, a while ago perhaps. */
class MotionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val changes = ActivityTransitionResult.extractResult(intent)?.transitionEvents.orEmpty().map {
            val riding = it.activityType == DetectedActivity.IN_VEHICLE && it.transitionType == ActivityTransition.ACTIVITY_TRANSITION_ENTER
            riding to Duration.ofNanos((SystemClock.elapsedRealtimeNanos() - it.elapsedRealTimeNanos).coerceAtLeast(0))
        }
        NudgeApp.nudge(context).onMotion(changes)?.let { stayFor(it) }
    }
}
