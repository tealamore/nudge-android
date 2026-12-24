package com.tealamore.nudge.breaks

import kotlinx.serialization.Serializable

/** Every number the phone's own break timer uses. All are the spec's starting guesses. */
@Serializable
data class BreakSettings(
    val shortPlayMinutes: Int = 60,
    val longPlayMinutes: Int = 120,
    /** With no plan, or after Not today. */
    val checkInMinutes: Int = 90,
    val headsUpMinutes: Int = 10,
    val firstSnoozeMinutes: Int = 15,
    val secondSnoozeMinutes: Int = 5,
    val longestRingMinutes: Int = 5,
    /** Once the snoozes run out. */
    val ringAgainMinutes: Int = 15,
    val hungryMinutes: Int = 30,
    /** Clears "Paused for" when nothing is tapped. */
    val forgottenChoreMinutes: Int = 60,
    /** "How long?" after a chore: no answer by then means the session is over. */
    val sameSessionMinutes: Int = 10,
    val tinyTaskMinutes: Int = 5,
    /** Chores that are done or "not today" come back at this hour, so a late night still counts as today. */
    val dayStartHour: Int = 11
) {
    val snoozes get() = listOf(firstSnoozeMinutes, secondSnoozeMinutes)

    /** Settings as numbers someone could type, kept inside what the timer can work with. */
    fun cleaned() = copy(
        shortPlayMinutes = shortPlayMinutes.coerceIn(MINUTES),
        longPlayMinutes = longPlayMinutes.coerceIn(MINUTES),
        checkInMinutes = checkInMinutes.coerceIn(MINUTES),
        headsUpMinutes = headsUpMinutes.coerceIn(MINUTES),
        firstSnoozeMinutes = firstSnoozeMinutes.coerceIn(MINUTES),
        secondSnoozeMinutes = secondSnoozeMinutes.coerceIn(MINUTES),
        longestRingMinutes = longestRingMinutes.coerceIn(1..30),
        ringAgainMinutes = ringAgainMinutes.coerceIn(MINUTES),
        hungryMinutes = hungryMinutes.coerceIn(MINUTES),
        forgottenChoreMinutes = forgottenChoreMinutes.coerceIn(MINUTES),
        sameSessionMinutes = sameSessionMinutes.coerceIn(MINUTES),
        tinyTaskMinutes = tinyTaskMinutes.coerceIn(MINUTES),
        dayStartHour = dayStartHour.coerceIn(0..23)
    )

    private companion object {
        val MINUTES = 1..1440
    }
}
