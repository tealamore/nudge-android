package com.tealamore.nudge.contract

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.nullable
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonDecoder
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNamingStrategy
import java.time.Duration
import java.time.Instant
import java.time.LocalTime
import java.time.format.DateTimeParseException
import java.time.temporal.ChronoUnit

/**
 * The shapes from "The contract between the parts" in the spec. The phone's own break timer uses
 * the same ones, so every question looks and works the same wherever it came from.
 *
 * Kinds, options and alerts stay strings: a value this version doesn't know must not crash it.
 */
@OptIn(ExperimentalSerializationApi::class)
val ContractJson = Json {
    namingStrategy = JsonNamingStrategy.SnakeCase
    ignoreUnknownKeys = true
    encodeDefaults = true
    explicitNulls = true
}

/** UTC times without fractions, like `2026-12-24T00:10:00Z`. */
object InstantSerializer : KSerializer<Instant> {
    override val descriptor = PrimitiveSerialDescriptor("Instant", PrimitiveKind.STRING)
    override fun serialize(encoder: Encoder, value: Instant) =
        encoder.encodeString(value.truncatedTo(ChronoUnit.SECONDS).toString())

    /** A time that isn't one makes the whole reply unreadable, like any other mistake in it. */
    override fun deserialize(decoder: Decoder): Instant {
        val text = decoder.decodeString()
        return try {
            Instant.parse(text)
        } catch (e: DateTimeParseException) {
            throw SerializationException("Not a time in UTC", e)
        }
    }
}

typealias Time = @Serializable(with = InstantSerializer::class) Instant

/** A list where an entry this version can't read is left out, so it doesn't take the others with it. */
class ReadableList<T>(private val entry: KSerializer<T>) : KSerializer<List<T>> {
    private val whole = ListSerializer(entry)
    override val descriptor = whole.descriptor
    override fun serialize(encoder: Encoder, value: List<T>) = whole.serialize(encoder, value)
    override fun deserialize(decoder: Decoder): List<T> {
        val from = decoder as JsonDecoder
        val entries = from.decodeJsonElement() as? JsonArray ?: return emptyList()
        return entries.mapNotNull { from.json.readOrNull(entry, it) }
    }
}

/** Null when it's there but can't be read, for the same reason. */
abstract class OrNull<T : Any>(private val entry: KSerializer<T>) : KSerializer<T?> {
    override val descriptor = entry.nullable.descriptor
    override fun serialize(encoder: Encoder, value: T?) = entry.nullable.serialize(encoder, value)
    override fun deserialize(decoder: Decoder): T? {
        val from = decoder as JsonDecoder
        return from.json.readOrNull(entry, from.decodeJsonElement())
    }
}

private fun <T> Json.readOrNull(entry: KSerializer<T>, from: JsonElement): T? = try {
    decodeFromJsonElement(entry, from)
} catch (e: IllegalArgumentException) {
    null
}

object QuestionOrNull : OrNull<Question>(Question.serializer())
object SessionOrNull : OrNull<Session>(Session.serializer())

object Kind {
    const val HOW_LONG = "how_long"
    const val PICK_CHORE = "pick_chore"
    const val TIME_UP = "time_up"
    const val NUDGE = "nudge"
    const val BLOCKED_BY = "blocked_by"
    const val AFTER_BLOCKER = "after_blocker"
    const val TINY_TASK = "tiny_task"
    const val IN_PROGRESS = "in_progress"
    const val MORNING = "morning"
    const val WORKFLOW = "workflow"
    const val DEADLINE = "deadline"
    const val TIMER = "timer"
    const val BRIEF = "brief"
    const val NOTICE = "notice"

    /**
     * What this version tells the assistant it can show. A reminder of another kind comes all the
     * same, with its own text and buttons.
     */
    val SHOWN = listOf(
        HOW_LONG, PICK_CHORE, TIME_UP, NUDGE, BLOCKED_BY, AFTER_BLOCKER, TINY_TASK, IN_PROGRESS, MORNING,
        WORKFLOW, DEADLINE, TIMER, BRIEF, NOTICE
    )
}

object Opt {
    const val NO_PLAN = "no_plan"
    const val WORKING = "working"
    const val TASK = "task"
    const val DOING = "doing"
    const val SNOOZE = "snooze"
    const val NOT_THIS = "not_this"
    const val STOPPED = "stopped"
    const val SHOWER = "shower"
    const val HUNGRY = "hungry"
    const val TIRED = "tired"
    const val OTHER = "other"
    const val NOT_TODAY = "not_today"
    const val OUT = "out"
    const val NOW = "now"
    const val NO = "no"
    const val COMPLETED = "completed"
    const val STOP = "stop"
    const val RUNNING = "running"
    const val DONE = "done"
    const val MOVE = "move"
    const val UNDO = "undo"
    const val KEEP = "keep"
    const val BUMP = "bump"
    /** On every question. It closes it, and says nothing about the chore. */
    const val DISMISS = "dismiss"
}

object SessionState {
    const val PLAYING = "playing"
    /** The game was closed. It may come back within 10 minutes. */
    const val CLOSED = "closed"
    /** You're doing the chore. */
    const val PAUSED = "paused"
}

object Alert {
    const val RING = "ring"
    const val NORMAL = "normal"
    const val SILENT = "silent"
}

@Serializable
data class Option(val id: String, val label: String)

/** The part of a task being suggested. [subtask] and [blockMinutes] are null for a whole task. */
@Serializable
data class Pick(
    val label: String,
    val minutes: Int? = null,
    val subtask: String? = null,
    val blockMinutes: Int? = null
)

@Serializable
data class Task(
    val gid: String,
    val name: String,
    val minutes: Int? = null,
    val minutesDone: Int = 0,
    val dueOn: String? = null,
    val firstDueOn: String? = null,
    val selfRunning: Boolean = false,
    val subtasks: List<String> = emptyList(),
    val pick: Pick? = null,
    val blocked: Boolean = false,
    /** The task's page in Asana. */
    val url: String? = null,
    /** An older assistant leaves these two out, and then a task can only be completed. */
    val canStart: Boolean = false,
    /** It's done at home, so it isn't suggested while you're out. */
    val atHome: Boolean = false
)

/** What's being offered: "study" for one subtask of Research, or the task's own name. */
val Task.label get() = pick?.label ?: name

/** Whether both are the same thing to do: the same task, and the same part or block of it. */
fun Task.isSame(other: Task) = gid == other.gid && pick?.subtask == other.pick?.subtask && pick?.blockMinutes == other.pick?.blockMinutes

/** The day it was first due, if that's before [today], or null when it isn't late. */
fun Task.lateSince(today: String): String? = listOfNotNull(firstDueOn, dueOn).minOrNull()?.takeIf { it < today }

/** Something the start of the day did to a task: finished it, or bumped it to today. */
@Serializable
data class Change(
    val id: String,
    val kind: String,
    val taskGid: String,
    val name: String,
    val from: String? = null,
    val to: String? = null
)

/** Anything the app asks or tells you, with the buttons to answer it in [options]. A plain message is one too, with just a Dismiss button. */
@Serializable
data class Question(
    val id: String,
    val kind: String,
    val status: String = "open",
    val sessionId: String? = null,
    val alert: String = Alert.NORMAL,
    val text: String,
    @Serializable(with = ReadableList::class) val options: List<Option> = emptyList(),
    @Serializable(with = ReadableList::class) val tasks: List<Task> = emptyList(),
    @Serializable(with = ReadableList::class) val changes: List<Change> = emptyList(),
    val allowText: Boolean = false,
    val reasons: List<String> = emptyList(),
    val createdAt: Time? = null,
    val expiresAt: Time? = null
)

@Serializable
data class Answer(
    val answerId: String,
    val option: String,
    val taskGid: String? = null,
    /** The picked part of a task, since one task can be listed once for each subtask. */
    val subtask: String? = null,
    val taskGids: List<String> = emptyList(),
    val changeIds: List<String> = emptyList(),
    val text: String? = null,
    val answeredAt: Time
)

/** A game or a video, as the assistant sees it. The times are null until there's a plan. */
@Serializable
data class Session(
    val id: String,
    val kind: String,
    val state: String,
    val startedAt: Time? = null,
    val headsUpAt: Time? = null,
    val ringAt: Time? = null,
    val ringQuestionId: String? = null,
    val chore: SessionChore? = null,
    val snoozesLeft: Int = 0
) {
    val isVideo get() = kind == "video"

    /** How long before the ring the heads-up comes. */
    val headsUpMinutes: Int?
        get() = if (headsUpAt == null || ringAt == null) null else Duration.between(headsUpAt, ringAt).toMinutes().toInt()
}

/** [gid] is null for a chore you typed. */
@Serializable
data class SessionChore(val gid: String? = null, val name: String)

@Serializable
data class Current(
    @Serializable(with = SessionOrNull::class) val session: Session? = null,
    @Serializable(with = QuestionOrNull::class) val question: Question? = null
)

/** [status] is `accepted`, or `ignored` for an answer to an old question. */
@Serializable
data class AnswerReply(
    val status: String,
    @Serializable(with = SessionOrNull::class) val session: Session? = null,
    @Serializable(with = QuestionOrNull::class) val question: Question? = null
)

@Serializable
data class ErrorReply(val error: ErrorDetail)

@Serializable
data class ErrorDetail(val code: String, val message: String = "")

/**
 * What's open and due by [day], the assistant's date. The app never works out "today" itself.
 * [tasks] can be suggested. [others] are only there to be completed, like a blocked task or one
 * with no estimate, so a break never asks for them. [adding] is what you added that Asana doesn't
 * have yet, and [refused] what it won't have. An older assistant leaves all three out.
 */
@Serializable
data class TaskList(
    val day: String,
    @Serializable(with = ReadableList::class) val tasks: List<Task> = emptyList(),
    @Serializable(with = ReadableList::class) val others: List<Task> = emptyList(),
    @Serializable(with = ReadableList::class) val adding: List<NewTask> = emptyList(),
    @Serializable(with = ReadableList::class) val refused: List<NewTask> = emptyList()
)

/** Something you added, for the assistant to put in Asana. The same [id] never adds a second one. */
@Serializable
data class NewTask(val id: String, val name: String, val minutes: Int? = null)

/** [status] is `added`, or `saved` when Asana couldn't be reached and the assistant goes on trying. */
@Serializable
data class NewTaskReply(val status: String)

/** You started a task by yourself. [id] becomes the id of the question that waits until you're done. */
@Serializable
data class NewStart(
    val id: String,
    val taskGid: String,
    val subtask: String? = null,
    val blockMinutes: Int? = null,
    val startedAt: Time
)

@Serializable
data class StartReply(val question: Question)

/** All that the assistant hears about where you are: home, out, or null when the phone can't tell. */
@Serializable
data class Whereabouts(val atHome: Boolean?, val since: Time)

/** Whether you're in a moving car, bus or train. */
@Serializable
data class Riding(val riding: Boolean, val since: Time)

/** Completes a whole task, one [subtask], or one block of [blockMinutes]. */
@Serializable
data class Completion(
    val id: String,
    val taskGid: String,
    val subtask: String? = null,
    val blockMinutes: Int? = null,
    val completedAt: Time
)

/** [status] is `completed` or `already_completed`. The second one can't be undone. */
@Serializable
data class CompletionReply(val status: String, val undoUntil: Time? = null)

@Serializable
data class Device(val pushToken: String, val appVersion: String, val kinds: List<String> = Kind.SHOWN)

/** Newest first. */
@Serializable
data class QuestionList(@Serializable(with = ReadableList::class) val questions: List<Question>)

/**
 * A chore that's going by itself. [dueAt] is null while it waits for the answer to [questionId].
 * [waitsForYou] is one that's done, and goes off once you're home. [canAsk] is an assistant that lets you
 * say how far it is before it asks.
 */
@Serializable
data class Workflow(
    val id: String,
    val kind: String,
    val text: String,
    val dueAt: Time? = null,
    val questionId: String? = null,
    val waitsForYou: Boolean = false,
    val canAsk: Boolean = false
)

@Serializable
data class HouseTimer(val id: String, val label: String, val dueAt: Time, val waitsForYou: Boolean = false)

@Serializable
data class Activity(
    @Serializable(with = ReadableList::class) val workflows: List<Workflow> = emptyList(),
    @Serializable(with = ReadableList::class) val timers: List<HouseTimer> = emptyList()
)

@Serializable
data class StartWorkflow(val kind: String)

/** [started] is false when the washer isn't free, and [workflow] is then the load that's in it. */
@Serializable
data class WorkflowReply(val started: Boolean, val workflow: Workflow)

@Serializable
data class NewTimer(val id: String, val minutes: Int, val label: String)

@Serializable
data class TimerReply(val timer: HouseTimer)

@Serializable
data class LoadReply(val question: Question)

/** Something to do right now, or null when nothing fits. */
@Serializable
data class FreeReply(val question: Question? = null)

/** [minutes] of 0 ends a rest. Only one of the two is sent. */
data class RestRequest(val minutes: Int? = null, val tonight: Boolean = false)

@Serializable
data class RestReply(val restUntil: Time? = null)

/** Clock times like `22:30`, in the assistant's time zone. */
@Serializable
data class QuietHours(val start: String, val end: String) {
    /** They usually go past midnight. Times that make no sense count as no quiet hours. */
    fun holds(time: LocalTime): Boolean {
        val (from, until) = try {
            LocalTime.parse(start) to LocalTime.parse(end)
        } catch (e: DateTimeParseException) {
            return false
        }
        return if (from <= until) time >= from && time < until else time >= from || time < until
    }
}

/** Only what changes is sent. The engine is `rules`, `shadow` or `learned`, and updates are `on` or `paused`. */
data class SettingsRequest(val quietHours: QuietHours? = null, val nudgeEngine: String? = null, val updates: String? = null)

/** A newer build of this app. [version] is null when there's none. */
@Serializable
data class Update(val version: Int? = null, val sha256: String? = null, val size: Long? = null)

@Serializable
data class AsanaStatus(val on: Boolean = false, val lastSync: Time? = null, val failures: Int = 0)

@Serializable
data class HouseStatus(
    val restUntil: Time? = null,
    val quietHours: QuietHours,
    val quietNow: Boolean = false,
    val nudgesToday: Int = 0,
    val nudgeEngine: String = "",
    val asana: AsanaStatus = AsanaStatus(),
    val weatherUpdatedAt: Time? = null,
    /** `on` or `paused`. Null from an assistant that can't update anything yet. */
    val updates: String? = null,
    /** Whether the assistant can wake the phone: `on`, `off` with no Firebase key, or `refused` by Google. Null from an older one. */
    val pushes: String? = null,
    @Serializable(with = ReadableList::class) val versions: List<PartVersion> = emptyList()
)

/** What a part last said it has. The watcher is there once for each computer, by its [device]. */
@Serializable
data class PartVersion(val part: String, val device: String? = null, val version: Int, val seenAt: Time? = null)

/** [status] is `ok` or `failed`. */
@Serializable
data class CopyReply(val status: String, val lastSync: Time? = null)
