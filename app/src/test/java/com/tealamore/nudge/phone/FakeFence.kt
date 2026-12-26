package com.tealamore.nudge.phone

/** Android's side of [Home], which says only what the test makes it say. */
class FakeFence(override var allowed: Boolean = true, var here: Place? = Place(12.345678, -98.765432)) : Fence {
    var watched = 0
    var last: Place? = null
    var fails = false

    override fun here(): Place? = here

    override fun watch(home: Place): Boolean {
        watched++
        last = home
        return !fails
    }

    override fun stop() {
        last = null
    }
}
