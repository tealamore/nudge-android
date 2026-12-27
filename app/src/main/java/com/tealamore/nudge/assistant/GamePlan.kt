package com.tealamore.nudge.assistant

import com.tealamore.nudge.breaks.BreakRules
import com.tealamore.nudge.breaks.BreakSettings
import com.tealamore.nudge.contract.Alert
import com.tealamore.nudge.contract.Answer
import com.tealamore.nudge.contract.Kind
import com.tealamore.nudge.contract.Opt
import com.tealamore.nudge.contract.Option
import com.tealamore.nudge.contract.Question
import com.tealamore.nudge.contract.Session
import com.tealamore.nudge.contract.SessionChore
import com.tealamore.nudge.contract.SessionState
import com.tealamore.nudge.contract.Time
import com.tealamore.nudge.contract.label
import kotlinx.serialization.Serializable
import java.time.Duration
import java.time.Instant
import java.util.UUID

/** What the phone did by itself for the break that the assistant planned. */
@Serializable
data class PlanState(
    /** The ring that was shown or answered, so it doesn't ring again. */
    val rung: String? = null,
    /** The ring that the phone made by itself. It ends by itself too. */
    val ringing: String? = null,
    /** When the assistant's own ring was due, for one that rang here before it was due by the PC's clock. */
    val early: Time? = null,
    /** The heads-up that was shown. */
    val headsUpAt: Time? = null,
    val note: PlanNote? = null
)

/** A silent line with nothing to answer. */
@Serializable
enum class PlanNote { HEADS_UP, GAME_CLOSED, NO_ANSWER }

/** When the phone rings for the assistant's plan, or null. */
val AssistantState.nextRing: Instant?
    get() = session?.takeIf { it.state == SessionState.PLAYING && (it.ringQuestionId == null || it.ringQuestionId != plan.rung) }
        ?.ringAt

/**
 * Whether the assistant runs the breaks right now, so that the phone's own timer stays out of it.
 * With the PC off and nothing left to ring, the phone's timer works again.
 */
val AssistantState.runsBreaks: Boolean
    get() = session != null && (link == Link.OK || nextRing != null || plan.ringing != null)

/**
 * The break that the assistant planned for a game. The phone keeps an alarm of its own for it, so
 * it rings on time with the PC asleep or no signal, and until they're back the phone goes on by
 * itself: a snooze and another ring, but no more once nobody answers. As soon as the assistant can be
 * reached, what it says counts.
 *
 * Like [BreakRules], it holds no clock and no state.
 */
class GamePlan(
    private val settings: BreakSettings = BreakSettings(),
    private val newId: () -> String = { UUID.randomUUID().toString() }
) {
    /**
     * The phone's own ring, if the assistant still means the same one. Its clock may be a little
     * behind the phone's, so that its own list doesn't have it yet.
     */
    fun stillRings(state: AssistantState, session: Session?): String? =
        state.plan.ringing?.takeIf { it == session?.ringQuestionId && session.state == SessionState.PLAYING }

    /** The assistant's ring that the phone was first with, until the assistant has it on its list too. */
    fun isEarly(state: AssistantState, session: Session?): String? = session?.ringQuestionId
        ?.takeIf { session.state == SessionState.PLAYING && session.ringAt != null && session.ringAt == state.plan.early }

    /** The assistant's word replaces what the phone made of it. [state] has its questions already. */
    fun told(state: AssistantState, session: Session?): AssistantState {
        val ring = session?.ringQuestionId?.takeIf { state.question(it) != null }
        val closed = session?.state == SessionState.CLOSED
        val note = when {
            closed && state.session != null && state.session.state != SessionState.CLOSED -> PlanNote.GAME_CLOSED
            closed -> state.plan.note
            ring == null && session?.ringAt != null && session.ringAt == state.session?.ringAt -> state.plan.note
            else -> state.plan.note.takeIf { it == PlanNote.NO_ANSWER && session == null }
        }
        return state.copy(
            session = session,
            plan = state.plan.copy(
                rung = ring ?: state.plan.rung,
                ringing = stillRings(state, session),
                early = state.plan.early.takeIf { isEarly(state, session) != null },
                note = note
            )
        )
    }

    /**
     * A push said that the game was closed, or that you're back, and then the PC couldn't be asked.
     * That's what happens when you close a game and shut down. While it's closed, nothing rings.
     */
    fun heard(state: AssistantState, closed: Boolean): AssistantState {
        val now = state.session?.state
        return when {
            closed && now == SessionState.PLAYING -> state.copy(
                questions = state.questions.filterNot { it.id == state.plan.ringing },
                plan = state.plan.copy(ringing = null, note = PlanNote.GAME_CLOSED)
            ).withSession { it.copy(state = SessionState.CLOSED) }
            !closed && now == SessionState.CLOSED ->
                state.copy(plan = state.plan.copy(note = null)).withSession { it.copy(state = SessionState.PLAYING) }
            else -> state
        }
    }

    /** What an answer changes right away. With no signal, that's the plan until the assistant has it. */
    fun answered(state: AssistantState, question: Question, answer: Answer): AssistantState {
        val session = state.session
        val at = answer.answeredAt
        return when (question.kind) {
            Kind.HOW_LONG -> {
                val length = answer.option.toIntOrNull()
                if (session == null || (length == null && answer.option !in listOf(Opt.NO_PLAN, Opt.DISMISS))) return state
                val ringAt = at + BreakRules.minutes(length ?: settings.checkInMinutes)
                val headsUp = length != null && length > settings.headsUpMinutes
                state.withRing(ringAt, null, snoozesLeft = settings.snoozes.size)
                    .withSession { it.copy(headsUpAt = if (headsUp) ringAt - BreakRules.minutes(settings.headsUpMinutes) else null) }
            }
            Kind.PICK_CHORE -> {
                val task = question.tasks.firstOrNull { it.gid == answer.taskGid && it.pick?.subtask == answer.subtask }
                val name = task?.label ?: answer.text?.trim()
                if (name.isNullOrEmpty()) state else state.withSession { it.copy(chore = SessionChore(task?.gid, name)) }
            }
            Kind.TIME_UP -> {
                val quiet = state.copy(plan = PlanState(rung = question.id, headsUpAt = state.plan.headsUpAt))
                when (answer.option) {
                    Opt.DOING -> quiet.withSession { it.copy(state = SessionState.PAUSED, ringAt = null, headsUpAt = null) }
                    Opt.SNOOZE -> snooze(quiet, question.id, at)
                    Opt.STOPPED -> quiet.copy(session = null)
                    else -> quiet.withSession { it.copy(ringAt = null, headsUpAt = null) }
                }
            }
            else -> state
        }
    }

    /** You started a task by yourself, so the break that was planned is now. */
    fun started(state: AssistantState): AssistantState {
        if (state.session?.state != SessionState.PLAYING) return state
        return state.copy(plan = PlanState(rung = state.session.ringQuestionId, headsUpAt = state.plan.headsUpAt))
            .withSession { it.copy(state = SessionState.PAUSED, ringAt = null, headsUpAt = null) }
    }

    /** Moves everything that was due by [now], except the ring: that asks the assistant first. */
    fun tick(state: AssistantState, now: Instant): AssistantState {
        var current = state
        val ring = current.question(current.plan.ringing)
        val expiresAt = ring?.expiresAt
        if (ring != null && expiresAt != null && expiresAt <= now) current = onUnanswered(current, ring)
        val headsUpAt = current.headsUpAt
        if (headsUpAt != null && headsUpAt <= now) {
            val inTime = current.nextRing.let { it != null && it > now }
            current = current.copy(
                plan = current.plan.copy(headsUpAt = headsUpAt, note = if (inTime) PlanNote.HEADS_UP else current.plan.note)
            )
        }
        return current
    }

    /** When [tick] next has something to do, or null. */
    fun nextTickAt(state: AssistantState): Instant? =
        listOfNotNull(state.headsUpAt, state.question(state.plan.ringing)?.expiresAt).minOrNull()

    /**
     * Rings, because the assistant didn't say in time whether you're still playing. A notification
     * has room for three buttons, so "I've stopped" takes the place of "Not this", which would only
     * lead to a question that the assistant asks.
     */
    fun ring(state: AssistantState, now: Instant): AssistantState {
        val at = state.nextRing ?: return state
        if (at > now) return state
        val session = requireNotNull(state.session)
        val id = session.ringQuestionId ?: newId()
        val quiet = state.copy(plan = state.plan.copy(rung = id, note = null)).withSession { it.copy(ringAt = null, headsUpAt = null) }
        // The phone was off or out of battery. A ring this late would only be confusing.
        if (Duration.between(at, now) > LATEST_RING) return quiet
        val ring = Question(
            id = id,
            kind = Kind.TIME_UP,
            sessionId = session.id,
            alert = Alert.RING,
            text = session.chore?.let { "Pause for ${it.name}, then come back." } ?: "Pause and take a break, then come back.",
            options = listOfNotNull(
                Option(Opt.DOING, "Doing it"),
                Option(Opt.SNOOZE, "Snooze").takeIf { session.snoozesLeft > 0 },
                Option(Opt.STOPPED, "I've stopped"),
                BreakRules.DISMISS
            ),
            createdAt = now,
            expiresAt = now + BreakRules.minutes(settings.longestRingMinutes)
        )
        return quiet.copy(questions = listOf(ring) + quiet.questions, plan = quiet.plan.copy(ringing = id))
    }

    /** The assistant was asked, and the ring that's due isn't one to show. */
    fun leaveOut(state: AssistantState, now: Instant): AssistantState {
        val at = state.nextRing
        if (at == null || at > now) return state
        return state.copy(plan = state.plan.copy(rung = state.session?.ringQuestionId))
            .withSession { it.copy(ringAt = null, headsUpAt = null) }
    }

    /** With the PC off you've most likely stopped playing, so one ring that nobody answers is enough. */
    private fun onUnanswered(state: AssistantState, ring: Question) = state.copy(
        questions = state.questions - ring,
        session = null,
        plan = state.plan.copy(ringing = null, note = PlanNote.NO_ANSWER)
    )

    /** 15 minutes, then 5, then every 15. The question stays the same, so a later answer to it still counts. */
    private fun snooze(state: AssistantState, questionId: String, at: Instant): AssistantState {
        val left = state.session?.snoozesLeft ?: return state
        val length = settings.snoozes.getOrNull(settings.snoozes.size - left) ?: settings.ringAgainMinutes
        return state.withRing(at + BreakRules.minutes(length), questionId, (left - 1).coerceAtLeast(0))
            .withSession { it.copy(headsUpAt = null) }
    }

    private fun AssistantState.withRing(at: Instant, questionId: String?, snoozesLeft: Int) =
        withSession { it.copy(state = SessionState.PLAYING, ringAt = at, ringQuestionId = questionId, snoozesLeft = snoozesLeft) }
            .let { it.copy(plan = it.plan.copy(rung = null)) }

    private fun AssistantState.withSession(change: (Session) -> Session) = copy(session = session?.let(change))

    /** The heads-up that's still to come, or null. */
    private val AssistantState.headsUpAt: Instant?
        get() = session?.headsUpAt.takeIf { nextRing != null && it != plan.headsUpAt }

    private companion object {
        /** A ring later than this means the phone was off, so it's dropped. */
        val LATEST_RING: Duration = Duration.ofMinutes(5)
    }
}
