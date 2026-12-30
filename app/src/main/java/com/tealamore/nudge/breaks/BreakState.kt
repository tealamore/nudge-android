package com.tealamore.nudge.breaks

import com.tealamore.nudge.contract.Question
import com.tealamore.nudge.contract.Task
import com.tealamore.nudge.contract.Time
import kotlinx.serialization.Serializable

/** Everything the phone's own timer remembers. Saved after every change. */
@Serializable
data class BreakState(
    /** Set from "I'm starting to play" until the notification, or until you stop. */
    val session: BreakSession? = null,
    val question: Question? = null,
    val chores: List<Chore> = emptyList()
)

/** A chore on the phone's own list, or one that stands for a task from your assistant's. */
@Serializable
data class Chore(
    val id: String,
    val name: String,
    val minutes: Int? = null,
    /** Hidden until this day (yyyy-MM-dd), because it's done. */
    val hiddenUntil: String? = null,
    /** The task from your list this stands for. Null for a chore kept only on the phone. */
    val task: Task? = null
)

/** One time you sat down to play. [tellAt] is null only for one from an older version, which had other plans for it. */
@Serializable
data class BreakSession(val id: String, val startedAt: Time, val tellAt: Time? = null)
