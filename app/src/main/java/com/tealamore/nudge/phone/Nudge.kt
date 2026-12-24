package com.tealamore.nudge.phone

import android.content.Context
import android.security.NetworkSecurityPolicy
import com.tealamore.nudge.assistant.Address
import com.tealamore.nudge.assistant.Assistant
import com.tealamore.nudge.assistant.AssistantClient
import com.tealamore.nudge.assistant.AssistantState
import com.tealamore.nudge.assistant.KeyVault
import com.tealamore.nudge.assistant.Sealer
import com.tealamore.nudge.breaks.BreakRules
import com.tealamore.nudge.breaks.BreakState
import com.tealamore.nudge.breaks.Chore
import com.tealamore.nudge.contract.Answer
import com.tealamore.nudge.contract.Question
import com.tealamore.nudge.data.AppSettings
import com.tealamore.nudge.data.JsonFile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.File
import java.time.Instant
import java.util.UUID

/**
 * Joins the two sides that ask questions, the phone's own break timer and the assistant, to the
 * alarms, the notifications and the screens. Every tap and every alarm comes through here.
 */
class Nudge(private val context: Context, sealer: () -> Sealer, private val now: () -> Instant) {

    private val savedState = JsonFile(File(context.filesDir, "breaks.json"), BreakState.serializer()) { BreakState() }
    private val savedSettings = JsonFile(File(context.filesDir, "settings.json"), AppSettings.serializer()) { AppSettings() }
    private val savedAssistant =
        JsonFile(File(context.filesDir, "assistant.json"), AssistantState.serializer()) { AssistantState() }
    private val vault by lazy { KeyVault(File(context.filesDir, "assistant.key"), sealer()) }
    private val http by lazy { AssistantClient.http() }
    private val alarms = Alarms(context)
    private val notifications = Notifications(context)
    private val background = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _state = MutableStateFlow(savedState.read())

    /** The phone's own break timer. */
    val state: StateFlow<BreakState> = _state.asStateFlow()

    val assistant = Assistant(savedAssistant, ::client) { before, after ->
        if (before.question?.id != after.question?.id) notifications.showAssistantQuestion(after.question)
    }

    val settings: AppSettings get() = savedSettings.read()
    val hasKey: Boolean get() = vault.read() != null

    /** Both sides can ask at once. The phone's own timer goes first, because it's about right now. */
    val questions: List<Question> get() = listOfNotNull(state.value.question, assistant.state.value.question)

    // Made fresh each time, so a changed setting or time zone counts from the next tap.
    private val rules get() = BreakRules(settings.breaks)

    fun startPlaying() = change { rules.start(it, now()) }

    fun stopPlaying() = change { rules.stop(it) }

    /** Answers whichever side asked. Returns the sending, for a caller that has to wait for it. */
    fun answer(
        questionId: String,
        option: String,
        taskGid: String? = null,
        subtask: String? = null,
        text: String? = null,
        taskGids: List<String> = emptyList(),
        changeIds: List<String> = emptyList()
    ): Job? {
        val answer = Answer(newId(), option, taskGid, subtask, taskGids, changeIds, text, now())
        if (questionId == state.value.question?.id) {
            change { rules.answer(it, questionId, answer) }
            return null
        }
        if (questionId != assistant.state.value.question?.id) return null
        assistant.answer(questionId, answer)
        SendWorker.schedule(context)
        return sync()
    }

    /** Sends saved answers and asks the assistant what's current. */
    fun sync(): Job = background.launch { assistant.sync() }

    /** An alarm went off. */
    fun tick() = change { it }

    /** After a restart or an update, when Android has forgotten the alarms and notifications. */
    @Synchronized
    fun restore() {
        change { it }
        notifications.showAgain(_state.value)
        notifications.showAssistantQuestion(assistant.state.value.question)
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

    /** [newKey] is null when the saved key stays. An empty address disconnects and forgets the key. */
    @Synchronized
    fun saveSettings(settings: AppSettings, newKey: String? = null) {
        val moved = settings.assistantAddress != this.settings.assistantAddress || newKey != null
        savedSettings.write(settings.copy(breaks = settings.breaks.cleaned()))
        if (settings.assistantAddress.isEmpty()) vault.save(null) else newKey?.let(vault::save)
        change { it }
        if (moved) {
            assistant.forget()
            sync()
        }
    }

    private fun client(): AssistantClient? {
        val address = parseAddress(settings.assistantAddress) as? Address.Good ?: return null
        val key = vault.read() ?: return null
        return AssistantClient(http, address.url, key)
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

    companion object {
        fun parseAddress(text: String): Address =
            Address.parse(text, NetworkSecurityPolicy.getInstance()::isCleartextTrafficPermitted)
    }
}
