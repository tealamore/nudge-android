package com.tealamore.nudge.ui

import android.Manifest
import android.content.Intent
import android.os.Bundle
import android.text.format.DateFormat
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.tealamore.nudge.NudgeApp
import com.tealamore.nudge.R
import com.tealamore.nudge.assistant.AssistantState
import com.tealamore.nudge.assistant.Link
import com.tealamore.nudge.breaks.BreakState
import com.tealamore.nudge.breaks.Chore
import com.tealamore.nudge.databinding.ActivityMainBinding
import com.tealamore.nudge.databinding.ItemChoreBinding
import com.tealamore.nudge.databinding.ItemProblemBinding
import com.tealamore.nudge.phone.Notifications
import com.tealamore.nudge.phone.Nudge
import com.tealamore.nudge.phone.Problem
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import java.time.Instant
import java.util.Date

/** What's planned, the chores, and the one button that starts or stops it all. */
class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private val nudge: Nudge by lazy { NudgeApp.nudge(this) }

    private val askToNotify = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        showProblems()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.root.padForSystemBars()

        binding.toolbar.setOnMenuItemClickListener {
            startActivity(Intent(this, SettingsActivity::class.java))
            true
        }
        binding.addChore.setOnClickListener { addChore() }
        binding.choreMinutes.setOnEditorActionListener { _, _, _ -> addChore(); true }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                combine(nudge.state, nudge.assistant.state, ::Pair).collect { (own, assistant) ->
                    show(own)
                    showAsking(assistant)
                    showLink(assistant)
                }
            }
        }
        if (savedInstanceState == null && !Notifications.mayNotify(this)) {
            askToNotify.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    override fun onResume() {
        super.onResume()
        nudge.refresh()
        nudge.sync()
        showProblems()
    }

    private fun showLink(assistant: AssistantState) {
        val saved = assistant.unsent.size
        val message = when (assistant.link) {
            Link.UNREACHABLE ->
                if (saved == 0) getString(R.string.link_unreachable)
                else resources.getQuantityString(R.plurals.link_unreachable_saved, saved, saved)
            Link.KEY_REFUSED -> getString(R.string.link_key_refused)
            Link.OK -> getString(R.string.link_ok)
            Link.NOT_SET_UP, Link.UNKNOWN -> null
        }
        binding.link.isVisible = message != null
        binding.link.text = message
    }

    private fun show(state: BreakState) {
        val question = state.question
        val session = state.session
        val ringAt = session?.ringAt
        binding.status.text = when {
            question != null -> question.text
            ringAt != null && session.chore != null ->
                getString(R.string.next_break_for, clock(ringAt), session.chore.name)
            ringAt != null -> getString(R.string.next_break, clock(ringAt))
            else -> state.note ?: getString(R.string.nothing_planned)
        }
        binding.mainButton.setText(
            when {
                question != null -> R.string.answer
                session != null -> R.string.stopped_playing
                else -> R.string.start_playing
            }
        )
        binding.mainButton.setOnClickListener {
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

    private fun showAsking(assistant: AssistantState) {
        binding.asking.removeAllViews()
        listOfNotNull(assistant.question).forEach { question ->
            val row = ItemChoreBinding.inflate(layoutInflater, binding.asking, true)
            row.name.text = question.text
            row.remove.setText(R.string.answer)
            row.remove.contentDescription = getString(R.string.answer_question, question.text)
            row.remove.setOnClickListener { openQuestion(question.id) }
        }
    }

    private fun openQuestion(id: String) = startActivity(QuestionActivity.intent(this, id))

    private fun showChores(chores: List<Chore>) {
        val open = nudge.openChores().map { it.id }
        binding.noChores.isVisible = chores.isEmpty()
        binding.chores.removeAllViews()
        // In the order they'd be suggested, then the ones that are done or put off.
        chores.sortedBy { chore -> open.indexOf(chore.id).let { if (it < 0) Int.MAX_VALUE else it } }.forEach { chore ->
            val row = ItemChoreBinding.inflate(layoutInflater, binding.chores, true)
            val name = chore.minutes?.let { getString(R.string.chore_with_minutes, chore.name, it) } ?: chore.name
            row.name.text = if (chore.id in open) name else getString(R.string.chore_back_later, name)
            row.name.isEnabled = chore.id in open
            row.remove.text = "✕"
            row.remove.contentDescription = getString(R.string.remove_chore, chore.name)
            row.remove.setOnClickListener { nudge.removeChore(chore.id) }
        }
    }

    private fun addChore() {
        val name = binding.choreName.text.toString()
        if (name.isBlank()) return
        nudge.addChore(name, binding.choreMinutes.text.toString().toIntOrNull())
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
