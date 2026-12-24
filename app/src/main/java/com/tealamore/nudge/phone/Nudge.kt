package com.tealamore.nudge.phone

import android.content.Context
import com.tealamore.nudge.breaks.BreakRules
import com.tealamore.nudge.breaks.BreakState
import com.tealamore.nudge.breaks.Chore
import com.tealamore.nudge.contract.Answer
import com.tealamore.nudge.data.AppSettings
import com.tealamore.nudge.data.JsonFile
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.time.Instant
import java.util.UUID

/**
 * Joins the rules to the phone. Every tap and every alarm comes through here: the rules work out
 * the new state, it's saved, and then the alarms and notifications are made to match it.
 */
class Nudge(context: Context, private val now: () -> Instant) {

    private val savedState = JsonFile(File(context.filesDir, "breaks.json"), BreakState.serializer()) { BreakState() }
    private val savedSettings = JsonFile(File(context.filesDir, "settings.json"), AppSettings.serializer()) { AppSettings() }
    private val alarms = Alarms(context)
    private val notifications = Notifications(context) { settings.showOnLockScreen }

    private val _state = MutableStateFlow(savedState.read())
    val state: StateFlow<BreakState> = _state.asStateFlow()

    val settings: AppSettings get() = savedSettings.read()

    // Made fresh each time, so a changed setting or time zone counts from the next tap.
    private val rules get() = BreakRules(settings.breaks)

    fun startPlaying() = change { rules.start(it, now()) }

    fun stopPlaying() = change { rules.stop(it) }

    fun answer(
        questionId: String,
        option: String,
        taskGid: String? = null,
        text: String? = null,
        taskGids: List<String> = emptyList(),
        changeIds: List<String> = emptyList()
    ) = change {
        rules.answer(it, questionId, Answer(newId(), option, taskGid, taskGids, changeIds, text, now()))
    }

    /** An alarm went off. */
    fun tick() = change { it }

    /** After a restart or an update, when Android has forgotten the alarms and notifications. */
    @Synchronized
    fun restore() {
        change { it }
        notifications.showAgain(_state.value)
    }

    /** Sets the alarms again without touching notifications that are already up. */
    fun refresh() = change { it }

    fun openChores(): List<Chore> = rules.order.open(state.value, now())

    fun addChore(name: String, minutes: Int?) {
        val trimmed = name.trim()
        if (trimmed.isEmpty()) return
        change { state ->
            if (state.chores.any { it.name.equals(trimmed, ignoreCase = true) }) state
            else state.copy(chores = state.chores + Chore(newId(), trimmed, minutes?.takeIf { it > 0 }))
        }
    }

    fun removeChore(id: String) = change { state -> state.copy(chores = state.chores.filterNot { it.id == id }) }

    @Synchronized
    fun saveSettings(settings: AppSettings) {
        savedSettings.write(settings.copy(breaks = settings.breaks.cleaned()))
        change { it }
    }

    @Synchronized
    private fun change(edit: (BreakState) -> BreakState) {
        val before = _state.value
        // The tap counts first: tapping just as a question runs out is still an answer.
        val after = rules.tick(edit(before), now())
        savedState.write(after)
        _state.value = after
        alarms.set(ringAt = after.session?.ringAt, tickAt = rules.nextTickAt(after))
        notifications.update(before, after)
    }

    private fun newId() = UUID.randomUUID().toString()
}
