package com.tealamore.nudge.ui

import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.addCallback
import androidx.activity.enableEdgeToEdge
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.button.MaterialButton
import com.tealamore.nudge.NudgeApp
import com.tealamore.nudge.R
import com.tealamore.nudge.assistant.AssistantState
import com.tealamore.nudge.contract.Alert
import com.tealamore.nudge.contract.Kind
import com.tealamore.nudge.contract.Opt
import com.tealamore.nudge.contract.Option
import com.tealamore.nudge.contract.Question
import com.tealamore.nudge.contract.Task
import com.tealamore.nudge.contract.label
import com.tealamore.nudge.contract.lateSince
import com.tealamore.nudge.databinding.ActivityQuestionBinding
import com.tealamore.nudge.databinding.ItemChoreBinding
import com.tealamore.nudge.phone.Notifications
import com.tealamore.nudge.phone.Nudge
import kotlinx.coroutines.launch

/**
 * Shows one question with big buttons at the bottom, whatever kind it is. This is also the ring
 * screen, which opens over the lock screen.
 */
class QuestionActivity : SteadyActivity() {

    private lateinit var binding: ActivityQuestionBinding
    private val nudge: Nudge by lazy { NudgeApp.nudge(this) }

    /** The question on screen, so it isn't drawn again over something half typed. */
    private var shown: Question? = null
    private var lockedWhenShown = false

    /** "Sending…" is on screen in place of the question. */
    private var sending = false

    /** Which side asked. Its next question replaces this one on the screen. */
    private var fromAssistant = false
    private var assistantQuestion: String? = null

    /** "Another chore first" was tapped, so the list and the text field are open. */
    private var choosing = false

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        binding = ActivityQuestionBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.root.padForSystemBars()
        onBackPressedDispatcher.addCallback(this) {
            if (choosing) shown?.let { choosing = false; draw(it) } else finish()
        }
        // Before the first frame: this is what lets the ring screen open over the lock screen.
        open(answerToo = savedInstanceState == null)
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { nudge.state.collect { if (example() == null && !fromAssistant) follow(it.question) } }
                launch { nudge.assistant.state.collect { if (example() == null && fromAssistant) follow(it) } }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        shown = null
        open(answerToo = true)
    }

    override fun onResume() {
        super.onResume()
        // Unlocked since it was drawn, so the names can show now.
        shown?.let { if (lockedWhenShown && !isLocked() && !sending) draw(it) }
    }

    /** Opened by a tap on "Not this" in a notification: that tap is the answer. */
    private fun open(answerToo: Boolean) {
        example()?.let { shown = it; draw(it); return }
        val questionId = intent.getStringExtra(QUESTION_ID)
        val option = intent.getStringExtra(OPTION)
        fromAssistant = questionId != null && questionId != nudge.state.value.question?.id &&
            nudge.assistant.state.value.question(questionId) != null
        assistantQuestion = questionId.takeIf { fromAssistant }
        if (answerToo && questionId != null && option != null) nudge.answer(questionId, option)
        if (fromAssistant) follow(nudge.assistant.state.value) else follow(nudge.state.value.question)
    }

    /**
     * Stays with the one question this was opened for, and then with what follows from its answer.
     * Other questions that are waiting have notifications of their own.
     */
    private fun follow(assistant: AssistantState) {
        val question = assistant.question(assistantQuestion) ?: assistant.question(assistant.next)
        when {
            question != null -> {
                // The same question again, because the assistant couldn't use the answer.
                if (sending && assistant.notTaken) toast(getString(R.string.not_taken))
                assistantQuestion = question.id
                follow(question)
            }
            // The next question may be a second away, like "What's blocking you?" after "Not this".
            assistant.sending -> drawSending()
            assistant.unsent.isNotEmpty() -> {
                toast(getString(R.string.answer_saved))
                finish()
            }
            else -> {
                if (sending && assistant.notTaken) toast(getString(R.string.not_taken))
                follow(null)
            }
        }
    }

    private fun follow(question: Question?) {
        when {
            question == null -> {
                if (shown == null) toast(getString(R.string.question_over))
                else if (!fromAssistant) nudge.state.value.note?.takeUnless { keepPrivate() }?.let(::toast)
                finish()
            }
            question.id == shown?.id && !sending -> Unit
            // You're off doing the chore. Its buttons wait in the notification and the app.
            question.kind == Kind.IN_PROGRESS && shown != null -> {
                if (!keepPrivate()) toast(question.text)
                finish()
            }
            else -> {
                shown = question
                choosing = false
                draw(question)
            }
        }
    }

    // ---- Drawing ----

    private fun drawSending() {
        showOverLockScreen(false)
        sending = true
        shown = shown ?: Question(id = "", kind = "", text = "")
        binding.text.setText(R.string.sending)
        binding.why.isVisible = false
        binding.reasons.isVisible = false
        binding.asana.isVisible = false
        binding.typedLayout.isVisible = false
        listOf(binding.changes, binding.tasks, binding.buttons).forEach { it.removeAllViews() }
    }

    private fun draw(question: Question) {
        moved(binding.root)
        sending = false
        showOverLockScreen(question.alert == Alert.RING && question.kind == Kind.TIME_UP)
        val hide = keepPrivate()
        lockedWhenShown = hide
        binding.text.text = when {
            hide -> getString(Notifications.publicText(question)) + "\n" + getString(R.string.unlock)
            choosing -> getString(R.string.pick_or_type)
            else -> question.text
        }
        drawReasons(question, hide)
        drawChanges(question, hide)
        drawTasks(question, hide)
        drawAsanaLink(question, hide)
        drawButtons(question)
    }

    private fun drawAsanaLink(question: Question, hide: Boolean) {
        val url = AsanaLink.of(question.tasks.singleOrNull()?.url)
        binding.asana.isVisible = url != null && !hide
        binding.asana.setOnClickListener { url?.let { AsanaLink.open(this, it) } }
    }

    private fun drawReasons(question: Question, hide: Boolean) {
        binding.why.isVisible = question.reasons.isNotEmpty() && !hide
        binding.reasons.isVisible = false
        binding.reasons.text = question.reasons.joinToString("\n")
        binding.why.setOnClickListener { binding.reasons.isVisible = !binding.reasons.isVisible }
    }

    private fun drawChanges(question: Question, hide: Boolean) {
        binding.changes.removeAllViews()
        if (hide) return
        val canUndo = question.options.any { it.id == Opt.UNDO }
        question.changes.forEach { change ->
            val row = ItemChoreBinding.inflate(layoutInflater, binding.changes, true)
            val text = if (change.kind == "finished") R.string.change_finished else R.string.change_bumped
            row.name.text = getString(text, change.name)
            row.remove.isVisible = canUndo
            row.remove.setText(R.string.undo)
            row.remove.onTap(binding.root) { answer(question, Opt.UNDO, changeIds = listOf(change.id)) }
        }
    }

    private fun drawTasks(question: Question, hide: Boolean) {
        binding.tasks.removeAllViews()
        val pickOne = question.kind == Kind.PICK_CHORE || choosing
        binding.typedLayout.isVisible = pickOne && question.allowText && !hide
        if (hide) return
        if (pickOne) {
            val option = if (choosing) Opt.OTHER else Opt.TASK
            question.tasks.forEach { task ->
                addButton(binding.tasks, label(task), R.layout.button_tonal) {
                    answer(question, option, taskGid = task.gid, subtask = task.pick?.subtask)
                }
            }
            binding.typed.setOnEditorActionListener { _, _, _ -> answerTyped(question, option); true }
        } else if (question.kind == Kind.BRIEF) {
            val today = nudge.assistant.state.value.list?.day
            question.tasks.forEach { task ->
                val row = ItemChoreBinding.inflate(layoutInflater, binding.tasks, true)
                val late = today?.let(task::lateSince)?.let { getString(R.string.late_since, shortDate(it)) }
                row.name.text = listOfNotNull(label(task), late).joinToString(", ")
                row.remove.isVisible = false
            }
        } else if (question.kind == Kind.MORNING) {
            question.tasks.forEach { addCheckBox(it, checked = true) }
            val others = othersToday(question)
            if (others.isNotEmpty()) {
                binding.tasks.addView(TextView(this, null, 0, R.style.SectionTitle).apply { setText(R.string.or_pick_others) })
                others.forEach { addCheckBox(it, checked = false) }
            }
        }
    }

    /**
     * What else is due today, when it asks which tasks to move to tomorrow. The assistant leaves late
     * ones where they are, and one with no estimate doesn't add to the day's hours.
     */
    private fun othersToday(question: Question): List<Task> {
        if (example() != null || question.options.none { it.id == Opt.MOVE }) return emptyList()
        val asked = question.tasks.map { it.gid }
        val list = nudge.assistant.state.value.list ?: return emptyList()
        // A task is on the list once for each part, and moving it moves them all.
        return (list.tasks + list.others.filter { it.minutes != null }).distinctBy { it.gid }
            .filter { it.gid !in asked && it.dueOn == list.day }.map { it.copy(pick = null) }
    }

    private fun addCheckBox(task: Task, checked: Boolean) {
        val box = CheckBox(this).apply {
            text = label(task)
            tag = task.gid
            textSize = 18f
            minHeight = resources.getDimensionPixelSize(R.dimen.row_height)
            isChecked = checked
        }
        binding.tasks.addView(box, LinearLayout.LayoutParams(MATCH, WRAP))
    }

    private fun drawButtons(question: Question) {
        binding.buttons.removeAllViews()
        if (choosing) {
            addButton(binding.buttons, getString(R.string.use_typed), R.layout.button_big) {
                answerTyped(question, Opt.OTHER)
            }
            addButton(binding.buttons, getString(R.string.back), R.layout.button_tonal) {
                choosing = false
                draw(question)
            }
            return
        }
        // Undo sits beside each change instead.
        question.options.filter { it.id != Opt.UNDO }.forEachIndexed { index, option ->
            val style = if (index == 0) R.layout.button_big else R.layout.button_tonal
            // Tapping a chore is an answer by itself, so this button is only for a typed one.
            val label = if (option.id == Opt.TASK) getString(R.string.use_typed) else option.label
            addButton(binding.buttons, label, style) { tapped(question, option) }
        }
    }

    // ---- Answering ----

    private fun tapped(question: Question, option: Option) {
        when (option.id) {
            Opt.TASK -> answerTyped(question, option.id)
            Opt.OTHER -> {
                choosing = true
                draw(question)
            }
            Opt.MOVE, Opt.BUMP -> {
                val ticked = (0 until binding.tasks.childCount)
                    .mapNotNull { binding.tasks.getChildAt(it) as? CheckBox }
                    .filter { it.isChecked }
                    .map { it.tag as String }
                if (ticked.isEmpty()) toast(getString(R.string.pick_tasks_first))
                else answer(question, option.id, taskGids = ticked)
            }
            // The next screen lists chores, so it waits for the phone to be unlocked.
            Opt.NOT_THIS -> unlocked { answer(question, option.id) }
            else -> answer(question, option.id)
        }
    }

    private fun answerTyped(question: Question, option: String) {
        val text = binding.typed.text.toString().trim()
        if (text.isEmpty()) {
            toast(getString(R.string.type_something_first))
            return
        }
        answer(question, option, text = text)
    }

    private fun answer(
        question: Question,
        option: String,
        taskGid: String? = null,
        subtask: String? = null,
        text: String? = null,
        taskGids: List<String> = emptyList(),
        changeIds: List<String> = emptyList()
    ) {
        binding.typed.text?.clear()
        if (example() != null) {
            val label = question.options.firstOrNull { it.id == option }?.label ?: option
            toast(getString(R.string.example_answer, label))
            finish()
            return
        }
        nudge.answer(question.id, option, taskGid, subtask, text, taskGids, changeIds)
    }

    // ---- Helpers ----

    private fun example(): Question? = intent.getStringExtra(EXAMPLE)?.let(Examples::of)

    private fun label(task: Task): String {
        // "read" alone doesn't say what for.
        val name = if (task.label == task.name) task.name else getString(R.string.part_of_task, task.name, task.label)
        val minutes = task.pick?.minutes ?: task.minutes
        return minutes?.let { getString(R.string.chore_with_minutes, name, it) } ?: name
    }

    private fun addButton(parent: ViewGroup, label: String, layout: Int, act: () -> Unit) {
        val button = layoutInflater.inflate(layout, parent, false) as MaterialButton
        button.text = label
        button.onTap(binding.root, act)
        parent.addView(button)
    }

    private fun showOverLockScreen(show: Boolean) {
        setShowWhenLocked(show)
        setTurnScreenOn(show)
        if (show) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    /** On a locked phone nothing names a chore, unless Settings allows it. */
    private fun keepPrivate() = isLocked() && !nudge.settings.showOnLockScreen

    private fun isLocked() = getSystemService(KeyguardManager::class.java).isKeyguardLocked

    private fun unlocked(then: () -> Unit) {
        val keyguard = getSystemService(KeyguardManager::class.java)
        if (!keyguard.isKeyguardLocked) return then()
        keyguard.requestDismissKeyguard(this, object : KeyguardManager.KeyguardDismissCallback() {
            override fun onDismissSucceeded() = then()
        })
    }

    private fun toast(text: String) = Toast.makeText(this, text, Toast.LENGTH_LONG).show()

    companion object {
        private const val QUESTION_ID = "question_id"
        private const val OPTION = "option"
        private const val EXAMPLE = "example"
        private const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
        private const val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT

        fun intent(context: Context, questionId: String, option: String? = null): Intent =
            Intent(context, QuestionActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                .putExtra(QUESTION_ID, questionId)
                .putExtra(OPTION, option)

        fun example(context: Context, kind: String): Intent =
            Intent(context, QuestionActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                .putExtra(EXAMPLE, kind)
    }
}
