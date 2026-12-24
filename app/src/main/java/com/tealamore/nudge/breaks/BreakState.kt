package com.tealamore.nudge.breaks

import com.tealamore.nudge.contract.Question
import com.tealamore.nudge.contract.Task
import com.tealamore.nudge.contract.Time
import kotlinx.serialization.Serializable

/** Everything the phone's own break timer remembers. Saved after every change. */
@Serializable
data class BreakState(
    val session: BreakSession? = null,
    val question: Question? = null,
    /** A silent line with nothing to answer, like "10 minutes left". */
    val note: String? = null,
    val chores: List<Chore> = emptyList(),
    /** Chores that get going and then run by themselves, learned from "It's running". */
    val selfRunning: Set<String> = emptySet(),
    val log: List<LoggedAnswer> = emptyList()
)

/** A chore on the phone's own list, or one typed for this break only ([listed] is false). */
@Serializable
data class Chore(
    val id: String,
    val name: String,
    val minutes: Int? = null,
    val listed: Boolean = true,
    /** Hidden until this day (yyyy-MM-dd): it's done, or it was "not today". */
    val hiddenUntil: String? = null,
    /** The task from your list this stands for. Null for a chore kept only on the phone. */
    val task: Task? = null
)

@Serializable
data class BreakSession(
    val id: String,
    val startedAt: Time,
    /** What the next ring asks for. Null when there is nothing on the list. */
    val chore: Chore? = null,
    /** The chore that comes back once a shower or another chore is done. */
    val waiting: Chore? = null,
    /** Null while it's ringing and during the chore. */
    val ringAt: Time? = null,
    val headsUpAt: Time? = null,
    val snoozesUsed: Int = 0,
    /** Rings in a row that nobody answered. */
    val unanswered: Int = 0,
    /** One "What's blocking you?" per break. */
    val askedWhatsBlocking: Boolean = false
)

/** Kept so the order chores come up in can follow what has been in the way before. */
@Serializable
data class LoggedAnswer(
    val at: Time,
    val kind: String,
    /** The option's id, or [IGNORED] when nothing was tapped. */
    val option: String,
    val chore: String? = null,
    /** The chore named under Other. */
    val named: String? = null
) {
    companion object {
        const val IGNORED = "ignored"
    }
}
