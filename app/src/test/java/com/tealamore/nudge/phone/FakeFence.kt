package com.tealamore.nudge.phone

import java.time.Duration

/** Android's side of [Home], which says only what the test makes it say. */
class FakeFence(override var allowed: Boolean = true, var here: Place? = Place(12.345678, -98.765432)) : Fence {
    var watched = 0
    var last: Place? = null
    var fails = false
    var ago: Duration? = null
    var whileWatching = {}

    override fun here(ago: Duration): Place? {
        this.ago = ago
        return here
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
