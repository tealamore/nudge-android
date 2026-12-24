package com.tealamore.nudge.breaks

import com.tealamore.nudge.contract.Kind
import com.tealamore.nudge.contract.Opt
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/**
 * Which chore comes first, from the spec: one that runs by itself, then one put off today because
 * something was in the way, then one named under Other in the past week, then the shortest.
 */
class ChoreOrder(private val dayStartHour: Int, private val zone: ZoneId) {

    /** The day it counts as at [now]. Before the day starts, that's still yesterday. */
    fun day(now: Instant): LocalDate = now.atZone(zone).minusHours(dayStartHour.toLong()).toLocalDate()

    fun open(state: BreakState, now: Instant): List<Chore> {
        val today = day(now)
        val recentlyStarted = state.log
            .filter { it.option == Opt.RUNNING && it.at > now - RUNS_FOR }
            .mapNotNull { it.chore?.key() }
        val putOff = state.log
            .filter { it.kind == Kind.BLOCKED_BY && it.option in PUT_OFF && day(it.at) == today }
            .mapNotNull { it.chore?.key() }
        val inTheWay = state.log
            .filter { it.option == Opt.OTHER && it.at > now - Duration.ofDays(7) }
            .mapNotNull { it.named?.key() }

        return state.chores
            .filter { it.hiddenUntil == null || LocalDate.parse(it.hiddenUntil) <= today }
            .filter { it.name.key() !in recentlyStarted }
            .sortedWith(
                compareBy(
                    { chore ->
                        when {
                            chore.task?.selfRunning == true || runsByItself(state, chore.name) -> 0
                            chore.name.key() in putOff -> 1
                            chore.name.key() in inTheWay -> 2
                            else -> 3
                        }
                    },
                    { it.minutes ?: Int.MAX_VALUE }
                )
            )
    }

    fun runsByItself(state: BreakState, name: String) =
        name.key() in state.selfRunning || name.key().split(NOT_LETTERS).any { it in SELF_RUNNING_WORDS }

    companion object {
        private val SELF_RUNNING_WORDS = setOf("laundry", "wash", "dishes", "dishwasher")
        private val PUT_OFF = setOf(Opt.SHOWER, Opt.HUNGRY, Opt.OTHER)
        private val NOT_LETTERS = Regex("[^\\p{L}]+")

        /** How long a chore that runs by itself is left alone after it's started. */
        private val RUNS_FOR: Duration = Duration.ofHours(1)
    }
}

/** Chores are matched by name, whatever the capitals or spaces. */
internal fun String.key() = trim().lowercase()
