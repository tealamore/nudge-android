package com.tealamore.nudge.ui

import android.os.Bundle
import android.view.WindowManager
import android.widget.EditText
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.annotation.StringRes
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.isVisible
import com.google.android.material.button.MaterialButton
import com.tealamore.nudge.NudgeApp
import com.tealamore.nudge.R
import com.tealamore.nudge.assistant.Address
import com.tealamore.nudge.assistant.KeyVault
import com.tealamore.nudge.breaks.BreakSettings
import com.tealamore.nudge.data.AppSettings
import com.tealamore.nudge.databinding.ActivitySettingsBinding
import com.tealamore.nudge.databinding.ItemNumberBinding
import com.tealamore.nudge.phone.Nudge
import com.tealamore.nudge.phone.Notifications

/** The assistant's address and key, every number the break timer uses, and an example of each question. */
class SettingsActivity : AppCompatActivity() {

    private lateinit var binding: ActivitySettingsBinding
    private val fields = mutableMapOf<NumberSetting, EditText>()

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        // The key is typed here, so keep this screen out of screenshots and the recent apps view.
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        binding = ActivitySettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.root.padForSystemBars()

        val nudge = NudgeApp.nudge(this)
        val settings = nudge.settings
        binding.address.setText(settings.assistantAddress)
        // The saved key is never shown again, only that there is one.
        if (nudge.hasKey) binding.keyLayout.setHint(R.string.key_saved)
        binding.key.isSaveEnabled = false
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
        val address = binding.address.text.toString().trim()
        val key = binding.key.text.toString().trim()
        if (!checkConnection(address, key, nudge.hasKey)) return
        nudge.saveSettings(
            AppSettings(breaks, binding.showOnLockScreen.isChecked, address),
            newKey = key.takeIf { it.isNotEmpty() }
        )
        Toast.makeText(this, R.string.saved, Toast.LENGTH_SHORT).show()
        finish()
    }

    private fun checkConnection(address: String, key: String, hasKey: Boolean): Boolean {
        binding.addressLayout.error = null
        binding.keyLayout.error = null
        if (address.isEmpty()) return true
        when (Nudge.parseAddress(address)) {
            is Address.Good -> Unit
            Address.NotAnAddress -> binding.addressLayout.error = getString(R.string.address_wrong)
            Address.NotPrivate -> binding.addressLayout.error = getString(R.string.address_not_private)
        }
        if (key.isEmpty() && !hasKey) binding.keyLayout.error = getString(R.string.key_missing)
        if (key.isNotEmpty() && !KeyVault.looksRight(key)) binding.keyLayout.error = getString(R.string.key_wrong)
        if (binding.addressLayout.error != null) binding.address.requestFocus()
        else if (binding.keyLayout.error != null) binding.key.requestFocus()
        return binding.addressLayout.error == null && binding.keyLayout.error == null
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
