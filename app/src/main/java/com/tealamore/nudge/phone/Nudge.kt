package com.tealamore.nudge.phone

import android.content.Context
import android.content.Intent
import android.security.NetworkSecurityPolicy
import androidx.annotation.StringRes
import com.tealamore.nudge.BuildConfig
import com.tealamore.nudge.R
import com.tealamore.nudge.assistant.Address
import com.tealamore.nudge.assistant.Assistant
import com.tealamore.nudge.assistant.AssistantClient
import com.tealamore.nudge.assistant.AssistantState
import com.tealamore.nudge.assistant.KeyRefused
import com.tealamore.nudge.assistant.KeyVault
import com.tealamore.nudge.assistant.Link
import com.tealamore.nudge.assistant.Rejected
import com.tealamore.nudge.assistant.Sealer
import com.tealamore.nudge.assistant.Unreachable
import com.tealamore.nudge.assistant.UpdateRules
import com.tealamore.nudge.assistant.UpdateState
import com.tealamore.nudge.breaks.BreakRules
import com.tealamore.nudge.breaks.BreakState
import com.tealamore.nudge.breaks.Chore
import com.tealamore.nudge.contract.Answer
import com.tealamore.nudge.contract.Device
import com.tealamore.nudge.contract.Kind
import com.tealamore.nudge.contract.Opt
import com.tealamore.nudge.contract.Question
import com.tealamore.nudge.contract.Task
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
import kotlinx.coroutines.withContext
import java.io.File
import java.time.Instant
import java.util.UUID

/**
 * Joins the two sides that ask questions, the phone's own break timer and the assistant, to the
 * alarms, the notifications and the screens. Every tap and every alarm comes through here.
 */
class Nudge(
    private val context: Context,
    sealer: () -> Sealer,
    private val pushAddress: () -> PushAddress,
    buildNumber: () -> Int = { Updater.TEST_COPY },
    inUse: () -> Boolean = { false },
    private val now: () -> Instant
) {

    private val savedState = JsonFile(File(context.filesDir, "breaks.json"), BreakState.serializer()) { BreakState() }
    private val savedSettings = JsonFile(File(context.filesDir, "settings.json"), AppSettings.serializer()) { AppSettings() }
    private val savedAssistant =
        JsonFile(File(context.filesDir, "assistant.json"), AssistantState.serializer()) { AssistantState() }
    private val vault by lazy { KeyVault(File(context.filesDir, "assistant.key"), sealer()) }
    private val http by lazy { AssistantClient.http() }
    private val alarms = Alarms(context)
    private val background = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val notifications = Notifications(context) { settings }

    private val _state = MutableStateFlow(savedState.read())

    /** The phone's own break timer. */
    val state: StateFlow<BreakState> = _state.asStateFlow()

    val assistant = Assistant(
        saved = savedAssistant,
        now = now,
        device = { pushAddress().get()?.let { Device(it, BuildConfig.VERSION_NAME) } },
        onChange = ::onAssistantChange,
        client = ::client
    )

    val updater = Updater(
        context,
        saved = JsonFile(File(context.filesDir, "update.json"), UpdateState.serializer()) { UpdateState() },
        now = now,
        have = buildNumber,
        client = ::client,
        busy = { inUse() || !UpdateRules.isQuiet(state.value, assistant.state.value, now()) }
    )

    /** Whether this build can get pushes. Without them, questions show when the app is opened. */
    val hasPushes: Boolean get() = pushAddress().available

    val settings: AppSettings get() = savedSettings.read()
    val hasKey: Boolean get() = vault.read() != null

    // Made fresh each time, so a changed setting or time zone counts from the next tap.
    private val rules get() = BreakRules(settings.breaks, isQuiet = { assistant.state.value.isQuiet(it) })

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
        val own = state.value.question
        if (questionId == own?.id) {
            val completed = own.kind == Kind.IN_PROGRESS && option == Opt.COMPLETED
            val done = if (completed) taskOf(own) else null
            change { rules.answer(it, questionId, answer) }
            if (completed && done == null) own.tasks.firstOrNull()?.takeIf { BreakRules.isTask(it.gid) }
                ?.let { assistant.couldNotComplete(answer.answerId, it.name) }
            return done?.let(::complete)
        }
        if (assistant.state.value.question(questionId) == null) return null
        assistant.answer(questionId, answer)
        SendWorker.schedule(context)
        return sync()
    }

    /**
     * The task on your list that a question from the phone's own timer is about, if there is one.
     * It may have left the list since the break began, so the session's own copy counts too.
     */
    private fun taskOf(question: Question): Task? {
        val choreId = question.tasks.firstOrNull()?.gid
        val session = state.value.session
        return (state.value.chores + listOfNotNull(session?.chore, session?.waiting)).firstOrNull { it.id == choreId }?.task
    }

    /** Marks a task from your list as completed. The assistant tells Asana after 30 seconds. */
    fun complete(task: Task): Job {
        assistant.complete(newId(), task)
        SendWorker.schedule(context)
        return sync()
    }

    fun undo(): Job {
        assistant.undo()
        SendWorker.schedule(context)
        return sync()
    }

    /**
     * A push came. It only says that something changed, so this asks the assistant what. A late
     * push shows nothing old, because the answer is always what's current now. Blocks.
     */
    fun onPush(type: String) {
        if (type !in PUSH_TYPES) return
        assistant.sync()
        val state = assistant.state.value
        if (type == QUESTION_PUSH && state.link == Link.UNREACHABLE && state.questions.isEmpty()) {
            notifications.showPlainCheckIn()
        }
    }

    /** Android wants a tap before it installs the update. */
    fun askToInstall(confirm: Intent) = notifications.showUpdate(confirm)

    private fun onAssistantChange(before: AssistantState, after: AssistantState) {
        notifications.updateAssistant(before.questions, after.questions)
        // Now it's known what the plain "Time for a check-in" was about.
        if (before.link != Link.OK && after.link == Link.OK) notifications.clearPlainCheckIn()
        if (before.list != after.list) change { rules.withTasks(it, after.list?.tasks.orEmpty()) }
    }

    /** Sends saved answers and asks the assistant what's current. */
    fun sync(): Job = background.launch { assistant.sync() }

    /** An alarm went off. */
    fun tick() = change { it }

    /** After a restart or an update, when Android has forgotten the alarms and notifications. */
    @Synchronized
    fun restore() {
        change { it }
        updater.clean()
        notifications.showAgain(_state.value)
        notifications.updateAssistant(emptyList(), assistant.state.value.questions)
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
    fun saveSettings(settings: AppSettings, newKey: String? = null) {
        val moved = settings.assistantAddress != this.settings.assistantAddress || newKey != null
        savedSettings.write(settings.copy(breaks = settings.breaks.cleaned()))
        if (settings.assistantAddress.isEmpty()) vault.save(null) else newKey?.let(vault::save)
        change { it }
        if (moved) {
            assistant.forget()
            background.launch {
                if (settings.assistantAddress.isEmpty()) pushAddress().forget()
                assistant.sync()
            }
        }
    }

    /** Something that only makes sense right now, like starting a timer, so it's never saved for later. */
    suspend fun <T> callNow(call: (AssistantClient) -> T): Outcome<T> = withContext(Dispatchers.IO) {
        try {
            val client = client() ?: return@withContext Outcome.Failed(R.string.not_connected)
            Outcome.Done(call(client)).also { sync() }
        } catch (e: Unreachable) {
            Outcome.Failed(R.string.not_started_unreachable)
        } catch (e: KeyRefused) {
            Outcome.Failed(R.string.link_key_refused)
        } catch (e: Rejected) {
            sync()
            Outcome.Failed(if (e.code == AssistantClient.TOO_LATE) R.string.timer_too_late else R.string.not_possible)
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
        private const val QUESTION_PUSH = "question"
        private val PUSH_TYPES = setOf(QUESTION_PUSH, "session", "session_closed")

        fun parseAddress(text: String): Address =
            Address.parse(text, NetworkSecurityPolicy.getInstance()::isCleartextTrafficPermitted)
    }
}

/** What came of something you asked for right now. */
sealed interface Outcome<out T> {
    data class Done<T>(val value: T) : Outcome<T>
    data class Failed(@StringRes val why: Int) : Outcome<Nothing>
}
