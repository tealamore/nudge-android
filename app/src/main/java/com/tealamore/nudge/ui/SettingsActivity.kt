package com.tealamore.nudge.ui

import android.os.Bundle
import android.widget.EditText
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.annotation.StringRes
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.isVisible
import com.google.android.material.button.MaterialButton
import com.tealamore.nudge.NudgeApp
import com.tealamore.nudge.R
import com.tealamore.nudge.breaks.BreakSettings
import com.tealamore.nudge.data.AppSettings
import com.tealamore.nudge.databinding.ActivitySettingsBinding
import com.tealamore.nudge.databinding.ItemNumberBinding
import com.tealamore.nudge.phone.Notifications

/** Every number the break timer uses, the lock screen switch, and an example of each question. */
class SettingsActivity : AppCompatActivity() {

    private lateinit var binding: ActivitySettingsBinding
    private val fields = mutableMapOf<NumberSetting, EditText>()

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        binding = ActivitySettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.root.padForSystemBars()

        val settings = NudgeApp.nudge(this).settings
        NumberSetting.entries.forEach { number ->
            val row = ItemNumberBinding.inflate(layoutInflater, binding.numbers, true)
            row.label.setText(number.label)
            row.value.contentDescription = getString(number.label)
            row.value.setText(number.get(settings.breaks).toString())
            // The rows share one layout, so each would otherwise restore the last one's number.
            row.value.isSaveEnabled = false
            fields[number] = row.value
        }
        binding.showOnLockScreen.isChecked = settings.showOnLockScreen
        binding.lockScreenNote.isVisible = Notifications.phoneShowsThemLocked(this)
        Examples.names.forEach { (kind, name) ->
            val button = layoutInflater.inflate(R.layout.button_tonal, binding.examples, false) as MaterialButton
            button.setText(name)
            button.setOnClickListener { startActivity(QuestionActivity.example(this, kind)) }
            binding.examples.addView(button)
        }
        binding.save.setOnClickListener { save() }
    }

    private fun save() {
        val nudge = NudgeApp.nudge(this)
        var breaks = nudge.settings.breaks
        for ((number, field) in fields) {
            val value = field.text.toString().toIntOrNull()
            if (value == null || value !in number.range) {
                field.error = getString(R.string.not_a_number, number.range.first, number.range.last)
                field.requestFocus()
                return
            }
            breaks = number.set(breaks, value)
        }
        nudge.saveSettings(AppSettings(breaks, binding.showOnLockScreen.isChecked))
        Toast.makeText(this, R.string.saved, Toast.LENGTH_SHORT).show()
        finish()
    }
}

private enum class NumberSetting(
    @StringRes val label: Int,
    val range: IntRange,
    val get: (BreakSettings) -> Int,
    val set: (BreakSettings, Int) -> BreakSettings
) {
    SHORT(R.string.set_short, 1..1440, { it.shortPlayMinutes }, { s, n -> s.copy(shortPlayMinutes = n) }),
    LONG(R.string.set_long, 1..1440, { it.longPlayMinutes }, { s, n -> s.copy(longPlayMinutes = n) }),
    CHECK_IN(R.string.set_check_in, 1..1440, { it.checkInMinutes }, { s, n -> s.copy(checkInMinutes = n) }),
    HEADS_UP(R.string.set_heads_up, 1..1440, { it.headsUpMinutes }, { s, n -> s.copy(headsUpMinutes = n) }),
    SNOOZE_1(R.string.set_snooze_1, 1..1440, { it.firstSnoozeMinutes }, { s, n -> s.copy(firstSnoozeMinutes = n) }),
    SNOOZE_2(R.string.set_snooze_2, 1..1440, { it.secondSnoozeMinutes }, { s, n -> s.copy(secondSnoozeMinutes = n) }),
    RING(R.string.set_ring, 1..30, { it.longestRingMinutes }, { s, n -> s.copy(longestRingMinutes = n) }),
    RING_AGAIN(R.string.set_ring_again, 1..1440, { it.ringAgainMinutes }, { s, n -> s.copy(ringAgainMinutes = n) }),
    HUNGRY(R.string.set_hungry, 1..1440, { it.hungryMinutes }, { s, n -> s.copy(hungryMinutes = n) }),
    FORGOTTEN(R.string.set_forgotten, 1..1440, { it.forgottenChoreMinutes }, { s, n -> s.copy(forgottenChoreMinutes = n) }),
    SAME_SESSION(R.string.set_same_session, 1..1440, { it.sameSessionMinutes }, { s, n -> s.copy(sameSessionMinutes = n) }),
    TINY(R.string.set_tiny, 1..1440, { it.tinyTaskMinutes }, { s, n -> s.copy(tinyTaskMinutes = n) }),
    DAY_START(R.string.set_day_start, 0..23, { it.dayStartHour }, { s, n -> s.copy(dayStartHour = n) })
}
