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
import com.tealamore.nudge.contract.NewTask
import com.tealamore.nudge.contract.Opt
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
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.time.Instant
import java.util.UUID

/**
 * Joins the two sides that ask questions, the phone's own timer and the assistant, to the
 * alarms, the notifications and the screens. Every tap and every alarm comes through here.
 */
class Nudge(
    private val context: Context,
    sealer: () -> Sealer,
    private val pushAddress: () -> PushAddress,
    buildNumber: () -> Int = { Updater.TEST_COPY },
    fence: () -> Fence = { PlayFence(context) },
    inUse: () -> Boolean = { false },
    private val now: () -> Instant
) {

    private val savedState = JsonFile(File(context.filesDir, "breaks.json"), BreakState.serializer()) { BreakState() }
    private val savedSettings = JsonFile(File(context.filesDir, "settings.json"), AppSettings.serializer()) { AppSettings() }
    private val savedAssistant =
        JsonFile(File(context.filesDir, "assistant.json"), AssistantState.serializer()) { AssistantState() }
    private val vault by lazy { KeyVault(File(context.filesDir, "assistant.key"), sealer()) }
    private val place by lazy { KeyVault(File(context.filesDir, "home.place"), sealer()) }
    private val http by lazy { AssistantClient.http() }
    private val alarms = Alarms(context)
    private val background = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val notifications = Notifications(context, inView = { questionsInView }) { settings.showOnLockScreen }

    /** Set by the main screen, while the place where a new question goes is on it. */
    @Volatile
    var questionsInView = false

    /** Asking the assistant whether it sees you play, before the phone's own notification. */
    @Volatile
    private var checking: Job? = null

    /** Telling the assistant whether you're home. */
    @Volatile
    private var telling: Job? = null

    private val _state = MutableStateFlow(savedState.read())

    /** The phone's own timer. */
    val state: StateFlow<BreakState> = _state.asStateFlow()

    val home = Home(
        saved = JsonFile(File(context.filesDir, "home.json"), HomeState.serializer()) { HomeState() },
        vault = { place },
        fence = fence,
        now = now,
        onChange = ::onHomeChange
    )

    val assistant = Assistant(
        saved = savedAssistant,
        now = now,
        device = { pushAddress().get()?.let { Device(it, BuildConfig.VERSION_NAME) } },
        home = { home.news },
        onChange = ::onAssistantChange,
        keepHere = ::keepHere,
        client = ::client
    )

    val updater = Updater(
        context,
        saved = JsonFile(File(context.filesDir, "update.json"), UpdateState.serializer()) { UpdateState() },
        now = now,
        have = buildNumber,
        client = ::client,
        busy = { inUse() || !UpdateRules.isQuiet(state.value, now()) }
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
        text: String? = null
    ): Job? {
        val answer = Answer(newId(), option, taskGid, subtask, text, now())
        val own = state.value.question
        if (questionId == own?.id) {
            // For a task from your list, "Doing it" is the same as Start beside it.
            val task = state.value.chores.firstOrNull { it.id == own.tasks.firstOrNull()?.gid }?.task
            change { rules.answer(it, questionId, answer) }
            return if (option == Opt.DOING && task != null) start(task) else null
        }
        if (assistant.state.value.question(questionId) == null) return null
        assistant.answer(questionId, answer)
        SendWorker.schedule(context)
        return sync()
    }

    /** You start a task from your list, without being asked. The assistant hears of it, and leaves you alone until you're done. */
    fun start(task: Task): Job {
        assistant.start(newId(), task)
        SendWorker.schedule(context)
        return sync()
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
        if (type != QUESTION_PUSH) return
        assistant.sync()
        val state = assistant.state.value
        if (state.link == Link.UNREACHABLE && state.questions.isEmpty()) notifications.showPlainCheckIn()
    }

    /** Android wants a tap before it installs the update. */
    fun askToInstall(confirm: Intent) = notifications.showUpdate(confirm)

    private fun onAssistantChange(before: AssistantState, after: AssistantState) {
        notifications.updateAssistant(before.questions, after.questions)
        // Now it's known what the plain "Time for a check-in" was about.
        if (before.link != Link.OK && after.link == Link.OK) notifications.clearPlainCheckIn()
        if (before.list != after.list) change { rules.withTasks(it, tasksToAskFor(after)) }
        else if (after.seesYouPlay && _state.value.session != null) change { it }
    }

    /** While you're out, the phone's own notification doesn't ask for what's done at home. The assistant's own suggestions don't either. */
    private fun tasksToAskFor(assistant: AssistantState) =
        assistant.list?.tasks.orEmpty().filterNot { it.atHome && home.state.value.isOut }

    /** Tells the assistant too, if it should know. Later, when it can't be reached. */
    private fun onHomeChange() {
        change { rules.withTasks(it, tasksToAskFor(assistant.state.value)) }
        HomeWorker.schedule(context, wanted = home.state.value.isSet)
        telling = null
        if (assistant.homeIsNews) {
            SendWorker.schedule(context)
            telling = sync()
        }
    }

    /** Android says whether you're home. Returns the telling, for a caller that has to wait for it. */
    fun onFence(atHome: Boolean?): Job? {
        home.heard(atHome)
        return telling
    }

    /** You're home now. Returns whether the phone could tell where that is. */
    suspend fun setHome(): Boolean = withContext(Dispatchers.IO) { home.setHere() }

    /** In the background, because it may have to wait for a check. It's done even if you leave the screen. */
    fun forgetHome(): Job = background.launch { home.forget() }

    /** When you open the app. */
    fun checkHome(): Job = background.launch { home.checkIfOld() }

    /** You're home, whatever the phone thinks. Returns whether it sees that too. */
    suspend fun correctHome(): Boolean = withContext(Dispatchers.IO) { home.correct() }

    /** Sends saved answers and asks the assistant what's current. */
    fun sync(opened: Boolean = false): Job = background.launch { assistant.sync(opened) }

    /**
     * The alarm went off. When it's for the notification while you play, this first asks the
     * assistant for a few seconds whether it sees your game, because it then sends its own.
     * Returns that, for a caller that has to wait for it.
     */
    fun onAlarm(): Job? {
        change { it }
        if (!rules.tellIsDue(state.value, now())) return null
        checking?.takeIf { it.isActive }?.let { return it }
        val check = sync()
        return background.launch {
            withTimeoutOrNull(LONGEST_CHECK) { check.join() }
            change { rules.tell(it, now(), busy = assistant.state.value.questions.any { q -> q.kind == Kind.IN_PROGRESS }) }
        }.also { checking = it }
    }

    /** After a restart or an update, when Android has forgotten the alarms and notifications. */
    @Synchronized
    fun restore() {
        change { it }
        if (home.state.value.isSet) HomeWorker.checkNow(context)
        updater.clean()
        notifications.showAgain(_state.value)
        notifications.updateAssistant(emptyList(), assistant.state.value.questions)
    }

    /** Sets the alarms again without touching notifications that are already up. */
    fun refresh() = change { it }

    fun openChores(): List<Chore> = rules.order.open(state.value, now())

    /** Whether what you add becomes a task in Asana. Without an assistant, it's a chore on this phone. */
    val addsToAsana: Boolean
        get() = settings.assistantAddress.isNotEmpty() && assistant.state.value.link != Link.NOT_SET_UP

    fun add(name: String, minutes: Int?) {
        if (name.isBlank()) return
        if (!addsToAsana) return addChore(name, minutes)
        assistant.add(NewTask(newId(), name.trim(), minutes?.takeIf { it > 0 }))
        SendWorker.schedule(context)
        sync()
    }

    private fun keepHere(task: NewTask) = change { state ->
        if (state.chores.any { it.task == null && it.name.equals(task.name, ignoreCase = true) }) state
        else state.copy(chores = state.chores + Chore(task.id, task.name, task.minutes))
    }

    /** Adds a chore that stays on this phone. */
    fun addChore(name: String, minutes: Int?) {
        val trimmed = name.trim()
        if (trimmed.isEmpty()) return
        change { state ->
            if (state.chores.any { it.name.equals(trimmed, ignoreCase = true) }) state
            else state.copy(chores = state.chores + Chore(newId(), trimmed, minutes?.takeIf { it > 0 }))
        }
    }

    fun removeChore(id: String) {
        change { state -> state.copy(chores = state.chores.filterNot { it.id == id }) }
        assistant.removed()
    }

    /** [newKey] is null when the saved key stays. An empty address disconnects and forgets the key. */
    fun saveSettings(settings: AppSettings, newKey: String? = null) {
        val moved = settings.assistantAddress != this.settings.assistantAddress || newKey != null
        val shownBefore = this.settings.showOnLockScreen
        savedSettings.write(settings.copy(breaks = settings.breaks.cleaned()))
        if (settings.assistantAddress.isEmpty()) vault.save(null) else newKey?.let(vault::save)
        change { it }
        if (settings.showOnLockScreen != shownBefore) notifications.redraw(_state.value, assistant.state.value)
        if (moved) {
            if (settings.assistantAddress.isEmpty()) assistant.disconnect() else assistant.forget()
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
            Outcome.Failed(if (e.why == Link.KEY_REFUSED) R.string.link_key_refused else R.string.not_accepted_yet)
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
        val after = rules.tick(edit(before).let { if (assistant.state.value.seesYouPlay) rules.stop(it) else it }, now())
        savedState.write(after)
        _state.value = after
        setAlarm()
        notifications.update(before, after)
    }

    @Synchronized
    private fun setAlarm() {
        // While it's checking, the alarm for that has gone off already.
        val at = rules.nextTickAt(_state.value)
        alarms.set(at.takeIf { it == null || it > now() || checking?.isActive != true })
    }

    private fun newId() = UUID.randomUUID().toString()

    companion object {
        /** The assistant gets this long to answer. */
        private const val LONGEST_CHECK = 4_000L
        private const val QUESTION_PUSH = "question"

        /** What to change when the assistant refuses the app. */
        @StringRes
        fun whyRefused(link: Link) = when (link) {
            Link.ADDRESS_REFUSED -> R.string.link_address_refused
            Link.KEY_OF_ANOTHER -> R.string.link_key_of_another
            else -> R.string.link_key_refused
        }

        fun parseAddress(text: String): Address =
            Address.parse(text, NetworkSecurityPolicy.getInstance()::isCleartextTrafficPermitted)
    }
}

/** What came of something you asked for right now. */
sealed interface Outcome<out T> {
    data class Done<T>(val value: T) : Outcome<T>
    data class Failed(@StringRes val why: Int) : Outcome<Nothing>
}
