package com.tealamore.nudge.assistant

import com.tealamore.nudge.breaks.BreakRules
import com.tealamore.nudge.contract.Activity
import com.tealamore.nudge.contract.Alert
import com.tealamore.nudge.contract.Answer
import com.tealamore.nudge.contract.Completion
import com.tealamore.nudge.contract.Current
import com.tealamore.nudge.contract.Device
import com.tealamore.nudge.contract.Kind
import com.tealamore.nudge.contract.NewStart
import com.tealamore.nudge.contract.NewTask
import com.tealamore.nudge.contract.Opt
import com.tealamore.nudge.contract.Option
import com.tealamore.nudge.contract.Question
import com.tealamore.nudge.contract.QuietHours
import com.tealamore.nudge.contract.Riding
import com.tealamore.nudge.contract.Session
import com.tealamore.nudge.contract.SessionState
import com.tealamore.nudge.contract.Task
import com.tealamore.nudge.contract.TaskList
import com.tealamore.nudge.contract.Time
import com.tealamore.nudge.contract.Whereabouts
import com.tealamore.nudge.contract.isSame
import com.tealamore.nudge.contract.label
import com.tealamore.nudge.data.JsonFile
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import java.security.MessageDigest
import java.time.Duration
import java.time.Instant
import java.time.ZoneId

enum class Link {
    NOT_SET_UP, UNKNOWN, OK, UNREACHABLE, KEY_REFUSED,
    /** The key works, but for another program, like the watcher. */
    KEY_OF_ANOTHER,
    /** The assistant doesn't have the name in this address on its list yet. */
    ADDRESS_REFUSED
}

/** What the app last heard from the assistant, and what it still has to tell it. */
@Serializable
data class AssistantState(
    val link: Link = Link.UNKNOWN,
    /** The game that the assistant sees you play, and the break it planned. */
    val session: Session? = null,
    val plan: PlanState = PlanState(),
    /** Everything waiting for an answer: the loudest first, then the newest. */
    val questions: List<Question> = emptyList(),
    /** The question that follows from the last answer, like "What's blocking you?" after "Not this". */
    val next: String? = null,
    val activity: Activity = Activity(),
    /** Null until the first list arrives. */
    val list: TaskList? = null,
    /** Oldest first. Sent in this order, so the assistant sees things happen as they did. */
    val unsent: List<Unsent> = emptyList(),
    /** The last thing completed, while it can still be undone. */
    val undo: Undo? = null,
    /** An undo came too late for this one, so Asana has it as completed. */
    val tooLate: String? = null,
    /** The assistant didn't take this completion, so the task is still open. */
    val notCompleted: String? = null,
    /** That was because the assistant doesn't know it by this name any more. */
    val notFound: Boolean = false,
    /** The assistant couldn't start this one, because it's off its list by now, say. */
    val notStarted: String? = null,
    /** What the assistant last heard about whether you're home. */
    val toldHome: HomeNews? = null,
    val toldRide: Riding? = null,
    /** The assistant couldn't add this to Asana, so it's a chore on this phone. */
    val notAdded: String? = null,
    /** The ones like that which its list still names, so that one you removed doesn't come back. */
    val kept: Set<String> = emptySet(),
    /** The assistant couldn't use the last answer. Trying it again as it is wouldn't help. */
    val notTaken: Boolean = false,
    /** An answer is on its way, so the next question may be about to arrive. */
    val sending: Boolean = false,
    /** Fingerprint of the push address the assistant has, to send a new one only when it changes. */
    val registered: String? = null,
    val registeredAt: Time? = null,
    /** Quiet hours and rest as the assistant last told them, for a ring while it can't be reached. */
    val quietHours: QuietHours? = null,
    val restUntil: Time? = null,
    /** When it last answered. */
    val reachedAt: Time? = null
) {
    /** What you added that Asana doesn't have yet, whether it's still here or with the assistant. */
    val adding: List<NewTask>
        get() = (list?.adding.orEmpty() + unsent.filterIsInstance<SavedTask>().map { it.task }).distinctBy { it.id }

    fun question(id: String?): Question? = questions.firstOrNull { it.id == id }

    /** The question that waits until you're done with this task, if you're doing it. */
    fun doing(task: Task): Question? =
        questions.firstOrNull { it.kind == Kind.IN_PROGRESS && it.tasks.firstOrNull()?.isSame(task) == true }

    fun isQuiet(at: Instant, zone: ZoneId = ZoneId.systemDefault()) =
        (restUntil != null && at < restUntil) || quietHours?.holds(at.atZone(zone).toLocalTime()) == true
}

/** Something you did that the assistant hasn't confirmed yet. [id] is the same on every try. */
@Serializable
sealed interface Unsent {
    val id: String
}

@Serializable
@SerialName("answer")
data class SavedAnswer(
    val questionId: String,
    val answer: Answer,
    /** What "Completed" completes, in case the question is gone by the time this arrives. */
    val completes: SavedCompletion? = null
) : Unsent {
    override val id get() = answer.answerId
}

@Serializable
@SerialName("completion")
data class SavedCompletion(val completion: Completion, val name: String = "") : Unsent {
    override val id get() = completion.id
}

@Serializable
@SerialName("undo")
data class SavedUndo(val completionId: String, val name: String) : Unsent {
    override val id get() = "undo-$completionId"
}

@Serializable
@SerialName("task")
data class SavedTask(val task: NewTask) : Unsent {
    override val id get() = task.id
}

@Serializable
@SerialName("start")
data class SavedStart(val start: NewStart, val name: String) : Unsent {
    override val id get() = start.id
}

/** Whether you're home, and when the phone last made sure of it. */
@Serializable
data class HomeNews(val whereabouts: Whereabouts, val checkedAt: Time)

/** [until] is null while the completion hasn't reached the assistant, because then there's no hurry. */
@Serializable
data class Undo(val completionId: String, val name: String, val until: Time? = null)

/**
 * Questions, tasks and pushes from the assistant, and answers and completions back to it.
 * Whatever you tap is saved before it's sent, so it survives no signal, a sleeping PC and a
 * restart, and goes once the assistant is back. Only the assistant ever talks to Asana.
 */
class Assistant(
    private val saved: JsonFile<AssistantState>,
    private val now: () -> Instant = Instant::now,
    /** The phone's push address, or null when there is none. */
    private val device: () -> Device? = { null },
    private val gamePlan: () -> GamePlan = { GamePlan() },
    /** Null until you've said where home is. */
    private val home: () -> HomeNews? = { null },
    /** Null until your first ride. */
    private val ride: () -> Riding? = { null },
    private val onChange: (before: AssistantState, after: AssistantState) -> Unit = { _, _ -> },
    /** Keeps something you added on the phone, because it can't go to Asana. The same one can come twice. */
    private val keepHere: (NewTask) -> Unit = {},
    /** Null until an address and a key are set. */
    private val client: () -> AssistantClient?
) {
    private val _state = MutableStateFlow(saved.read().copy(sending = false))
    val state: StateFlow<AssistantState> = _state.asStateFlow()

    /** Only one sync at a time, or two could send the same answers out of order. */
    private val syncing = Any()

    /** Questions that came with [add] since a sync began to ask. Its list may be older than they are. */
    private var added = emptySet<String>()

    /** Saves the answer and takes the question off the screen. Call [sync] to send it. */
    fun answer(questionId: String, answer: Answer) = update { state ->
        val question = state.question(questionId)
        // A second tap, or a tap on a question that has since changed.
        // The phone's own ring offers "I've stopped", and the assistant's version of it may be here by now.
        val stopped = question?.kind == Kind.TIME_UP && answer.option == Opt.STOPPED
        if (question == null || (!stopped && question.options.none { it.id == answer.option })) return@update state
        val task = question.tasks.firstOrNull().takeIf { answer.option == Opt.COMPLETED }
        val waiting = state.unsent.filterNot { it is SavedAnswer && it.questionId == questionId }
        gamePlan().answered(state, question, answer).copy(
            questions = state.questions - question,
            list = if (task == null) state.list else state.list?.without(task),
            next = null,
            // Snoozed with no signal and rung again, the same question gets a second answer. Only that one still counts.
            unsent = waiting + SavedAnswer(questionId, answer, task?.let { completion(answer.answerId, it, answer.answeredAt) }),
            // The contract: this answer's id is also the completion's id.
            undo = if (answer.option == Opt.COMPLETED) Undo(answer.answerId, question.tasks.firstOrNull()?.label ?: question.text) else state.undo,
            tooLate = null,
            notCompleted = null,
            notStarted = null,
            notAdded = null,
            notTaken = false,
            sending = true
        )
    }

    /** Completes what was picked: the task, one subtask or one block. Call [sync] to send it. */
    fun complete(id: String, task: Task) = update { state ->
        val completion = completion(id, task, now())
        if (state.unsent.any { it is SavedCompletion && it.isSame(completion) && !state.isUndone(it) }) {
            // A second tap on the same one, before the list without it was on screen.
            return@update state
        }
        state.copy(
            unsent = state.unsent + completion,
            list = state.list?.without(task),
            undo = Undo(id, task.label),
            tooLate = null,
            notCompleted = null,
            notStarted = null,
            notAdded = null,
            notTaken = false
        )
    }

    private fun TaskList.without(done: Task) =
        copy(tasks = tasks.filterNot { it.isSame(done) }, others = others.filterNot { it.isSame(done) })

    /**
     * You start a task without being asked. From then on it's the same as "Doing it": what the
     * assistant was asking makes way, and so does another task you were doing. With the PC off the
     * phone keeps the question itself. Call [sync] to send it.
     */
    fun start(id: String, task: Task) = update { state ->
        if (state.doing(task) != null) return@update state   // a second tap
        val started = gamePlan().started(state)
        val pausedIn = started.session?.takeIf { it.state == SessionState.PAUSED }?.id
        val doing = Question(
            id = id,
            kind = Kind.IN_PROGRESS,
            sessionId = pausedIn,
            alert = Alert.SILENT,
            text = if (pausedIn == null) "Doing: ${task.label}" else "Paused for ${task.label}",
            options = listOf(Option(Opt.COMPLETED, "Done"), Option(Opt.STOP, "Stop for now"), Option(Opt.RUNNING, "It's running"), BreakRules.DISMISS),
            tasks = listOf(task),
            createdAt = now()
        )
        started.copy(
            questions = state.questions.filterNot { it.kind in MAKES_WAY } + doing,
            next = null,
            unsent = state.unsent + SavedStart(NewStart(id, task.gid, task.pick?.subtask, task.pick?.blockMinutes, now()), task.label),
            notStarted = null
        )
    }

    /** Whether the assistant should hear again whether you're home. */
    val homeIsNews: Boolean
        get() {
            val news = home() ?: return false
            val told = state.value.toldHome ?: return true
            return news.whereabouts != told.whereabouts || Duration.between(told.checkedAt, news.checkedAt) >= TELL_HOME_AGAIN
        }

    private fun tellHome(client: AssistantClient) {
        val news = home()
        if (news == null || !homeIsNews) return
        client.home(news.whereabouts)
        update { it.copy(toldHome = news) }
    }

    /** Whether the assistant should hear that you got into a car, or out of it. */
    val rideIsNews: Boolean get() = ride().let { it != null && it != state.value.toldRide }

    private fun tellRide(client: AssistantClient) {
        val news = ride()
        if (news == null || !rideIsNews) return
        client.ride(news)
        update { it.copy(toldRide = news) }
    }

    /** Something new for Asana. Call [sync] to send it. */
    fun add(task: NewTask) = update { it.copy(unsent = it.unsent + SavedTask(task), notAdded = null) }

    /** Asana won't have this one. */
    private fun keep(task: NewTask) {
        keepHere(task)
        update { it.copy(notAdded = listOfNotNull(it.notAdded, task.name).joinToString(", "), kept = it.kept + task.id) }
    }

    /** You removed something from the phone, so there's no need to say that it's kept there. */
    fun removed() = update { it.copy(notAdded = null) }

    private fun SavedCompletion.isSame(other: SavedCompletion) =
        completion.copy(id = "", completedAt = other.completion.completedAt) == other.completion.copy(id = "")

    private fun AssistantState.isUndone(saved: SavedCompletion) =
        unsent.any { it is SavedUndo && it.completionId == saved.id }

    private fun completion(id: String, task: Task, at: Instant) =
        SavedCompletion(Completion(id, task.gid, task.pick?.subtask, task.pick?.blockMinutes, at), task.label)

    /** Says that a completion couldn't be recorded, so nobody relies on it. */
    fun couldNotComplete(id: String, name: String, notFound: Boolean = false) = update { state ->
        state.copy(notCompleted = name, notFound = notFound, undo = state.undo?.takeIf { it.completionId != id })
    }

    /**
     * Takes back the last completion. It's sent as an undo even when the completion hasn't gone
     * yet, because a try whose reply got lost may have reached the assistant after all.
     */
    fun undo() = update { state ->
        val undo = state.undo ?: return@update state
        state.copy(unsent = state.unsent + SavedUndo(undo.completionId, undo.name), undo = null)
    }

    /** A question that came as a reply, like after "I'm free", before the next [sync] has it. */
    fun add(question: Question) = update { state ->
        added = added + question.id
        if (state.question(question.id) != null) state else state.copy(questions = listOf(question) + state.questions)
    }

    /** What a push said about the game, for when the assistant can't be asked. */
    fun heard(closed: Boolean) = update { gamePlan().heard(it, closed) }

    /** Moves the assistant's plan along with the time, except for the ring. */
    fun tick() {
        // Most of the time there's nothing, and nothing to save.
        if (gamePlan().nextTickAt(state.value).isDue()) update { gamePlan().tick(it, now()) }
    }

    /** Whether it's time to ring. First [checkRing], then [ring] if that takes too long. */
    val ringIsDue get() = state.value.nextRing.isDue()

    /** Asks whether you're still playing, and rings unless the assistant says otherwise. Blocks. */
    fun checkRing() {
        sync()
        if (!ringIsDue) return
        val id = state.value.session?.ringQuestionId
        val dueAt = state.value.nextRing
        if (state.value.link != Link.OK || id == null) return ring()
        // The PC's clock may be a little behind, so the question isn't on its list yet.
        val question = try {
            client()?.question(id)
        } catch (e: Rejected) {
            null
        } catch (e: Unreachable) {
            return ring()
        } catch (e: KeyRefused) {
            return ring()
        }
        val rings = question?.status == OPEN
        if (question != null && rings) add(question)
        update { state ->
            gamePlan().leaveOut(state, now()).let { if (rings) it.copy(plan = it.plan.copy(early = dueAt)) else it }
        }
    }

    /** Rings without the assistant. Does nothing if it has rung already. */
    fun ring() = update { gamePlan().ring(it, now()) }

    private fun Instant?.isDue() = this != null && this <= now()

    /** Clears an undo whose time is up. Returns when to check again, or null. */
    fun expireUndo(): Instant? {
        update { state ->
            val until = state.undo?.until
            if (until != null && until <= now()) state.copy(undo = null) else state
        }
        return state.value.undo?.until
    }

    /**
     * Sends what's saved, then asks what's current. Blocks. Returns whether to try again later.
     * [opened] is for when you open the app: then it also sends the push address again.
     */
    fun sync(opened: Boolean = false): Boolean = synchronized(syncing) {
        val client = client()
        if (client == null) {
            update { it.copy(link = Link.NOT_SET_UP, sending = false) }
            return false
        }
        try {
            sendAll(client)
            optional { tellHome(client) }
            optional { tellRide(client) }
            synchronized(this) { added = emptySet() }
            val current = client.current()
            show(current, openQuestions(client) ?: listOfNotNull(current.question))
            optional { show(client.tasks()) }
            optional { client.activity().let { now -> update { it.copy(activity = now) } } }
            optional {
                val house = client.status()
                update { it.copy(quietHours = house.quietHours, restUntil = house.restUntil) }
            }
            optional { register(client, if (opened) REGISTER_WHEN_OPENED else REGISTER_AGAIN) }
            false
        } catch (e: Unreachable) {
            update { it.copy(link = Link.UNREACHABLE, sending = false) }
            true
        } catch (e: KeyRefused) {
            // What's saved stays. It goes once the key in Settings is right.
            update { it.copy(link = e.why, sending = false) }
            false
        } catch (e: Rejected) {
            update { it.copy(link = Link.OK, sending = false) }
            false
        }
    }

    /**
     * The address or key changed. What you did stays, because moving the assistant to a server
     * takes its questions along. What it last said may be old, so that goes.
     */
    fun forget() = update { AssistantState(unsent = it.unsent, kept = it.kept) }

    /** There's no assistant any more, so what still had to go to Asana stays on the phone. */
    fun disconnect() {
        val waiting = state.value.unsent.filterIsInstance<SavedTask>()
        waiting.forEach { keepHere(it.task) }
        update { it.copy(unsent = it.unsent - waiting) }
        forget()
    }

    /** Null from an older assistant, which only knows the one question that's current. */
    private fun openQuestions(client: AssistantClient): List<Question>? = try {
        client.openQuestions()
    } catch (e: Rejected) {
        null
    } catch (e: Unreadable) {
        null
    }

    /** An older assistant may not have this call yet, or a newer one another reply. The rest should still work. */
    private fun optional(call: () -> Unit) {
        try {
            call()
        } catch (e: Rejected) {
            // Nothing to show. The next sync asks again.
        } catch (e: Unreadable) {
            // The same, from a newer assistant than this version knows.
        }
    }

    private fun sendAll(client: AssistantClient) {
        while (true) {
            val next = _state.value.unsent.firstOrNull() ?: return
            try {
                when (next) {
                    is SavedAnswer -> {
                        val reply = client.answer(next.questionId, next.answer)
                        if (reply.status == IGNORED && completeAnyway(next)) continue
                        // One that was already waiting doesn't follow from this answer.
                        update { it.copy(next = reply.question?.id?.takeIf { id -> it.question(id) == null }) }
                        val name = next.completes?.name ?: _state.value.undo?.takeIf { it.completionId == next.id }?.name
                        if (reply.status == ACCEPTED) startUndoTime(next.id, now() + UNDO_TIME)
                        else if (name != null) couldNotComplete(next.id, name)
                    }
                    is SavedCompletion -> {
                        val reply = client.complete(next.completion)
                        if (reply.status in COMPLETED) startUndoTime(next.id, reply.undoUntil)
                        else couldNotComplete(next.id, next.name, notFound = reply.status == NOT_FOUND)
                    }
                    is SavedStart -> client.start(next.start)
                    is SavedUndo -> client.undo(next.completionId)
                    is SavedTask -> {
                        client.add(next.task)
                        // It stays in sight until the assistant's next list has it.
                        update { it.copy(list = it.list?.let { list -> list.copy(adding = list.adding + next.task) }) }
                    }
                }
            } catch (e: Rejected) {
                if (next is SavedAnswer && completeAnyway(next)) continue
                // It will never be taken, and it must not block the ones after it.
                if (next is SavedCompletion) couldNotComplete(next.id, next.name)
                // A question that the assistant no longer knows is over, so there's nothing to answer again.
                if (next is SavedAnswer && e.status != 404) update { it.copy(notTaken = true) }
                if (next is SavedUndo && e.code == AssistantClient.TOO_LATE) update { it.copy(tooLate = next.name) }
                if (next is SavedTask) keep(next.task)
                // Unless you're done with it already: what you did still counts.
                if (next is SavedStart) update { state ->
                    val open = state.question(next.id)
                    state.copy(questions = state.questions - listOfNotNull(open).toSet(), notStarted = open?.let { next.name })
                }
                if (next !is SavedUndo) startUndoTime(next.id, null)
            }
            update { state -> state.copy(unsent = state.unsent.filterNot { it.id == next.id }) }
        }
    }

    /**
     * "Completed" on a question that's gone by now, like a deadline that came back an hour later.
     * The answer counts for nothing then, but the task was still done, so it's sent as a completion
     * with the same id. Returns whether the answer was one of those.
     */
    private fun completeAnyway(answer: SavedAnswer): Boolean {
        val completion = answer.completes ?: return false
        update { state -> state.copy(unsent = state.unsent.map { if (it == answer) completion else it }) }
        return true
    }

    /** The assistant has the completion now. With no time given it can't be undone. */
    private fun startUndoTime(completionId: String, until: Instant?) = update { state ->
        when {
            state.undo?.completionId != completionId -> state
            until == null -> state.copy(undo = null)
            else -> state.copy(undo = state.undo.copy(until = until))
        }
    }

    private fun show(current: Current, open: List<Question>) = update { state ->
        // Answered while this was on its way, so what it says is already old.
        val answered = state.unsent.filterIsInstance<SavedAnswer>().map { it.questionId }
        val starting = state.unsent.filterIsInstance<SavedStart>().map { it.id }
        val early = gamePlan().isEarly(state, current.session)
        val kept = added + starting + listOfNotNull(gamePlan().stillRings(state, current.session), early)
        val questions = (open + state.questions.filter { it.id in kept }).distinctBy { it.id }
        val shown = state.copy(
            link = Link.OK,
            reachedAt = now(),
            questions = questions.filter { it.id !in answered }.sortedByDescending { LOUDNESS.indexOf(it.alert) },
            sending = state.unsent.isNotEmpty(),
            // From here on its list says when the ring is over.
            plan = if (open.any { it.id == early }) state.plan.copy(early = null) else state.plan
        )
        if (answered.isEmpty() && starting.isEmpty()) gamePlan().told(shown, current.session) else shown
    }

    private fun show(list: TaskList) {
        // Refused after the assistant had taken them, like once Asana was back.
        list.refused.filterNot { it.id in state.value.kept }.forEach(::keep)
        update { state ->
            val kept = state.kept.intersect(list.refused.map { it.id }.toSet())
            // Something was completed or undone while this was on its way. The next sync has it right.
            if (state.unsent.any { it is SavedCompletion || it is SavedUndo || (it is SavedAnswer && it.completes != null) }) state.copy(kept = kept)
            else state.copy(list = list, kept = kept)
        }
    }

    private fun register(client: AssistantClient, again: Duration) {
        val device = device() ?: return
        val fingerprint = MessageDigest.getInstance("SHA-256")
            .digest("${device.pushToken} ${device.appVersion}".toByteArray())
            .joinToString("") { "%02x".format(it) }
        // Now and then anyway, because the assistant forgets an address that Google has turned down.
        // It then asks you to open the app once.
        val last = _state.value.registeredAt
        if (_state.value.registered == fingerprint && last != null && last <= now() && now() < last + again) return
        client.register(device)
        update { it.copy(registered = fingerprint, registeredAt = now()) }
    }

    @Synchronized
    private fun update(change: (AssistantState) -> AssistantState) {
        val before = _state.value
        val after = change(before)
        saved.write(after)
        _state.value = after
        onChange(before, after)
    }

    private companion object {
        /** Quietest first. One this version doesn't know counts as the quietest. */
        val LOUDNESS = listOf(Alert.SILENT, Alert.NORMAL, Alert.RING)

        /** These go once you start something else, the same as with the assistant. */
        val MAKES_WAY = setOf(
            Kind.HOW_LONG, Kind.PICK_CHORE, Kind.TIME_UP, Kind.NUDGE, Kind.BLOCKED_BY, Kind.AFTER_BLOCKER, Kind.TINY_TASK, Kind.IN_PROGRESS
        )

        /** Often enough that the assistant, which waits 12 hours, can tell a quiet phone from one that's gone. */
        val TELL_HOME_AGAIN: Duration = Duration.ofHours(2)

        /** The reply to an answer whose question isn't open any more. */
        const val IGNORED = "ignored"

        /** The reply to completing a step that was renamed or taken off the list. */
        const val NOT_FOUND = "not_found"

        /** A question that still waits for an answer. */
        const val OPEN = "open"
        const val ACCEPTED = "accepted"

        /** Any other status means that it wasn't recorded, like for a task that's been deleted. */
        val COMPLETED = setOf("completed", "already_completed")

        val REGISTER_AGAIN: Duration = Duration.ofDays(1)
        val REGISTER_WHEN_OPENED: Duration = Duration.ofMinutes(10)

        /** What the contract promises. For an answer, the reply doesn't say. */
        val UNDO_TIME: Duration = Duration.ofSeconds(30)
    }
}
