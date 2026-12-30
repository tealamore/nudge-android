package com.tealamore.nudge.breaks

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/** Which chore comes first: one that runs by itself, and then the shortest. */
class ChoreOrder(private val dayStartHour: Int, private val zone: ZoneId) {

    /** The day it counts as at [now]. Before the day starts, that's still yesterday. */
    fun day(now: Instant): LocalDate = now.atZone(zone).minusHours(dayStartHour.toLong()).toLocalDate()

    fun open(state: BreakState, now: Instant): List<Chore> = state.chores
        .filter { it.hiddenUntil == null || LocalDate.parse(it.hiddenUntil) <= day(now) }
        .sortedWith(compareBy({ !runsByItself(it) }, { it.minutes ?: Int.MAX_VALUE }))

    fun runsByItself(chore: Chore) =
        chore.task?.selfRunning ?: chore.name.lowercase().split(NOT_LETTERS).any { it in SELF_RUNNING_WORDS }

    private companion object {
        val SELF_RUNNING_WORDS = setOf("laundry", "wash", "dishes", "dishwasher")
        val NOT_LETTERS = Regex("[^\\p{L}]+")
    }
}
