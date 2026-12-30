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
import com.tealamore.nudge.assistant.GamePlan
import com.tealamore.nudge.assistant.KeyRefused
import com.tealamore.nudge.assistant.KeyVault
import com.tealamore.nudge.assistant.Link
import com.tealamore.nudge.assistant.Rejected
import com.tealamore.nudge.assistant.Sealer
import com.tealamore.nudge.assistant.Unreachable
import com.tealamore.nudge.assistant.UpdateRules
import com.tealamore.nudge.assistant.UpdateState
import com.tealamore.nudge.assistant.nextRing
import com.tealamore.nudge.assistant.runsBreaks
import com.tealamore.nudge.breaks.BreakRules
import com.tealamore.nudge.breaks.BreakState
import com.tealamore.nudge.breaks.Chore
import com.tealamore.nudge.contract.Answer
import com.tealamore.nudge.contract.Device
import com.tealamore.nudge.contract.Kind
import com.tealamore.nudge.contract.NewTask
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
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.time.Duration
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
    fence: () -> Fence = { PlayFence(context) },
    motion: () -> Motion = { PlayMotion(context) },
    uptime: () -> Uptime = { Uptime.of(context) },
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
    private val notifications = Notifications(context, inView = { questionsInView }, holds = { ride.holds(it) }) { settings }

    /** Set by the main screen, while the place where a new question goes is on it. */
    @Volatile
    var questionsInView = false

    /** Asking the assistant whether to ring. */
    @Volatile
    private var checking: Job? = null

    /** Telling the assistant whether you're home, or in a car. */
    @Volatile
    private var telling: Job? = null

    private val _state = MutableStateFlow(savedState.read())

    /** The phone's own break timer. */
    val state: StateFlow<BreakState> = _state.asStateFlow()

    val home = Home(
        saved = JsonFile(File(context.filesDir, "home.json"), HomeState.serializer()) { HomeState() },
        vault = { place },
        fence = fence,
        now = now,
        onChange = ::onHomeChange
    )

    val ride: Ride = Ride(
        saved = JsonFile(File(context.filesDir, "ride.json"), RideState.serializer()) { RideState() },
        motion = motion,
        now = now,
        uptime = uptime,
        homeSince = { home.state.value.run { since.takeIf { atHome == true } } },
        onChange = ::onRideChange
    )

    val assistant = Assistant(
        saved = savedAssistant,
        now = now,
        device = { pushAddress().get()?.let { Device(it, BuildConfig.VERSION_NAME) } },
        gamePlan = { GamePlan(settings.breaks) },
        home = { home.news },
        ride = { ride.news },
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

    /**
     * You start a task from your list, without being asked. While the phone's own timer runs, that's
     * the break. Otherwise the assistant hears of it, and leaves you alone until you're done.
     */
    fun start(task: Task) {
        if (_state.value.session != null) change { rules.pauseFor(it, task, now()) }
        else {
            assistant.start(newId(), task)
            SendWorker.schedule(context)
            sync()
        }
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
        if (state.link != Link.UNREACHABLE) return
        if (type == QUESTION_PUSH && state.questions.isEmpty() && !ride.isRiding) notifications.showPlainCheckIn()
        if (type != QUESTION_PUSH) assistant.heard(closed = type == CLOSED_PUSH)
    }

    /** Android wants a tap before it installs the update. */
    fun askToInstall(confirm: Intent) = notifications.showUpdate(confirm)

    private fun onAssistantChange(before: AssistantState, after: AssistantState) {
        notifications.updateAssistant(before.questions, after.questions)
        // Now it's known what the plain "Time for a check-in" was about.
        if (before.link != Link.OK && after.link == Link.OK) notifications.clearPlainCheckIn()
        if (before.plan.note != after.plan.note) notifications.showPlanNote(after)
        if (before.list != after.list) change { rules.withTasks(it, tasksForABreak(after)) }
        else if (after.runsBreaks && _state.value.session != null) change { it }
        else setAlarms()
    }

    /** While you're out, a break doesn't ask for what's done at home. The assistant's own suggestions don't either. */
    private fun tasksForABreak(assistant: AssistantState) =
        assistant.list?.tasks.orEmpty().filterNot { it.atHome && home.state.value.isOut }

    /** Tells the assistant too, if it should know. Later, when it can't be reached. */
    private fun onHomeChange() {
        change { rules.withTasks(it, tasksForABreak(assistant.state.value)) }
        HomeWorker.schedule(context, wanted = watches)
        tell(assistant.homeIsNews)
    }

    private val watches get() = home.state.value.isSet || ride.state.value.isOn

    private fun tell(news: Boolean) {
        telling = null
        if (!news) return
        SendWorker.schedule(context)
        telling = sync()
    }

    private fun onRideChange() {
        val own = _state.value.question
        val waiting = listOfNotNull(own) + assistant.state.value.questions
        if (ride.isRiding) notifications.stopRinging(waiting, own)
        else ride.takeHeld().let { held -> notifications.showHeld(waiting.filter { it.id in held }, own) }
        setAlarms()
        HomeWorker.schedule(context, wanted = watches)
        tell(assistant.rideIsNews)
    }

    /** What Android says about it, oldest first, and how long ago each was. Returns the telling, for a caller that has to wait for it. */
    fun onMotion(changes: List<Pair<Boolean, Duration>>): Job? {
        telling = null
        changes.forEach { (riding, ago) -> ride.heard(riding, now() - ago) }
        return telling
    }

    /** Returns whether Android can watch. */
    suspend fun noticeRides(): Boolean = withContext(Dispatchers.IO) { ride.turnOn() }

    fun forgetRides(): Job = background.launch { ride.turnOff() }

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
    fun checkHome(): Job = background.launch {
        home.checkIfOld()
        ride.checkIfLost()
    }

    /** You're home, whatever the phone thinks. Returns whether it sees that too. */
    suspend fun correctHome(): Boolean = withContext(Dispatchers.IO) { home.correct() }

    /** Sends saved answers and asks the assistant what's current. */
    fun sync(opened: Boolean = false): Job = background.launch { assistant.sync(opened) }

    /**
     * An alarm went off. When it's for the assistant's plan, this asks for a few seconds whether
     * you're still playing, and rings if there's no answer. Returns that, for a caller that has to
     * wait for it.
     */
    fun onAlarm(): Job? {
        ride.tick()
        change { it }
        assistant.tick()
        if (!assistant.ringIsDue) return null
        checking?.takeIf { it.isActive }?.let { return it }
        val check = background.launch { assistant.checkRing() }
        return background.launch {
            withTimeoutOrNull(LONGEST_CHECK) { check.join() }
            assistant.ring()
        }.also { checking = it }
    }

    /** After a restart or an update, when Android has forgotten the alarms and notifications. */
    @Synchronized
    fun restore() {
        ride.tick()
        change { it }
        if (watches) HomeWorker.checkNow(context)
        updater.clean()
        notifications.showAgain(_state.value)
        notifications.updateAssistant(emptyList(), assistant.state.value.questions)
        notifications.showPlanNote(assistant.state.value)
    }

    /** Sets the alarms again without touching notifications that are already up. */
    fun refresh() {
        ride.tick()
        change { it }
    }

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
        val after = rules.tick(edit(before).let { if (assistant.state.value.runsBreaks) rules.handOver(it) else it }, now())
        savedState.write(after)
        _state.value = after
        setAlarms()
        notifications.update(before, after)
    }

    @Synchronized
    private fun setAlarms() {
        val own = _state.value
        val planned = assistant.state.value
        alarms.set(
            // While it's checking whether to ring, the alarm for that has gone off already.
            ringAt = listOfNotNull(own.session?.ringAt, planned.nextRing?.takeIf { checking?.isActive != true || it > now() })
                .minOrNull(),
            tickAt = listOfNotNull(rules.nextTickAt(own), GamePlan().nextTickAt(planned), ride.endsAt).minOrNull()
        )
    }

    private fun newId() = UUID.randomUUID().toString()

    companion object {
        /** "Still playing?" gets this long before it rings anyway. */
        private const val LONGEST_CHECK = 4_000L
        private const val QUESTION_PUSH = "question"
        private const val CLOSED_PUSH = "session_closed"
        private val PUSH_TYPES = setOf(QUESTION_PUSH, "session", CLOSED_PUSH)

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
