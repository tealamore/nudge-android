package com.tealamore.nudge.phone

import android.Manifest
import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.util.Log
import com.google.android.gms.common.api.ApiException
import com.google.android.gms.location.CurrentLocationRequest
import com.google.android.gms.location.Geofence
import com.google.android.gms.location.GeofencingEvent
import com.google.android.gms.location.GeofencingRequest
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import com.google.android.gms.tasks.Tasks
import com.tealamore.nudge.NudgeApp
import java.time.Duration
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * Google Play services does the watching. It shares what the phone finds out anyway, so the app
 * doesn't run or use the battery until you leave or come back.
 */
class PlayFence(private val context: Context) : Fence {

    override val allowed get() = precise && granted(Manifest.permission.ACCESS_BACKGROUND_LOCATION)

    private val precise get() = granted(Manifest.permission.ACCESS_FINE_LOCATION)

    private fun granted(permission: String) = context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    @SuppressLint("MissingPermission")
    override fun here(ago: Duration): Place? {
        if (!precise) return null
        val request = CurrentLocationRequest.Builder()
            .setPriority(Priority.PRIORITY_HIGH_ACCURACY)
            .setMaxUpdateAgeMillis(ago.toMillis())
            .setDurationMillis(TimeUnit.SECONDS.toMillis(LONGEST_LOOK))
            .build()
        val found = try {
            Tasks.await(
                LocationServices.getFusedLocationProviderClient(context).getCurrentLocation(request, null),
                LONGEST_LOOK + 5, TimeUnit.SECONDS
            )
        } catch (e: ExecutionException) {
            null
        } catch (e: TimeoutException) {
            null
        }
        return found?.takeIf { it.hasAccuracy() && it.accuracy <= RADIUS_METERS / 2 }?.let { Place(it.latitude, it.longitude) }
    }

    @SuppressLint("MissingPermission")
    override fun watch(home: Place): Boolean {
        val around = Geofence.Builder()
            .setRequestId(NAME)
            .setCircularRegion(home.latitude, home.longitude, RADIUS_METERS)
            .setTransitionTypes(Geofence.GEOFENCE_TRANSITION_ENTER or Geofence.GEOFENCE_TRANSITION_EXIT)
            .setExpirationDuration(Geofence.NEVER_EXPIRE)
            .setNotificationResponsiveness(NOTICE_WITHIN_MILLIS)
            .build()
        val request = GeofencingRequest.Builder()
            // So it also says how things are now.
            .setInitialTrigger(GeofencingRequest.INITIAL_TRIGGER_ENTER or GeofencingRequest.INITIAL_TRIGGER_EXIT)
            .addGeofence(around)
            .build()
        return try {
            Tasks.await(LocationServices.getGeofencingClient(context).addGeofences(request, intent()), LONGEST_LOOK, TimeUnit.SECONDS)
            true
        } catch (e: ExecutionException) {
            // Location is off, say, or Google's part of it. The number says which, and nothing about where.
            Log.w("Nudge", "Nothing watches whether you're home: ${(e.cause as? ApiException)?.statusCode ?: "no reason"}")
            false
        } catch (e: TimeoutException) {
            Log.w("Nudge", "Nothing watches whether you're home: no answer")
            false
        }
    }

    override fun stop() {
        LocationServices.getGeofencingClient(context).removeGeofences(intent())
    }

    /** Play services writes what happened into it, so it can't be immutable. Only this app's own receiver gets it. */
    private fun intent(): PendingIntent = PendingIntent.getBroadcast(
        context, 0, Intent(context, FenceReceiver::class.java), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
    )

    private companion object {
        const val NAME = "home"

        const val RADIUS_METERS = Home.NEAR_METERS.toFloat()
        const val NOTICE_WITHIN_MILLIS = 60_000
        const val LONGEST_LOOK = 20L
    }
}

/** You left home or came back, or Android tells how it is after [Fence.watch]. */
class FenceReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val event = GeofencingEvent.fromIntent(intent) ?: return
        val atHome = when {
            event.hasError() -> null
            event.geofenceTransition == Geofence.GEOFENCE_TRANSITION_ENTER -> true
            event.geofenceTransition == Geofence.GEOFENCE_TRANSITION_EXIT -> false
            else -> return
        }
        NudgeApp.nudge(context).onFence(atHome)?.let { stayFor(it) }
    }
}
