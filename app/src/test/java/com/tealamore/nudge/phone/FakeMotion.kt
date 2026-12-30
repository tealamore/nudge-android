package com.tealamore.nudge.phone

class FakeMotion(override var allowed: Boolean = true) : Motion {
    var watched = 0
    var watching = false
    var fails = false

    override fun watch(): Boolean {
        watched++
        watching = !fails
        return watching
    }

    override fun stop() {
        watching = false
    }
}
