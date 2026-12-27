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
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.UUID

/**
 * The break timer that works with no assistant: how long, which chore, the ring, the snoozes and
 * "What's blocking you?".
 *
 * It holds no clock and no state. Every call takes the state and the time and returns the new
 * state, so the whole flow can be tested without waiting or a phone.
 */
class BreakRules(
    private val settings: BreakSettings = BreakSettings(),
    private val zone: ZoneId = ZoneId.systemDefault(),
    /** Whether it's quiet hours or a rest, when one ring is enough. */
    private val isQuiet: (Instant) -> Boolean = { false },
    private val newId: () -> String = { UUID.randomUUID().toString() }
) {
    val order = ChoreOrder(settings.dayStartHour, zone)

    /** You're starting to play. Rings after the check-in time unless a length is picked. */
    fun start(state: BreakState, now: Instant): BreakState {
        if (state.session != null) return state
        val session = BreakSession(
            id = newId(),
            startedAt = now,
            chore = order.open(state, now).firstOrNull(),
            ringAt = now + minutes(settings.checkInMinutes)
        )
        return state.copy(session = session, note = null, question = howLong(session, now, Alert.SILENT))
    }

    /** You've stopped playing: nothing rings, and the chore stays as a silent line. */
    fun stop(state: BreakState): BreakState {
        val chore = state.session?.let { it.waiting ?: it.chore }
        return state.copy(
            session = null,
            question = null,
            note = chore?.let { "When you're ready: ${it.name}" }
        )
    }

    /**
     * The assistant saw you start a game and asks from now on. A chore you're in the middle of keeps
     * its "Paused for" until you say you're done.
     */
    fun handOver(state: BreakState): BreakState =
        if (state.session == null || state.question?.kind == Kind.IN_PROGRESS) state
        else state.copy(session = null, question = null, note = null)

    /** You start a task from your list by yourself, so the break is now. */
    fun pauseFor(state: BreakState, task: Task, now: Instant): BreakState {
        val chore = state.chores.firstOrNull { it.id == idOf(task) } ?: Chore(idOf(task), task.label, task.pick?.minutes ?: task.minutes, task = task)
        val paused = state.copy(note = null)
            .withSession { it.copy(chore = chore, waiting = null, ringAt = null, headsUpAt = null, unanswered = 0) }
        return paused.copy(question = inProgress(paused, chore, now))
    }

    /** Applies an answer. An answer to an old question changes nothing, so a double tap is safe. */
    fun answer(state: BreakState, questionId: String, answer: Answer): BreakState {
        val question = state.question
        if (question == null || question.id != questionId) return state
        if (question.options.none { it.id == answer.option }) return state
        val now = answer.answeredAt
        if (answer.option == Opt.DISMISS) return dismissed(state, question, now)
        val chosen = if (question.kind == Kind.PICK_CHORE || answer.option == Opt.OTHER) {
            chosenChore(state, answer) ?: return state
        } else {
            null
        }
        val logged = log(state, question, answer.option, now, chosen).copy(question = null, note = null)
            .withSession { it.copy(unanswered = 0) }

        return when (question.kind) {
            Kind.HOW_LONG -> onHowLong(logged, answer.option, now)
            Kind.PICK_CHORE -> logged.withSession { it.copy(chore = chosen) }
            Kind.TIME_UP -> onTimeUp(logged, answer.option, now)
            Kind.BLOCKED_BY -> onBlockedBy(logged, answer.option, chosen, now)
            Kind.AFTER_BLOCKER -> onAfterBlocker(logged, answer.option, now)
            Kind.TINY_TASK -> onTinyTask(logged, question, answer.option, now)
            Kind.IN_PROGRESS -> onInProgress(logged, question, answer.option, now)
            else -> logged
        }
    }

    /**
     * You closed it. That isn't an answer: no chore counts as done or turned down, and nothing is
     * asked in its place. The next break is a while away, and the same chore waits for it.
     */
    private fun dismissed(state: BreakState, question: Question, now: Instant): BreakState {
        val closed = log(state, question, Opt.DISMISS, now).copy(question = null, note = null)
            .withSession { it.copy(unanswered = 0) }
        return when (question.kind) {
            Kind.HOW_LONG -> stop(closed)
            Kind.TIME_UP, Kind.BLOCKED_BY, Kind.AFTER_BLOCKER, Kind.IN_PROGRESS -> nextBreak(closed, now)
            else -> closed
        }
    }

    /** Moves everything that was due by [now]. Safe to call at any time, any number of times. */
    fun tick(state: BreakState, now: Instant): BreakState {
        var current = state
        while (true) {
            val next = step(current, now)
            if (next == current) return current
            current = next
        }
    }

    /** When [tick] next has something to do, or null. */
    fun nextTickAt(state: BreakState): Instant? = listOfNotNull(
        state.session?.headsUpAt,
        state.session?.ringAt,
        state.question?.expiresAt
    ).minOrNull()

    /** Today's tasks from the assistant join the phone's own chores, so a break can ask for either. */
    fun withTasks(state: BreakState, tasks: List<Task>): BreakState {
        val before = state.chores.associateBy { it.id }
        val listed = tasks.map { task ->
            val id = idOf(task)
            Chore(
                id = id,
                name = task.label,
                minutes = task.pick?.minutes ?: task.minutes,
                hiddenUntil = before[id]?.hiddenUntil,
                task = task
            )
        }
        return state.copy(chores = state.chores.filter { it.task == null } + listed.distinctBy { it.id })
    }

    // ---- Time passing ----

    private fun step(state: BreakState, now: Instant): BreakState {
        val question = state.question
        val session = state.session
        val expiresAt = question?.expiresAt
        if (question != null && expiresAt != null && expiresAt <= now) {
            return onIgnored(log(state, question, LoggedAnswer.IGNORED, expiresAt), question, expiresAt)
        }
        val ringAt = session?.ringAt
        if (ringAt != null && ringAt <= now) {
            // The phone was off or out of battery. A ring this late would only be confusing.
            if (Duration.between(ringAt, now) > LATEST_RING) return stop(state)
            return state.copy(
                session = session.copy(ringAt = null, headsUpAt = null),
                question = timeUp(session, now),
                note = null
            )
        }
        val headsUpAt = session?.headsUpAt
        if (headsUpAt != null && headsUpAt <= now) {
            return state.copy(
                session = session.copy(headsUpAt = null),
                note = "${settings.headsUpMinutes}$HEADS_UP"
            )
        }
        return state
    }

    private fun onIgnored(state: BreakState, question: Question, at: Instant): BreakState {
        val quiet = state.copy(question = null)
        return when (question.kind) {
            Kind.TIME_UP -> onUnansweredRing(quiet, at)
            Kind.BLOCKED_BY -> notToday(quiet, at)
            // Only "How long?" after a chore expires. No answer means you didn't go back to playing.
            Kind.HOW_LONG -> stop(quiet).copy(note = null)
            Kind.AFTER_BLOCKER -> ringLater(quiet, at, AFTER_BLOCKER_DEFAULT)
            // "Done" never tapped. If it was in the way of something, that one stays as the silent line.
            Kind.IN_PROGRESS -> {
                val waiting = quiet.session?.waiting
                stop(quiet).copy(note = waiting?.let { "When you're ready: ${it.name}" })
            }
            else -> quiet
        }
    }

    /** Nobody may be there, so it doesn't go on all night. The assistant stops after as many. */
    private fun onUnansweredRing(state: BreakState, at: Instant): BreakState {
        val rings = (state.session?.unanswered ?: 0) + 1
        if (rings < if (isQuiet(at)) RINGS_WHEN_QUIET else RINGS) {
            return snooze(state.withSession { it.copy(unanswered = rings) }, at)
        }
        val stopped = stop(state)
        return stopped.copy(note = listOfNotNull(NO_ANSWER, stopped.note).joinToString(" "))
    }

    // ---- Answers ----

    private fun onHowLong(state: BreakState, option: String, now: Instant): BreakState {
        if (option == Opt.STOPPED) return stop(state)
        val length = option.toIntOrNull()
        val ringAt = now + minutes(length ?: settings.checkInMinutes)
        val headsUp = length != null && length > settings.headsUpMinutes
        val chore = order.open(state, now).firstOrNull()
        val planned = state.withSession {
            it.copy(
                chore = chore,
                waiting = null,
                ringAt = ringAt,
                headsUpAt = if (headsUp) ringAt - minutes(settings.headsUpMinutes) else null,
                snoozesUsed = 0,
                askedWhatsBlocking = false
            )
        }
        return planned.copy(question = pickChore(planned, now))
    }

    private fun onTimeUp(state: BreakState, option: String, now: Instant): BreakState {
        val session = state.session ?: return state
        return when (option) {
            Opt.DOING -> state.copy(question = inProgress(state, session.chore, now))
            Opt.SNOOZE -> snooze(state, now)
            Opt.STOPPED -> stop(state)
            Opt.NOT_THIS ->
                if (session.askedWhatsBlocking) nextBreak(state, now)
                else state.withSession { it.copy(askedWhatsBlocking = true) }
                    .copy(question = blockedBy(state, session, now))
            else -> state
        }
    }

    private fun onBlockedBy(state: BreakState, option: String, named: Chore?, now: Instant): BreakState {
        val session = state.session ?: return state
        return when (option) {
            Opt.SHOWER -> doFirst(state, Chore(newId(), "Shower", listed = false), now)
            Opt.OTHER -> doFirst(state, requireNotNull(named), now)
            Opt.HUNGRY -> {
                val back = now + minutes(settings.hungryMinutes)
                state.withSession { it.copy(ringAt = back) }.copy(
                    note = "Go eat. " + (session.chore?.let { "${it.name} comes back at ${clock(back)}." }
                        ?: "I'll check in at ${clock(back)}.")
                )
            }
            Opt.TIRED -> {
                val tiny = order.open(state, now)
                    .firstOrNull { it.minutes != null && it.minutes <= settings.tinyTaskMinutes }
                val resting = state.copy(session = null)
                if (tiny == null) resting.copy(note = "Resting is fine. Nothing else rings this session.")
                else resting.copy(question = tinyTask(tiny, now))
            }
            Opt.NOT_TODAY -> notToday(state, now)
            else -> state
        }
    }

    private fun onAfterBlocker(state: BreakState, option: String, now: Instant): BreakState {
        val length = option.toIntOrNull()
        if (length != null) return ringLater(state, now, length)
        val chore = state.session?.chore
        return state.copy(question = inProgress(state, chore, now))
    }

    private fun onTinyTask(state: BreakState, question: Question, option: String, now: Instant): BreakState {
        val task = question.tasks.firstOrNull()
        if (option != Opt.DOING || task == null) return state
        val chore = state.chores.firstOrNull { it.id == task.gid }
        return state.copy(question = inProgress(state, chore, now))
    }

    private fun onInProgress(state: BreakState, question: Question, option: String, now: Instant): BreakState {
        val finished = question.tasks.firstOrNull()
        val updated = when (option) {
            // A task from your list goes when the assistant's next list says so.
            Opt.COMPLETED ->
                if (state.chores.any { it.id == finished?.gid && it.task != null }) state
                else hide(state, finished?.gid, now)
            Opt.RUNNING -> state.copy(selfRunning = state.selfRunning + listOfNotNull(finished?.name?.key()))
            else -> state
        }
        val session = updated.session ?: return updated
        val waiting = session.waiting
        if (waiting != null) {
            // Not done with what was in the way, so the first chore waits for the next break.
            if (option == Opt.STOP) return nextBreak(updated, now)
            val back = updated.withSession { it.copy(chore = waiting, waiting = null) }
            return back.copy(question = afterBlocker(session, waiting, now))
        }
        return updated.copy(question = howLong(session, now, Alert.NORMAL, afterChore = true))
    }

    // ---- What an answer leads to ----

    /** 15 minutes, then 5, then every 15 without using one up. */
    private fun snooze(state: BreakState, now: Instant): BreakState = state.withSession {
        val length = settings.snoozes.getOrNull(it.snoozesUsed)
        it.copy(
            ringAt = now + minutes(length ?: settings.ringAgainMinutes),
            snoozesUsed = if (length == null) it.snoozesUsed else it.snoozesUsed + 1
        )
    }

    /** Something has to come first. The chore that rang comes back after it. */
    private fun doFirst(state: BreakState, first: Chore, now: Instant): BreakState {
        val changed = state.withSession { it.copy(chore = first, waiting = it.chore) }
        return changed.copy(question = inProgress(changed, first, now))
    }

    private fun notToday(state: BreakState, now: Instant): BreakState {
        val dropped = hide(state, state.session?.chore?.id, now)
        return newBreak(dropped, now, settings.checkInMinutes, order.open(dropped, now).firstOrNull())
    }

    /** Keeps the chore, and leaves it alone until the next break. */
    private fun nextBreak(state: BreakState, now: Instant): BreakState {
        val chore = state.session?.let { it.waiting ?: it.chore }
        return newBreak(state, now, settings.checkInMinutes, chore)
    }

    private fun ringLater(state: BreakState, now: Instant, length: Int): BreakState =
        newBreak(state, now, length, state.session?.chore)

    private fun newBreak(state: BreakState, now: Instant, length: Int, chore: Chore?) = state.withSession {
        it.copy(
            chore = chore,
            waiting = null,
            ringAt = now + minutes(length),
            headsUpAt = null,
            snoozesUsed = 0,
            askedWhatsBlocking = false
        )
    }

    private fun hide(state: BreakState, choreId: String?, now: Instant): BreakState {
        val tomorrow = order.day(now).plusDays(1).toString()
        return state.copy(
            chores = state.chores.map { if (it.id == choreId) it.copy(hiddenUntil = tomorrow) else it }
        )
    }

    private fun chosenChore(state: BreakState, answer: Answer): Chore? {
        answer.taskGid?.let { id -> state.chores.firstOrNull { it.id == id }?.let { return it } }
        val name = answer.text?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return state.chores.firstOrNull { it.name.key() == name.key() }
            ?: Chore(newId(), name, listed = false)
    }

    private fun log(
        state: BreakState, question: Question, option: String, at: Instant, chosen: Chore? = null
    ): BreakState {
        val about = question.tasks.firstOrNull()?.name
            .takeIf { question.kind == Kind.IN_PROGRESS || question.kind == Kind.TINY_TASK }
            ?: state.session?.chore?.name
        val named = chosen?.name.takeIf { option == Opt.OTHER }
        return state.copy(log = (state.log + LoggedAnswer(at, question.kind, option, about, named)).takeLast(LOG_SIZE))
    }

    // ---- The questions ----

    private fun howLong(session: BreakSession, now: Instant, alert: String, afterChore: Boolean = false) = Question(
        id = newId(),
        kind = Kind.HOW_LONG,
        sessionId = session.id,
        alert = alert,
        text = if (afterChore) "Nice. Still playing? How long?" else "How long will you play?",
        options = listOfNotNull(
            Option(settings.shortPlayMinutes.toString(), length(settings.shortPlayMinutes)),
            Option(settings.longPlayMinutes.toString(), length(settings.longPlayMinutes)),
            Option(Opt.STOPPED, "I've stopped").takeIf { afterChore },
            Option(Opt.NO_PLAN, "No plan"),
            DISMISS
        ).distinctBy { it.id },
        createdAt = now,
        expiresAt = if (afterChore) now + minutes(settings.sameSessionMinutes) else null
    )

    private fun pickChore(state: BreakState, now: Instant): Question {
        val open = order.open(state, now)
        return Question(
            id = newId(),
            kind = Kind.PICK_CHORE,
            sessionId = state.session?.id,
            alert = Alert.SILENT,
            text = if (open.isEmpty()) "What should the break be for?" else "Which chore for the break?",
            options = listOf(Option(Opt.TASK, "Use what I typed"), DISMISS),
            tasks = open.take(SHORT_LIST).map(::asTask),
            allowText = true,
            createdAt = now
        )
    }

    private fun timeUp(session: BreakSession, now: Instant): Question {
        val snooze = settings.snoozes.getOrNull(session.snoozesUsed)
        return Question(
            id = newId(),
            kind = Kind.TIME_UP,
            sessionId = session.id,
            alert = Alert.RING,
            text = session.chore?.let { "Pause for this, then come back: ${it.name}" }
                ?: "Pause for one chore, then come back.",
            options = listOfNotNull(
                Option(Opt.DOING, "Doing it"),
                snooze?.let { Option(Opt.SNOOZE, "Snooze $it min") },
                Option(Opt.NOT_THIS, "Not this"),
                Option(Opt.STOPPED, "I've stopped playing"),
                DISMISS
            ),
            tasks = listOfNotNull(session.chore).map(::asTask),
            createdAt = now,
            expiresAt = now + minutes(settings.longestRingMinutes)
        )
    }

    private fun blockedBy(state: BreakState, session: BreakSession, now: Instant) = Question(
        id = newId(),
        kind = Kind.BLOCKED_BY,
        sessionId = session.id,
        text = "What's blocking you?",
        options = listOf(
            Option(Opt.SHOWER, "I want to shower"),
            Option(Opt.HUNGRY, "I'm hungry"),
            Option(Opt.TIRED, "I'm tired"),
            Option(Opt.OTHER, "Another chore first"),
            Option(Opt.NOT_TODAY, "Not today"),
            DISMISS
        ),
        tasks = order.open(state, now).filter { it.id != session.chore?.id }.take(SHORT_LIST).map(::asTask),
        allowText = true,
        createdAt = now,
        expiresAt = now + BLOCKED_BY_WAITS
    )

    private fun afterBlocker(session: BreakSession, chore: Chore, now: Instant) = Question(
        id = newId(),
        kind = Kind.AFTER_BLOCKER,
        sessionId = session.id,
        text = "${chore.name}: now, or in 1 or 2 hours?",
        options = listOf(Option(Opt.NOW, "Now"), Option("60", "In 1 hour"), Option("120", "In 2 hours"), DISMISS),
        tasks = listOf(asTask(chore)),
        createdAt = now,
        expiresAt = now + minutes(settings.sameSessionMinutes)
    )

    private fun tinyTask(chore: Chore, now: Instant) = Question(
        id = newId(),
        kind = Kind.TINY_TASK,
        alert = Alert.SILENT,
        text = "Resting is fine. If you'd still like to do something small: ${chore.name}",
        options = listOf(Option(Opt.DOING, "Doing it"), DISMISS),
        tasks = listOf(asTask(chore)),
        createdAt = now,
        expiresAt = now + minutes(settings.sameSessionMinutes)
    )

    private fun inProgress(state: BreakState, chore: Chore?, now: Instant): Question {
        val waiting = state.session?.waiting
        val name = chore?.name ?: "one chore"
        return Question(
            id = newId(),
            kind = Kind.IN_PROGRESS,
            sessionId = state.session?.id,
            alert = Alert.SILENT,
            text = if (waiting == null) "Paused for: $name" else "$name first. Then: ${waiting.name}",
            options = if (chore?.listed == true) {
                listOf(
                    Option(Opt.COMPLETED, "Completed"),
                    Option(Opt.STOP, "Stop for now"),
                    Option(Opt.RUNNING, "It's running"),
                    DISMISS
                )
            } else {
                listOf(Option(Opt.DONE, "Done"), Option(Opt.STOP, "Stop for now"), DISMISS)
            },
            tasks = listOfNotNull(chore).map(::asTask),
            createdAt = now,
            expiresAt = now + minutes(settings.forgottenChoreMinutes)
        )
    }

    private fun asTask(chore: Chore) = Task(gid = chore.id, name = chore.name, minutes = chore.minutes)

    private fun clock(at: Instant): String =
        DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT).format(at.atZone(zone))

    private fun BreakState.withSession(change: (BreakSession) -> BreakSession) =
        copy(session = session?.let(change))

    companion object {
        private const val SHORT_LIST = 5
        private const val LOG_SIZE = 500
        private const val AFTER_BLOCKER_DEFAULT = 60
        private val BLOCKED_BY_WAITS: Duration = Duration.ofMinutes(1)

        /** A ring later than this means the phone was off, so it's dropped. */
        private val LATEST_RING: Duration = Duration.ofMinutes(5)

        /** Rings in a row with no answer before it stops. */
        private const val RINGS = 3
        private const val RINGS_WHEN_QUIET = 1
        private const val NO_ANSWER = "Nobody answered, so it stopped ringing."

        private const val HEADS_UP = " minutes left, find a place to save."

        private const val TASK = "task"

        /** The way out of every question. */
        val DISMISS = Option(Opt.DISMISS, "Dismiss")

        /** The id of the chore that stands for this task from the assistant's list. */
        fun idOf(task: Task) = listOfNotNull(TASK, task.gid, task.pick?.subtask, task.pick?.blockMinutes).joinToString(":")

        /** Whether a chore with this id stands for a task from the assistant's list. */
        fun isTask(choreId: String) = choreId.startsWith("$TASK:")

        /** The one note that never names a chore. */
        fun isHeadsUp(note: String) = note.endsWith(HEADS_UP)

        fun minutes(count: Int): Duration = Duration.ofMinutes(count.toLong())

        /** "1 hour", "2 hours", "45 min". */
        fun length(minutes: Int): String = when {
            minutes == 60 -> "1 hour"
            minutes % 60 == 0 -> "${minutes / 60} hours"
            else -> "$minutes min"
        }
    }
}
