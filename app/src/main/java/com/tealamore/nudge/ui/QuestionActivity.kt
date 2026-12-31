package com.tealamore.nudge.ui

import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.ViewGroup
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
import com.tealamore.nudge.contract.Kind
import com.tealamore.nudge.contract.Opt
import com.tealamore.nudge.contract.Option
import com.tealamore.nudge.contract.Question
import com.tealamore.nudge.contract.Task
import com.tealamore.nudge.contract.label
import com.tealamore.nudge.databinding.ActivityQuestionBinding
import com.tealamore.nudge.phone.Nudge
import kotlinx.coroutines.launch

/** Shows one question with big buttons at the bottom, whatever kind it is. */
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
        sending = true
        shown = shown ?: Question(id = "", kind = "", text = "")
        binding.text.setText(R.string.sending)
        binding.asana.isVisible = false
        binding.typedLayout.isVisible = false
        listOf(binding.tasks, binding.buttons).forEach { it.removeAllViews() }
    }

    private fun draw(question: Question) {
        moved(binding.root)
        sending = false
        val hide = keepPrivate()
        lockedWhenShown = hide
        binding.text.text = when {
            hide -> getString(R.string.time_for_a_check_in) + "\n" + getString(R.string.unlock)
            choosing -> getString(R.string.pick_or_type)
            else -> question.text
        }
        drawTasks(question, hide)
        drawAsanaLink(question, hide)
        drawButtons(question)
    }

    private fun drawAsanaLink(question: Question, hide: Boolean) {
        val url = AsanaLink.of(question.tasks.singleOrNull()?.url)
        binding.asana.isVisible = url != null && !hide
        binding.asana.setOnClickListener { url?.let { AsanaLink.open(this, it) } }
    }

    /** The chores that could have to come first, to tap one or type another. */
    private fun drawTasks(question: Question, hide: Boolean) {
        binding.tasks.removeAllViews()
        val pick = choosing && !hide
        binding.typedLayout.isVisible = pick && question.allowText
        if (!pick) return
        question.tasks.forEach { task ->
            addButton(binding.tasks, label(task), R.layout.button_tonal) {
                answer(question, Opt.OTHER, taskGid = task.gid, subtask = task.pick?.subtask)
            }
        }
        binding.typed.setOnEditorActionListener { _, _, _ -> answerTyped(question); true }
    }

    private fun drawButtons(question: Question) {
        binding.buttons.removeAllViews()
        if (choosing) {
            addButton(binding.buttons, getString(R.string.use_typed), R.layout.button_big) {
                answerTyped(question)
            }
            addButton(binding.buttons, getString(R.string.back), R.layout.button_tonal) {
                choosing = false
                draw(question)
            }
            return
        }
        question.options.forEachIndexed { index, option ->
            val style = if (index == 0) R.layout.button_big else R.layout.button_tonal
            addButton(binding.buttons, option.label, style) { tapped(question, option) }
        }
    }

    // ---- Answering ----

    private fun tapped(question: Question, option: Option) {
        when (option.id) {
            Opt.OTHER -> {
                choosing = true
                draw(question)
            }
            // The next screen lists chores, so it waits for the phone to be unlocked.
            Opt.NOT_THIS -> unlocked { answer(question, option.id) }
            else -> answer(question, option.id)
        }
    }

    private fun answerTyped(question: Question) {
        val text = binding.typed.text.toString().trim()
        if (text.isEmpty()) {
            toast(getString(R.string.type_something_first))
            return
        }
        answer(question, Opt.OTHER, text = text)
    }

    private fun answer(
        question: Question,
        option: String,
        taskGid: String? = null,
        subtask: String? = null,
        text: String? = null
    ) {
        binding.typed.text?.clear()
        if (example() != null) {
            val label = question.options.firstOrNull { it.id == option }?.label ?: option
            toast(getString(R.string.example_answer, label))
            finish()
            return
        }
        nudge.answer(question.id, option, taskGid, subtask, text)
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
