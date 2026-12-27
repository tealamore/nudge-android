package com.tealamore.nudge.ui

import com.tealamore.nudge.R
import com.tealamore.nudge.contract.Alert
import com.tealamore.nudge.breaks.BreakRules
import com.tealamore.nudge.contract.Change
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
    private val research = Task("example-4", "Research", 120)

    /** Each kind with the name its button gets in Settings. */
    val names = mapOf(
        Kind.HOW_LONG to R.string.example_how_long,
        Kind.PICK_CHORE to R.string.example_pick_chore,
        Kind.TIME_UP to R.string.example_time_up,
        Kind.BLOCKED_BY to R.string.example_blocked_by,
        Kind.AFTER_BLOCKER to R.string.example_after_blocker,
        Kind.TINY_TASK to R.string.example_tiny_task,
        Kind.IN_PROGRESS to R.string.example_in_progress,
        Kind.NUDGE to R.string.example_nudge,
        Kind.MORNING to R.string.example_morning
    )

    fun of(kind: String): Question? = when (kind) {
        Kind.HOW_LONG -> question(
            kind, "How long will you play?",
            "60" to "1 hour", "120" to "2 hours", Opt.NO_PLAN to "No plan"
        )
        Kind.PICK_CHORE -> question(kind, "Which chore for the break?", Opt.TASK to "Use what I typed")
            .copy(tasks = listOf(laundry, gym), allowText = true)
        Kind.TIME_UP -> question(
            kind, "Pause for this, then come back: Laundry",
            Opt.DOING to "Doing it", Opt.SNOOZE to "Snooze 15 min", Opt.NOT_THIS to "Not this",
            Opt.STOPPED to "I've stopped playing"
        ).copy(alert = Alert.RING, tasks = listOf(laundry))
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
        Kind.IN_PROGRESS -> question(
            kind, "Paused for: Laundry",
            Opt.COMPLETED to "Completed", Opt.STOP to "Stop for now", Opt.RUNNING to "It's running"
        )
        Kind.NUDGE -> question(
            kind, "Nothing crossed off since 1:30. Start the laundry?",
            Opt.DOING to "Doing it", Opt.SNOOZE to "Snooze", Opt.NOT_THIS to "Not this"
        ).copy(
            tasks = listOf(laundry),
            reasons = listOf("Nothing crossed off for 2 hours", "Laundry runs by itself")
        )
        Kind.MORNING -> question(
            kind, "Today adds up to 11 h 20 min. Move these to tomorrow?",
            Opt.MOVE to "Move to tomorrow", Opt.KEEP to "Keep the plan", Opt.UNDO to "Undo"
        ).copy(
            tasks = listOf(gym, garage),
            changes = listOf(
                Change("example-c1", "finished", research.gid, research.name, "2026-12-23"),
                Change("example-c2", "bumped", gym.gid, gym.name, "2026-12-23", "2026-12-24")
            )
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
