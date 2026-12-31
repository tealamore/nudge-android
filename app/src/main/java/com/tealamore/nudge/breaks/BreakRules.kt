package com.tealamore.nudge.breaks

import com.tealamore.nudge.contract.Alert
import com.tealamore.nudge.contract.Answer
import com.tealamore.nudge.contract.Kind
import com.tealamore.nudge.contract.Opt
import com.tealamore.nudge.contract.Option
import com.tealamore.nudge.contract.Question
import com.tealamore.nudge.contract.Task
import com.tealamore.nudge.contract.label
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.util.UUID

/**
 * The timer that works with no assistant: you say that you're starting to play, and 30 minutes
 * later one notification asks you to pause for a chore. Nothing is asked before that, nothing
 * rings, and nothing comes after it until you say that you're starting again.
 *
 * It holds no clock and no state. Every call takes the state and the time and returns the new
 * state, so the whole flow can be tested without waiting or a phone.
 */
class BreakRules(
    private val settings: BreakSettings = BreakSettings(),
    private val zone: ZoneId = ZoneId.systemDefault(),
    /** Whether it's quiet hours or a rest. Then the notification is left out, and doesn't come later. */
    private val isQuiet: (Instant) -> Boolean = { false },
    private val newId: () -> String = { UUID.randomUUID().toString() }
) {
    val order = ChoreOrder(settings.dayStartHour, zone)

    /** You're starting to play. */
    fun start(state: BreakState, now: Instant): BreakState {
        if (state.session != null) return state
        return state.copy(session = BreakSession(newId(), startedAt = now, tellAt = now + minutes(settings.playMinutes)))
    }

    /** You've stopped, or the assistant sees your game and tells you itself. */
    fun stop(state: BreakState): BreakState = state.copy(session = null)

    /** Whether it's time for the notification, which only [tell] makes. */
    fun tellIsDue(state: BreakState, now: Instant) = state.session?.tellAt?.let { it <= now } == true

    /**
     * The one notification, and the end of the session. It's left out when it would come at a bad
     * time: in quiet hours, while you're doing something ([busy]), or long after it was due.
     */
    fun tell(state: BreakState, now: Instant, busy: Boolean = false): BreakState {
        val session = state.session?.takeIf { tellIsDue(state, now) } ?: return state
        val over = stop(state)
        val late = Duration.between(session.tellAt, now)
        return if (busy || state.question?.kind == Kind.IN_PROGRESS || isQuiet(now) || late > LATEST) over
        else over.copy(question = pauseFor(session, order.open(state, now).firstOrNull(), now))
    }

    /** Applies an answer. An answer to an old question changes nothing, so a double tap is safe. */
    fun answer(state: BreakState, questionId: String, answer: Answer): BreakState {
        val question = state.question
        if (question == null || question.id != questionId) return state
        if (question.options.none { it.id == answer.option }) return state
        val choreId = question.tasks.firstOrNull()?.gid
        val chore = state.chores.firstOrNull { it.id == choreId }
        val closed = state.copy(question = null)
        return when {
            // A task from your list is the assistant's to follow (see Nudge.answer).
            question.kind == Kind.NUDGE && answer.option == Opt.DOING && chore != null && chore.task == null ->
                closed.copy(question = inProgress(chore, answer.answeredAt))
            answer.option == Opt.COMPLETED -> hide(closed, choreId, answer.answeredAt)
            else -> closed
        }
    }

    /** Clears what ran out by [now]. Safe to call at any time, any number of times. */
    fun tick(state: BreakState, now: Instant): BreakState {
        val question = state.question?.takeIf { it.isOurs() && (it.expiresAt == null || it.expiresAt > now) }
        return state.copy(session = state.session?.takeIf { it.tellAt != null }, question = question)
    }

    /** An older version could have asked something else, or have been in the middle of a task from your list. */
    private fun Question.isOurs() = kind == Kind.NUDGE || kind == Kind.NOTICE ||
        (kind == Kind.IN_PROGRESS && tasks.none { isTask(it.gid) } && tasks.isNotEmpty())

    /** When [tick] or [tell] next has something to do, or null. */
    fun nextTickAt(state: BreakState): Instant? = listOfNotNull(state.session?.tellAt, state.question?.expiresAt).minOrNull()

    /**
     * Today's tasks from the assistant join the phone's own chores, so you can be asked to pause
     * for either. When the one it asks about is off the list, there's nothing left to ask.
     */
    fun withTasks(state: BreakState, tasks: List<Task>): BreakState {
        val listed = tasks.map { Chore(idOf(it), it.label, it.pick?.minutes ?: it.minutes, task = it) }
        val chores = state.chores.filter { it.task == null } + listed.distinctBy { it.id }
        val gone = state.question?.tasks?.any { isTask(it.gid) && chores.none { chore -> chore.id == it.gid } } == true
        return state.copy(chores = chores, question = state.question.takeUnless { gone })
    }

    private fun hide(state: BreakState, choreId: String?, now: Instant): BreakState {
        val tomorrow = order.day(now).plusDays(1).toString()
        return state.copy(chores = state.chores.map { if (it.id == choreId) it.copy(hiddenUntil = tomorrow) else it })
    }

    // ---- The questions ----

    private fun pauseFor(session: BreakSession, chore: Chore?, now: Instant): Question {
        val played = Duration.between(session.startedAt, now).toMinutes()
        val soFar = "You've been playing for $played minute${if (played == 1L) "" else "s"}."
        return Question(
            id = newId(),
            kind = if (chore == null) Kind.NOTICE else Kind.NUDGE,
            sessionId = session.id,
            text = if (chore == null) "$soFar $NOTHING_TODAY" else "$soFar ${phrase(chore)}",
            options = listOfNotNull(Option(Opt.DOING, "Doing it").takeIf { chore != null }, DISMISS),
            tasks = listOfNotNull(chore).map(::asTask),
            createdAt = now,
            expiresAt = now + LASTS
        )
    }

    /** "Start laundry?", "Gym for 60 minutes?" or "Gym?", as the assistant puts it. */
    private fun phrase(chore: Chore) = when {
        order.runsByItself(chore) -> "Start ${chore.name.replaceFirstChar { it.lowercase() }}?"
        chore.minutes != null -> "${chore.name} for ${chore.minutes} minutes?"
        else -> "${chore.name}?"
    }

    private fun inProgress(chore: Chore, now: Instant) = Question(
        id = newId(),
        kind = Kind.IN_PROGRESS,
        alert = Alert.SILENT,
        text = "Doing: ${chore.name}",
        options = listOf(Option(Opt.COMPLETED, "Done"), Option(Opt.STOP, "Stop for now"), DISMISS),
        tasks = listOf(asTask(chore)),
        createdAt = now,
        expiresAt = now + minutes(settings.forgottenChoreMinutes)
    )

    private fun asTask(chore: Chore) = Task(gid = chore.id, name = chore.name, minutes = chore.minutes)

    companion object {
        const val NOTHING_TODAY = "There's nothing to do from your list right now, so take a break whenever you like."

        /** Later than this means that the phone was off, and it would only be confusing. */
        private val LATEST: Duration = Duration.ofMinutes(15)

        /** How long the notification stays when nothing is tapped. */
        private val LASTS: Duration = Duration.ofHours(1)

        private const val TASK = "task"

        /** The way out of every question. */
        val DISMISS = Option(Opt.DISMISS, "Dismiss")

        /** The id of the chore that stands for this task from the assistant's list. */
        fun idOf(task: Task) = listOfNotNull(TASK, task.gid, task.pick?.subtask, task.pick?.blockMinutes).joinToString(":")

        /** Whether a chore with this id stands for a task from the assistant's list. */
        fun isTask(choreId: String) = choreId.startsWith("$TASK:")

        fun minutes(count: Int): Duration = Duration.ofMinutes(count.toLong())
    }
}
