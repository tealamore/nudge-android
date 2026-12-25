package com.tealamore.nudge.ui

import android.app.TimePickerDialog
import android.os.Bundle
import android.text.format.DateFormat
import android.text.format.DateUtils
import android.widget.RadioButton
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.children
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import com.google.android.material.button.MaterialButton
import com.tealamore.nudge.NudgeApp
import com.tealamore.nudge.R
import com.tealamore.nudge.assistant.AssistantClient
import com.tealamore.nudge.contract.HouseStatus
import com.tealamore.nudge.contract.PartVersion
import com.tealamore.nudge.contract.Question
import com.tealamore.nudge.contract.QuietHours
import com.tealamore.nudge.contract.RestRequest
import com.tealamore.nudge.contract.SettingsRequest
import com.tealamore.nudge.databinding.ActivityHouseBinding
import com.tealamore.nudge.databinding.ItemMessageBinding
import com.tealamore.nudge.phone.Nudge
import com.tealamore.nudge.phone.Outcome
import com.tealamore.nudge.phone.Updater
import kotlinx.coroutines.launch
import java.time.Duration
import java.time.Instant
import java.time.LocalTime
import java.time.format.DateTimeParseException
import java.util.Date

/**
 * The assistant's own switches: rest, quiet hours, who decides on nudges, how it's doing, and the
 * last 50 messages. Everything here is the assistant's to keep, so it's read again each time.
 */
class HouseActivity : AppCompatActivity() {

    private lateinit var binding: ActivityHouseBinding
    private val nudge: Nudge by lazy { NudgeApp.nudge(this) }
    private var status: HouseStatus? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        binding = ActivityHouseBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.root.padForSystemBars()

        rest(R.string.rest_1_hour, RestRequest(minutes = 60))
        rest(R.string.rest_2_hours, RestRequest(minutes = 120))
        rest(R.string.rest_tonight, RestRequest(tonight = true))
        rest(R.string.rest_end, RestRequest(minutes = 0))
        binding.quietStart.setOnClickListener { pickQuiet(start = true) }
        binding.quietEnd.setOnClickListener { pickQuiet(start = false) }
        binding.engines.children.forEach { button ->
            button.setOnClickListener { change(SettingsRequest(nudgeEngine = it.tag as String)) }
        }
        binding.copyAsana.setOnClickListener {
            now({ it.copyAsana() }) { reply ->
                toast(getString(if (reply.status == "ok") R.string.asana_copied else R.string.asana_failed))
                load()
            }
        }
        binding.pauseUpdates.setOnClickListener {
            change(SettingsRequest(updates = if (binding.pauseUpdates.isChecked) Updater.PAUSED else Updater.ON))
        }
        showStatus(null)
        load()
    }

    private fun load() {
        now({ it.status() }) { status ->
            showStatus(status)
            now({ it.recentQuestions() }, ::showMessages)
        }
    }

    private fun rest(label: Int, request: RestRequest) {
        val button = layoutInflater.inflate(R.layout.button_tonal, binding.restButtons, false) as MaterialButton
        button.setText(label)
        button.setOnClickListener {
            now({ it.rest(request) }) { reply -> showRest(reply.restUntil) }
        }
        binding.restButtons.addView(button)
    }

    private fun showRest(until: Instant?) {
        binding.restNow.text = until?.takeIf { it > Instant.now() }?.let { getString(R.string.resting_until, clock(it)) }
            ?: getString(R.string.not_resting)
        binding.restButtons.children.last().isVisible = until != null
    }

    private fun pickQuiet(start: Boolean) {
        val hours = status?.quietHours ?: return
        val old = time(if (start) hours.start else hours.end) ?: return
        TimePickerDialog(this, { _, hour, minute ->
            val picked = "%02d:%02d".format(java.util.Locale.ROOT, hour, minute)
            change(SettingsRequest(quietHours = if (start) hours.copy(start = picked) else hours.copy(end = picked)))
        }, old.hour, old.minute, DateFormat.is24HourFormat(this)).show()
    }

    private fun change(request: SettingsRequest) = now({ it.change(request) }, ::showStatus)

    private fun showStatus(new: HouseStatus?) {
        status = new ?: status
        val now = status
        val reachedAt = nudge.assistant.state.value.reachedAt
        binding.reached.text = reachedAt?.let {
            if (Duration.between(it, Instant.now()) < Duration.ofMinutes(1)) getString(R.string.reached_now)
            else getString(R.string.last_reached, DateUtils.getRelativeTimeSpanString(it.toEpochMilli()))
        } ?: getString(R.string.never_reached)
        listOf(binding.quietStart, binding.quietEnd).forEach { it.isEnabled = now != null }
        binding.engines.children.forEach { it.isEnabled = now != null }
        showRest(now?.restUntil)
        showUpdates(now)
        if (now == null) return
        binding.quietStart.text = getString(R.string.quiet_from, wallClock(now.quietHours.start))
        binding.quietEnd.text = getString(R.string.quiet_until, wallClock(now.quietHours.end))
        // Shows what the assistant has, also when it turned a change down.
        binding.engines.children.forEach { (it as RadioButton).isChecked = it.tag == now.nudgeEngine }
        binding.status.text = listOfNotNull(
            getString(R.string.status_nudges, now.nudgesToday, now.nudgeCap),
            getString(R.string.status_quiet).takeIf { now.quietNow },
            if (!now.asana.on) getString(R.string.status_asana_off)
            else now.asana.lastSync?.let { getString(R.string.status_asana, day(it)) } ?: getString(R.string.status_asana_never),
            resources.getQuantityString(R.plurals.status_failures, now.asana.failures, now.asana.failures)
                .takeIf { now.asana.failures > 0 },
            now.weatherUpdatedAt?.let { getString(R.string.status_weather, day(it)) },
            when (now.pushes) {
                "on" -> getString(R.string.status_pushes_on).takeIf { nudge.hasPushes }
                "off" -> getString(R.string.status_pushes_off)
                "refused" -> getString(R.string.status_pushes_refused)
                else -> null
            }
        ).joinToString("\n")
    }

    private fun showUpdates(status: HouseStatus?) {
        // Shows what the assistant has, like the switches above.
        binding.pauseUpdates.isEnabled = status?.updates != null
        binding.pauseUpdates.isChecked = status?.updates == Updater.PAUSED
        binding.versions.text = versions(status?.versions.orEmpty()).joinToString("\n")
    }

    /** This app comes first, then each part on the PC. */
    private fun versions(parts: List<PartVersion>): List<String> = buildList {
        val build = (application as NudgeApp).buildNumber
        add(if (build == Updater.TEST_COPY) getString(R.string.this_app_test) else getString(R.string.this_app, build))
        if (nudge.updater.refused) add(getString(R.string.update_refused))
        parts.filter { it.part == "assistant" }.forEach { add(showVersion(getString(R.string.part_assistant), it)) }
        parts.filter { it.part == "watcher" }.forEach { add(showVersion(getString(R.string.part_watcher), it)) }
        parts.filter { it.part == "addon" }.forEach { add(showVersion(getString(R.string.part_addon), it)) }
    }

    private fun showVersion(name: String, has: PartVersion): String = when {
        has.version == 0 -> getString(R.string.part_by_hand, name)
        has.part == "watcher" && has.device != null -> getString(R.string.part_version_on, name, has.device, has.version)
        else -> getString(R.string.part_version, name, has.version)
    }

    private fun showMessages(questions: List<Question>) {
        binding.messages.removeAllViews()
        questions.forEach { question ->
            val row = ItemMessageBinding.inflate(layoutInflater, binding.messages, true)
            row.text.text = question.text
            row.sentAt.text = question.createdAt?.let(::day)
            row.sentAt.isVisible = question.createdAt != null
        }
    }

    private fun <T> now(call: (AssistantClient) -> T, done: (T) -> Unit) {
        lifecycleScope.launch {
            when (val outcome = nudge.callNow(call = call)) {
                is Outcome.Done -> done(outcome.value)
                is Outcome.Failed -> {
                    toast(getString(outcome.why))
                    showStatus(null)
                }
            }
        }
    }

    private fun toast(text: String) = Toast.makeText(this, text, Toast.LENGTH_LONG).show()

    private fun clock(at: Instant): String = DateFormat.getTimeFormat(this).format(Date.from(at))

    /** Quiet hours are clock times at home, so they aren't moved to the phone's time zone. */
    private fun wallClock(text: String): String {
        val time = time(text) ?: return text
        val pattern = if (DateFormat.is24HourFormat(this)) "HH:mm" else "h:mm a"
        return java.time.format.DateTimeFormatter.ofPattern(pattern).format(time)
    }

    private fun time(text: String): LocalTime? = try {
        LocalTime.parse(text)
    } catch (e: DateTimeParseException) {
        null
    }
}
