package com.tealamore.nudge

import android.app.Activity
import android.app.Application
import android.content.Context
import android.os.Bundle
import androidx.annotation.VisibleForTesting
import com.tealamore.nudge.assistant.Sealer
import com.tealamore.nudge.phone.AndroidKeystoreSealer
import com.tealamore.nudge.phone.Fence
import com.tealamore.nudge.phone.FirebasePushAddress
import com.tealamore.nudge.phone.Motion
import com.tealamore.nudge.phone.Nudge
import com.tealamore.nudge.phone.PlayFence
import com.tealamore.nudge.phone.PlayMotion
import com.tealamore.nudge.phone.PushAddress
import com.tealamore.nudge.phone.Uptime
import java.time.Instant

class NudgeApp : Application() {

    /** Tests swap this for a clock they can move. */
    @VisibleForTesting
    var now: () -> Instant = Instant::now

    /** And the one that nobody can set. */
    @VisibleForTesting
    var uptime: () -> Uptime = { Uptime.of(this) }

    /** Tests swap this too, because Android Keystore only exists on a phone. */
    @VisibleForTesting
    var sealer: Sealer = AndroidKeystoreSealer()

    /** And this, because tests have no Firebase. */
    @VisibleForTesting
    var pushAddress: PushAddress = FirebasePushAddress(this)

    /** And this, because tests are nowhere. */
    @VisibleForTesting
    var fence: Fence = PlayFence(this)

    /** And this, because they don't move either. */
    @VisibleForTesting
    var motion: Motion = PlayMotion(this)

    /** And this, to be a build that can update itself. */
    @VisibleForTesting
    var buildNumber: Int = BuildConfig.VERSION_CODE

    /** How many of the app's screens you can see. */
    private var visible = 0

    val nudge: Nudge by lazy {
        Nudge(this, { sealer }, { pushAddress }, { buildNumber }, { fence }, { motion }, { uptime() }, inUse = { visible > 0 }) { now() }
    }

    override fun onCreate() {
        super.onCreate()
        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            override fun onActivityStarted(activity: Activity) { visible++ }
            override fun onActivityStopped(activity: Activity) { visible-- }
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
            override fun onActivityResumed(activity: Activity) = Unit
            override fun onActivityPaused(activity: Activity) = Unit
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
            override fun onActivityDestroyed(activity: Activity) = Unit
        })
        // A force stop clears every alarm, so opening the app sets them again.
        nudge.refresh()
    }

    companion object {
        fun nudge(context: Context): Nudge = (context.applicationContext as NudgeApp).nudge
    }
}
