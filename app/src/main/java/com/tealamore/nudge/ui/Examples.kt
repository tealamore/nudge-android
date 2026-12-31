package com.tealamore.nudge.ui

import com.tealamore.nudge.R
import com.tealamore.nudge.breaks.BreakRules
import com.tealamore.nudge.contract.Kind
import com.tealamore.nudge.contract.Opt
import com.tealamore.nudge.contract.Option
import com.tealamore.nudge.contract.Question
import com.tealamore.nudge.contract.Task

/** One made-up question of each kind, to see how it looks. Answers to these go nowhere. */
object Examples {

    private val laundry = Task("example-1", "Laundry", 10)
    private val gym = Task("example-2", "Gym", 60)
    private val garage = Task("example-3", "Tidy the garage", 90)

    /** Each kind with the name its button gets in Settings. */
    val names = mapOf(
        Kind.NUDGE to R.string.example_nudge,
        Kind.IN_PROGRESS to R.string.example_in_progress,
        Kind.WORKFLOW to R.string.example_workflow,
        Kind.TIMER to R.string.example_timer,
        Kind.NOTICE to R.string.example_notice,
        Kind.BLOCKED_BY to R.string.example_blocked_by,
        Kind.AFTER_BLOCKER to R.string.example_after_blocker,
        Kind.TINY_TASK to R.string.example_tiny_task
    )

    fun of(kind: String): Question? = when (kind) {
        Kind.NUDGE -> question(
            kind, "You've been playing for 30 minutes. Start laundry?",
            Opt.DOING to "Doing it", Opt.ANOTHER to "Something else"
        ).copy(tasks = listOf(laundry))
        Kind.IN_PROGRESS -> question(
            kind, "Still on Laundry?",
            Opt.COMPLETED to "Done", "going" to "Still going", Opt.STOP to "Stop for now"
        ).copy(tasks = listOf(laundry))
        Kind.WORKFLOW -> question(kind, "Washer's done.", "dryer" to "Moved to dryer", "hang" to "Hanging to dry", Opt.SNOOZE to "Snooze 15m")
        Kind.TIMER -> question(kind, "Timer: Water the plants")
        Kind.NOTICE -> question(kind, "Asana hasn't answered for half an hour. Your assistant goes on trying.")
        Kind.BLOCKED_BY -> question(
            kind, "What's blocking you?",
            Opt.SHOWER to "I want to shower", Opt.HUNGRY to "I'm hungry", Opt.TIRED to "I'm tired",
            Opt.OTHER to "Another chore first", Opt.NOT_TODAY to "Not today", Opt.OUT to "I'm out"
        ).copy(tasks = listOf(gym, garage), allowText = true)
        Kind.AFTER_BLOCKER -> question(
            kind, "Laundry: now, or in 1 or 2 hours?",
            Opt.NOW to "Now", "60" to "In 1 hour", "120" to "In 2 hours"
        )
        Kind.TINY_TASK -> question(
            kind, "Resting is fine. If you'd still like to do something small: Take out the bins",
            Opt.DOING to "Doing it"
        )
        else -> null
    }

    private fun question(kind: String, text: String, vararg options: Pair<String, String>) = Question(
        id = "example-$kind",
        kind = kind,
        text = text,
        options = options.map { (id, label) -> Option(id, label) } + BreakRules.DISMISS
    )
}
