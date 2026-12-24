package com.tealamore.nudge

import android.app.Application
import android.content.Context
import androidx.annotation.VisibleForTesting
import com.tealamore.nudge.assistant.Sealer
import com.tealamore.nudge.phone.AndroidKeystoreSealer
import com.tealamore.nudge.phone.FirebasePushAddress
import com.tealamore.nudge.phone.Nudge
import com.tealamore.nudge.phone.PushAddress
import java.time.Instant

class NudgeApp : Application() {

    /** Tests swap this for a clock they can move. */
    @VisibleForTesting
    var now: () -> Instant = Instant::now

    /** Tests swap this too, because Android Keystore only exists on a phone. */
    @VisibleForTesting
    var sealer: Sealer = AndroidKeystoreSealer()

    /** And this, because tests have no Firebase. */
    @VisibleForTesting
    var pushAddress: PushAddress = FirebasePushAddress(this)

    val nudge: Nudge by lazy { Nudge(this, { sealer }, { pushAddress }) { now() } }

    override fun onCreate() {
        super.onCreate()
        // A force stop clears every alarm, so opening the app sets them again.
        nudge.refresh()
    }

    companion object {
        fun nudge(context: Context): Nudge = (context.applicationContext as NudgeApp).nudge
    }
}
