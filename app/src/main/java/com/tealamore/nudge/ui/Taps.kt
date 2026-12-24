package com.tealamore.nudge.ui

/** Tells a tap that was meant for a button from one that only landed on it. Times are in milliseconds. */
class Taps {

    private var pressedAt = NEVER
    private val movedAt = mutableMapOf<Any, Long>()

    fun pressed(at: Long) {
        pressedAt = at
    }

    /** The buttons in [part] of the screen are somewhere else now, or mean something else. */
    fun moved(part: Any, at: Long) {
        movedAt[part] = at
    }

    /** Whether a button in [part] that's told at [now] that it was tapped should do its thing. */
    fun wasMeant(part: Any, now: Long): Boolean {
        val movedAt = movedAt[part] ?: return true
        // TalkBack and a keyboard press a button by name, with no touch, so those always count.
        val byTouch = now - pressedAt < LONG_PRESS
        // A press that began before the move went to the button it was aimed at.
        return !byTouch || pressedAt < movedAt || pressedAt - movedAt >= SETTLE
    }

    private companion object {
        /** About how long it takes to see that something moved and stop your finger. */
        const val SETTLE = 400L
        const val LONG_PRESS = 500L
        const val NEVER = -1_000L
    }
}
