package com.tealamore.nudge.phone

import android.content.Context
import android.util.Log
import com.google.android.gms.tasks.Tasks
import com.google.firebase.FirebaseApp
import com.google.firebase.messaging.FirebaseMessaging
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import com.tealamore.nudge.NudgeApp
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/** Where pushes for this phone go. */
interface PushAddress {
    /** Whether this build has a Firebase project at all. */
    val available: Boolean

    /** Blocks. Null when there is none, or Google can't be reached right now. */
    fun get(): String?

    /** Blocks. After this, pushes sent to the old address go nowhere. */
    fun forget()
}

/** Without google-services.json there is no Firebase, and the app works the same minus the pushes. */
class FirebasePushAddress(private val context: Context) : PushAddress {

    override val available get() = FirebaseApp.getApps(context).isNotEmpty()

    override fun get(): String? = wait { Tasks.await(FirebaseMessaging.getInstance().token, LONGEST_WAIT, TimeUnit.SECONDS) }

    override fun forget() {
        wait { Tasks.await(FirebaseMessaging.getInstance().deleteToken(), LONGEST_WAIT, TimeUnit.SECONDS) }
    }

    private fun <T> wait(task: () -> T): T? {
        if (!available) return null
        return try {
            task()
        } catch (e: ExecutionException) {
            Log.w("Nudge", "Firebase couldn't answer: ${e.cause?.javaClass?.simpleName}")
            null
        } catch (e: TimeoutException) {
            null
        }
    }

    private companion object {
        const val LONGEST_WAIT = 10L
    }
}

/**
 * A push carries only a type and an id, never what is asked, because pushes pass through Google.
 * It means "something changed", and the app then asks the assistant what.
 */
class PushService : FirebaseMessagingService() {

    override fun onMessageReceived(message: RemoteMessage) {
        val type = message.data["type"] ?: return
        NudgeApp.nudge(this).onPush(type)
    }

    override fun onNewToken(token: String) {
        NudgeApp.nudge(this).sync()
    }
}
