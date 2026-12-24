package com.tealamore.nudge.contract

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNamingStrategy
import java.time.Instant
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
    val pick: Pick? = null
)

/** What's being offered: "study" for one subtask of Research, or the task's own name. */
val Task.label get() = pick?.label ?: name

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

@Serializable
data class Question(
    val id: String,
    val kind: String,
    val status: String = "open",
    val sessionId: String? = null,
    val alert: String = Alert.NORMAL,
    val text: String,
    val options: List<Option> = emptyList(),
    val tasks: List<Task> = emptyList(),
    val changes: List<Change> = emptyList(),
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
)

/** [gid] is null for a chore you typed. */
@Serializable
data class SessionChore(val gid: String? = null, val name: String)

@Serializable
data class Current(val session: Session? = null, val question: Question? = null)

/** [status] is `accepted`, or `ignored` for an answer to an old question. */
@Serializable
data class AnswerReply(
    val status: String,
    val session: Session? = null,
    val question: Question? = null
)

@Serializable
data class ErrorReply(val error: ErrorDetail)

@Serializable
data class ErrorDetail(val code: String, val message: String = "")

/** The tasks due on [day], the assistant's date. The app never works out "today" itself. */
@Serializable
data class TaskList(val day: String, val tasks: List<Task> = emptyList())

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
data class Device(val pushToken: String, val appVersion: String)
