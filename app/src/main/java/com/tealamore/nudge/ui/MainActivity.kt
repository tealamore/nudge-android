package com.tealamore.nudge.ui

import android.Manifest
import android.content.Intent
import android.os.Bundle
import android.text.format.DateFormat
import android.view.ViewGroup
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.view.ViewCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat.AccessibilityActionCompat
import androidx.core.view.isVisible
import androidx.core.widget.NestedScrollView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.tealamore.nudge.NudgeApp
import com.tealamore.nudge.R
import com.tealamore.nudge.assistant.AssistantClient
import com.tealamore.nudge.assistant.AssistantState
import com.tealamore.nudge.assistant.Link
import com.tealamore.nudge.assistant.nextRing
import com.tealamore.nudge.assistant.runsBreaks
import com.tealamore.nudge.breaks.BreakRules
import com.tealamore.nudge.breaks.BreakState
import com.tealamore.nudge.breaks.Chore
import com.tealamore.nudge.contract.Kind
import com.tealamore.nudge.contract.NewTask
import com.tealamore.nudge.contract.NewTimer
import com.tealamore.nudge.contract.Opt
import com.tealamore.nudge.contract.SessionState
import com.tealamore.nudge.contract.Task
import com.tealamore.nudge.contract.Workflow
import com.tealamore.nudge.contract.label
import com.tealamore.nudge.contract.lateSince
import com.tealamore.nudge.databinding.ActivityMainBinding
import com.tealamore.nudge.databinding.DialogTimerBinding
import com.tealamore.nudge.databinding.ItemChoreBinding
import com.tealamore.nudge.databinding.ItemProblemBinding
import com.tealamore.nudge.databinding.ItemTaskBinding
import com.tealamore.nudge.phone.Notifications
import com.tealamore.nudge.phone.Nudge
import com.tealamore.nudge.phone.Outcome
import com.tealamore.nudge.phone.Problem
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import java.time.Duration
import java.time.Instant
import java.util.Date
import java.util.UUID

/** What's planned, the chores, and the one button that starts or stops it all. */
class MainActivity : SteadyActivity() {

    private lateinit var binding: ActivityMainBinding
    private val nudge: Nudge by lazy { NudgeApp.nudge(this) }
    private var inFront = false

    private val askToNotify = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        showProblems()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.root.padForSystemBars()
        watchForMoves(binding.root)
        val lists = binding.problems.parent as ViewGroup
        watchForMoves(lists)
        watchForRoom(binding.scroll, lists)

        binding.scroll.setOnScrollChangeListener(NestedScrollView.OnScrollChangeListener { _, _, _, _, _ -> lookForQuestions() })
        listOf(binding.scroll, binding.asking).forEach {
            it.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> lookForQuestions() }
        }

        binding.toolbar.setOnMenuItemClickListener {
            val screen = if (it.itemId == R.id.house) HouseActivity::class.java else SettingsActivity::class.java
            startActivity(Intent(this, screen))
            true
        }
        binding.addChore.setOnClickListener { addChore() }
        binding.choreMinutes.setOnEditorActionListener { _, _, _ -> addChore(); true }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                combine(nudge.state, nudge.assistant.state, nudge.home.state, ::Triple).collect { (own, assistant, home) ->
                    show(own, assistant)
                    showAsking(assistant)
                    showLink(assistant)
                    binding.outBar.isVisible = home.isOut
                    showTasks(own, assistant, home.isOut)
                    showRunning(assistant)
                }
            }
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.RESUMED) {
                nudge.home.state.map { it.atHome }.distinctUntilChanged().collect { showProblems() }
            }
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) { nudge.ride.state.collect { binding.rideBar.isVisible = it.riding } }
        }
        binding.undo.onTap(binding.undoBar) { nudge.undo() }
        binding.imHome.onTap(binding.outBar) { imHome() }
        binding.notDriving.onTap(binding.rideBar) { nudge.ride.stopped() }
        binding.free.onTap(binding.houseButtons) { free() }
        binding.refresh.setOnRefreshListener { copyAsana() }
        binding.startLaundry.onTap(binding.houseButtons) { startLaundry() }
        binding.setTimer.onTap(binding.houseButtons) { askForTimer() }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                nudge.assistant.state.map { it.undo }.distinctUntilChanged().collectLatest {
                    // Takes the Undo button away once Asana is about to be told.
                    val until = nudge.assistant.expireUndo() ?: return@collectLatest
                    delay(Duration.between(Instant.now(), until).toMillis().coerceAtLeast(0) + 50)
                    nudge.assistant.expireUndo()
                }
            }
        }
        if (savedInstanceState == null && !Notifications.mayNotify(this)) {
            askToNotify.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    override fun onResume() {
        super.onResume()
        inFront = true
        lookForQuestions()
        nudge.refresh()
        nudge.checkHome()
        nudge.sync(opened = true)
        nudge.updater.onOpen()
        showProblems()
    }

    override fun onPause() {
        super.onPause()
        inFront = false
        lookForQuestions()
    }

    /** A new question goes to the top of the list. While you can see that place, it needs no banner. */
    private fun lookForQuestions() {
        nudge.questionsInView = inFront && binding.asking.top - binding.scroll.scrollY in 0 until binding.scroll.height.coerceAtLeast(1)
    }

    private fun showLink(assistant: AssistantState) {
        val saved = assistant.unsent.size
        val message = when (assistant.link) {
            Link.UNREACHABLE ->
                if (assistant.reachedAt == null) getString(R.string.link_never_reached)
                else listOf(
                    if (saved == 0) getString(R.string.link_unreachable)
                    else resources.getQuantityString(R.plurals.link_unreachable_saved, saved, saved),
                    // A list from yesterday shouldn't pass for today's.
                    getString(R.string.as_of, day(assistant.reachedAt))
                ).joinToString(" ")
            Link.KEY_REFUSED, Link.KEY_OF_ANOTHER, Link.ADDRESS_REFUSED -> getString(Nudge.whyRefused(assistant.link))
            Link.OK -> getString(if (nudge.hasPushes) R.string.link_ok else R.string.link_ok_no_pushes)
            Link.UNKNOWN -> getString(R.string.link_connecting).takeIf { nudge.settings.assistantAddress.isNotEmpty() }
            Link.NOT_SET_UP -> null
        }
        binding.link.isVisible = message != null
        binding.link.text = message
    }

    private fun show(state: BreakState, assistant: AssistantState) {
        val question = state.question
        val session = state.session
        val ringAt = session?.ringAt
        binding.status.text = when {
            question != null -> question.text
            assistant.runsBreaks -> planned(assistant)
            ringAt != null && session.chore != null ->
                getString(R.string.next_break_for, clock(ringAt), session.chore.name)
            ringAt != null -> getString(R.string.next_break, clock(ringAt))
            else -> state.note ?: getString(R.string.nothing_planned)
        }
        // The assistant sees by itself when you start and stop.
        binding.mainButton.isVisible = question != null || !assistant.runsBreaks
        val label = getString(
            when {
                question != null -> R.string.answer
                session != null -> R.string.stopped_playing
                else -> R.string.start_playing
            }
        )
        // Tapped twice, "I've stopped" shouldn't start the next game.
        if (binding.mainButton.text.isNotEmpty() && binding.mainButton.text.toString() != label) moved(binding.mainButton)
        binding.mainButton.text = label
        binding.mainButton.onTap(binding.mainButton) {
            when {
                question != null -> openQuestion(question.id)
                session != null -> nudge.stopPlaying()
                else -> {
                    nudge.startPlaying()
                    nudge.state.value.question?.let { openQuestion(it.id) }
                }
            }
        }
        showChores(state.chores)
    }

    private fun planned(assistant: AssistantState): String {
        val session = assistant.session ?: return getString(R.string.nothing_planned)
        val ringAt = assistant.nextRing
        val chore = session.chore?.name
        return when {
            session.state == SessionState.PAUSED ->
                if (chore == null) getString(R.string.on_a_break) else getString(R.string.on_a_break_for, chore)
            session.state == SessionState.CLOSED -> getString(if (session.isVideo) R.string.video_stopped else R.string.game_closed)
            ringAt == null -> getString(if (session.isVideo) R.string.watching else R.string.playing)
            chore == null -> getString(R.string.next_break, clock(ringAt))
            else -> getString(R.string.next_break_for, clock(ringAt), chore)
        }
    }

    /** The question that waits until you're done with this task, from either side, if you're doing it. */
    private fun doing(own: BreakState, assistant: AssistantState, task: Task): String? =
        own.question?.takeIf { it.kind == Kind.IN_PROGRESS && it.tasks.firstOrNull()?.gid == BreakRules.idOf(task) }?.id
            ?: assistant.doing(task)?.id

    private fun showTasks(own: BreakState, assistant: AssistantState, out: Boolean) {
        val list = assistant.list
        val doing = list?.run { tasks + others }.orEmpty().map { doing(own, assistant, it) }
        val adding = assistant.adding
        binding.todayTitle.isVisible = list != null || adding.isNotEmpty()
        binding.noTasks.isVisible = list != null && list.tasks.isEmpty() && list.others.isEmpty() && adding.isEmpty()
        fill(binding.tasks, listOf(list, adding, doing, out)) {
            list?.run { tasks + others }?.forEachIndexed { i, task -> showTask(task, list.day, doing[i], out) }
            adding.forEach(::showAdding)
        }
        val undo = assistant.undo
        binding.undoBar.isVisible =
            undo != null || assistant.tooLate != null || assistant.notCompleted != null || assistant.notTaken ||
                assistant.notAdded != null || assistant.notStarted != null
        binding.undo.isVisible = undo != null
        // Two completions can be sent at once, and only one of them recorded. Undo is about the second line then.
        binding.undoText.text = listOfNotNull(
            assistant.notAdded?.let { getString(R.string.not_added, it) },
            assistant.notStarted?.let { getString(R.string.not_started, it) },
            assistant.notCompleted?.let { getString(if (assistant.notFound) R.string.not_found else R.string.not_completed, it) },
            when {
                undo != null -> getString(R.string.completed_task, undo.name)
                assistant.notCompleted != null -> null
                assistant.tooLate != null -> getString(R.string.too_late, assistant.tooLate)
                assistant.notTaken -> getString(R.string.not_taken)
                else -> null
            }
        ).joinToString("\n")
    }

    private fun withMinutes(name: String, minutes: Int?) = minutes?.let { getString(R.string.chore_with_minutes, name, it) } ?: name

    /** It can be completed once Asana has it. */
    private fun showAdding(task: NewTask) {
        val row = ItemTaskBinding.inflate(layoutInflater, binding.tasks, true)
        row.name.text = withMinutes(task.name, task.minutes)
        row.details.setText(R.string.not_in_asana_yet)
        row.tick.isVisible = false
        row.action.isVisible = false
    }

    /** [doing] is the question to answer once you're done, or null while you aren't doing it. */
    private fun showTask(task: Task, today: String, doing: String?, out: Boolean) {
        val row = ItemTaskBinding.inflate(layoutInflater, binding.tasks, true)
        row.name.text = withMinutes(task.label, task.pick?.minutes ?: task.minutes)
        val details = listOfNotNull(
            task.name.takeIf { it != task.label },
            getString(R.string.doing_it).takeIf { doing != null },
            getString(R.string.blocked).takeIf { task.blocked },
            getString(R.string.for_when_home).takeIf { out && task.atHome && doing == null },
            task.lateSince(today)?.let { getString(R.string.late_since, shortDate(it)) },
            // Without a pick, Complete is for the whole task, so it says what goes with it.
            task.subtasks.takeIf { task.pick == null && it.isNotEmpty() }?.let { getString(R.string.with_parts, it.joinToString(", ")) }
        )
        row.details.isVisible = details.isNotEmpty()
        row.details.text = details.joinToString(", ")
        val canStart = doing == null && task.canStart
        row.tick.isVisible = canStart
        row.tick.contentDescription = getString(R.string.complete_task, task.label)
        row.tick.onTap(binding.tasks) { nudge.complete(task) }
        row.action.setText(if (doing != null) R.string.done else if (canStart) R.string.start else R.string.complete)
        row.action.contentDescription = getString(
            if (doing != null) R.string.done_with_task else if (canStart) R.string.start_task else R.string.complete_task, task.label
        )
        row.action.onTap(binding.tasks) {
            when {
                doing != null -> nudge.answer(doing, Opt.COMPLETED)
                canStart -> nudge.start(task)
                else -> nudge.complete(task)
            }
        }
        AsanaLink.of(task.url)?.let { page ->
            row.words.setOnClickListener { AsanaLink.open(this, page) }
            ViewCompat.replaceAccessibilityAction(
                row.words, AccessibilityActionCompat.ACTION_CLICK, getString(R.string.open_in_asana), null
            )
        }
    }

    private fun showRunning(assistant: AssistantState) {
        val connected = assistant.link != Link.NOT_SET_UP
        binding.houseButtons.isVisible = connected
        binding.toolbar.menu.findItem(R.id.house).isVisible = connected
        binding.refresh.isEnabled = connected
        val activity = assistant.activity
        binding.runningTitle.isVisible = activity.workflows.isNotEmpty() || activity.timers.isNotEmpty()
        fill(binding.running, activity to DateFormat.is24HourFormat(this)) {
            activity.workflows.forEach { load ->
                val row = ItemChoreBinding.inflate(layoutInflater, binding.running, true)
                row.name.text = load.dueAt?.let { going(load.text, it, load.waitsForYou) }
                    ?: getString(if (load.text.endsWith(".")) R.string.asks_you else R.string.running_waits, load.text)
                row.remove.isVisible = load.canAsk
                row.remove.setText(R.string.update_load)
                row.remove.contentDescription = getString(R.string.update_this_load, load.text)
                row.remove.onTap(binding.running) { askAbout(load) }
            }
            activity.timers.forEach { timer ->
                val row = ItemChoreBinding.inflate(layoutInflater, binding.running, true)
                row.name.text = going(timer.label, timer.dueAt, timer.waitsForYou)
                row.remove.setText(R.string.cancel)
                row.remove.contentDescription = getString(R.string.cancel_timer, timer.label)
                row.remove.onTap(binding.running) { now({ it.cancelTimer(timer.id) }) { getString(R.string.timer_cancelled) } }
            }
        }
    }

    private fun going(name: String, dueAt: Instant, waitsForYou: Boolean) = when {
        waitsForYou -> getString(R.string.done_once_home, name)
        // "Washer's done.", snoozed or dismissed: only a step that waits for you is a sentence.
        name.endsWith(".") -> getString(R.string.reminds_again, name, clock(dueAt))
        else -> getString(R.string.running_until, name, clock(dueAt))
    }

    private fun imHome() {
        lifecycleScope.launch {
            if (!nudge.correctHome()) Toast.makeText(this@MainActivity, R.string.home_disagrees, Toast.LENGTH_LONG).show()
        }
    }

    private fun free() = now({ it.free() }) { question ->
        if (question == null) return@now getString(R.string.nothing_fits)
        nudge.assistant.add(question)
        openQuestion(question.id)
        null
    }

    private fun copyAsana() {
        lifecycleScope.launch {
            val outcome = nudge.callNow { it.copyAsana() }
            binding.refresh.isRefreshing = false
            when {
                outcome is Outcome.Failed -> toast(getString(outcome.why))
                outcome is Outcome.Done && outcome.value.status != "ok" -> toast(getString(R.string.asana_failed))
            }
        }
    }

    /** The washer may be free by now: then it asks where the last load went, rather than only saying no. */
    private fun startLaundry() = now({ it.startLaundry() }) { reply ->
        when {
            reply.started -> getString(R.string.laundry_started)
            reply.workflow.canAsk && reply.workflow.questionId != null -> null.also { askAbout(reply.workflow) }
            else -> getString(R.string.laundry_already, reply.workflow.text)
        }
    }

    /** You did something with it before the reminder came. */
    private fun askAbout(load: Workflow) = now({ it.askAboutLoad(load.id) }) { question ->
        nudge.assistant.add(question)
        openQuestion(question.id)
        null
    }

    private fun askForTimer() {
        val form = DialogTimerBinding.inflate(layoutInflater)
        // Made once, so tapping Start twice can't set two timers.
        val id = UUID.randomUUID().toString()
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.set_timer)
            .setView(form.root)
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.start) { _, _ ->
                val minutes = form.timerMinutes.text.toString().toIntOrNull()
                if (minutes == null || minutes !in 1..1440) {
                    toast(getString(R.string.not_a_number, 1, 1440))
                    return@setPositiveButton
                }
                val label = form.timerLabel.text.toString().trim().ifEmpty { getString(R.string.timer) }
                now({ it.startTimer(NewTimer(id, minutes, label)) }) { getString(R.string.timer_set, clock(it.dueAt)) }
            }
            .show()
    }

    /** Asks the assistant for something right away, and says what came of it. */
    private fun <T> now(call: (AssistantClient) -> T, done: (T) -> String?) {
        lifecycleScope.launch {
            when (val outcome = nudge.callNow(call)) {
                is Outcome.Done -> done(outcome.value)?.let(::toast)
                is Outcome.Failed -> toast(getString(outcome.why))
            }
        }
    }

    /**
     * Draws the rows again only when [what] they show has changed. A row that's replaced under a
     * finger loses the tap, and a sync that brings nothing new shouldn't cost you one.
     */
    private fun fill(rows: ViewGroup, what: Any?, draw: () -> Unit) {
        if (rows.tag == Shown(what)) return
        rows.tag = Shown(what)
        moved(rows)
        rows.removeAllViews()
        draw()
    }

    private data class Shown(val what: Any?)

    private fun toast(text: String) = Toast.makeText(this, text, Toast.LENGTH_LONG).show()

    private fun showAsking(assistant: AssistantState) {
        fill(binding.asking, assistant.questions) {
            assistant.questions.forEach { question ->
                val row = ItemChoreBinding.inflate(layoutInflater, binding.asking, true)
                row.name.text = question.text
                row.remove.setText(R.string.answer)
                row.remove.contentDescription = getString(R.string.answer_question, question.text)
                row.remove.onTap(binding.asking) { openQuestion(question.id) }
            }
        }
    }

    private fun openQuestion(id: String) = startActivity(QuestionActivity.intent(this, id))

    private fun showChores(all: List<Chore>) {
        // Tasks from your list have a place of their own above.
        val chores = all.filter { it.task == null }
        val open = nudge.openChores().map { it.id }
        // Connected, new ones go to Asana, so this is only for what was here before.
        val connected = nudge.addsToAsana
        binding.choresTitle.isVisible = chores.isNotEmpty() || !connected
        binding.choresTitle.setText(if (connected) R.string.only_on_this_phone else R.string.your_chores)
        binding.noChores.isVisible = chores.isEmpty() && !connected
        binding.choreField.hint = getString(if (connected) R.string.new_task else R.string.chore_name)
        fill(binding.chores, chores to open) {
            // In the order they'd be suggested, then the ones that are done or put off.
            chores.sortedBy { chore -> open.indexOf(chore.id).let { if (it < 0) Int.MAX_VALUE else it } }.forEach { chore ->
                val row = ItemChoreBinding.inflate(layoutInflater, binding.chores, true)
                val name = withMinutes(chore.name, chore.minutes)
                row.name.text = if (chore.id in open) name else getString(R.string.chore_back_later, name)
                row.name.isEnabled = chore.id in open
                row.remove.text = "✕"
                row.remove.contentDescription = getString(R.string.remove_chore, chore.name)
                row.remove.onTap(binding.chores) { nudge.removeChore(chore.id) }
            }
        }
    }

    private fun addChore() {
        val name = binding.choreName.text.toString()
        if (name.isBlank()) return
        nudge.add(name, binding.choreMinutes.text.toString().toIntOrNull())
        binding.choreName.text?.clear()
        binding.choreMinutes.text?.clear()
        binding.choreName.requestFocus()
    }

    private fun showProblems() {
        binding.problems.removeAllViews()
        Problem.find(this).forEach { problem ->
            val row = ItemProblemBinding.inflate(layoutInflater, binding.problems, true)
            row.message.setText(problem.message)
            row.fix.setOnClickListener { startActivity(problem.fix(this)) }
        }
    }

    private fun clock(at: Instant): String = DateFormat.getTimeFormat(this).format(Date.from(at))
}
