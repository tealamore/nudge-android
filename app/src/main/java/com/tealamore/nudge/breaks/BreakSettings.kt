package com.tealamore.nudge.breaks

import kotlinx.serialization.Serializable

/** Every number the phone's own timer uses. */
@Serializable
data class BreakSettings(
    /** How long after "I'm starting to play" the one notification comes. */
    val playMinutes: Int = 30,
    /** Clears "Doing: Dishes" when nothing is tapped. */
    val forgottenChoreMinutes: Int = 60,
    /** Chores that are done come back at this hour, so a late night still counts as today. */
    val dayStartHour: Int = 11
) {
    /** Settings as numbers someone could type, kept inside what the timer can work with. */
    fun cleaned() = copy(
        playMinutes = playMinutes.coerceIn(MINUTES),
        forgottenChoreMinutes = forgottenChoreMinutes.coerceIn(MINUTES),
        dayStartHour = dayStartHour.coerceIn(0..23)
    )

    private companion object {
        val MINUTES = 1..1440
    }
}
