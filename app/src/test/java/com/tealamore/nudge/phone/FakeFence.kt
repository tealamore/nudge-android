package com.tealamore.nudge.phone

import java.time.Duration

/** Android's side of [Home], which says only what the test makes it say. */
class FakeFence(override var allowed: Boolean = true, var here: Place? = Place(12.345678, -98.765432)) : Fence {
    var watched = 0
    var last: Place? = null
    var fails = false
    val asked = mutableListOf<Duration>()

    /** What Android still knows from a while ago, when it's something else. */
    var recently: Place? = null
    var whileWatching = {}
    var whileLooking = {}

    override fun here(ago: Duration): Place? {
        asked += ago
        whileLooking()
        return if (ago > Fence.NOW) recently ?: here else here
    }

    override fun watch(home: Place): Boolean {
        watched++
        whileWatching()
        last = home
        return !fails
    }

    override fun stop() {
        last = null
    }
}
