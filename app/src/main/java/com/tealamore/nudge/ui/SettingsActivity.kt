package com.tealamore.nudge.ui

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.view.WindowManager
import android.widget.EditText
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.tealamore.nudge.NudgeApp
import com.tealamore.nudge.R
import com.tealamore.nudge.assistant.Address
import com.tealamore.nudge.assistant.KeyVault
import com.tealamore.nudge.breaks.BreakSettings
import com.tealamore.nudge.data.AppSettings
import com.tealamore.nudge.databinding.ActivitySettingsBinding
import com.tealamore.nudge.databinding.ItemNumberBinding
import com.tealamore.nudge.phone.HomeState
import com.tealamore.nudge.phone.Nudge
import com.tealamore.nudge.phone.Notifications
import com.tealamore.nudge.phone.RideState
import kotlinx.coroutines.launch

/** The assistant's address and key, where home is, the car, every number the break timer uses, and an example of each question. */
class SettingsActivity : AppCompatActivity() {

    private lateinit var binding: ActivitySettingsBinding
    private val fields = mutableMapOf<NumberSetting, EditText>()

    /** Android lets an app ask for "all the time" only once it has the location while you use the app. */
    private val askWhileInUse = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { granted ->
        if (granted[Manifest.permission.ACCESS_FINE_LOCATION] == true) {
            askAllTheTime.launch(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
        } else notAllowed(R.string.home_not_allowed)
    }
    private val askAllTheTime = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) setHome() else notAllowed(R.string.home_not_allowed)
    }

    private val askForMotion = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) noticeRides() else notAllowed(R.string.ride_not_allowed)
    }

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
        binding.setHome.setOnClickListener { if (nudge.home.allowed) setHome() else askForLocation() }
        binding.forgetHome.setOnClickListener {
            binding.forgetHome.isEnabled = false
            lifecycleScope.launch {
                nudge.forgetHome().join()
                binding.forgetHome.isEnabled = true
            }
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) { nudge.home.state.collect(::showHome) }
        }
        binding.noticeRides.setOnClickListener {
            when {
                nudge.ride.state.value.isOn -> nudge.forgetRides()
                nudge.ride.allowed -> noticeRides()
                else -> askForMotion.launch(Manifest.permission.ACTIVITY_RECOGNITION)
            }
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) { nudge.ride.state.collect(::showRide) }
        }
    }

    private fun showHome(home: HomeState) {
        binding.homeStatus.setText(
            when {
                !home.isSet -> R.string.home_unset
                home.atHome == null -> R.string.home_unknown
                home.isOut -> R.string.home_out
                else -> R.string.home_in
            }
        )
        binding.setHome.setText(if (home.isSet) R.string.home_move else R.string.home_set)
        binding.forgetHome.isVisible = home.isSet
    }

    private fun askForLocation() {
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.home_ask_title)
            .setMessage(R.string.home_ask)
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.next) { _, _ ->
                // Android wants both named, and then lets you choose.
                askWhileInUse.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION))
            }
            .show()
    }

    /** After a no or two Android doesn't ask any more, so this is the way that always works. */
    private fun notAllowed(@StringRes why: Int) {
        MaterialAlertDialogBuilder(this)
            .setMessage(why)
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.open_settings) { _, _ ->
                startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))
            }
            .show()
    }

    private fun setHome() {
        val nudge = NudgeApp.nudge(this)
        binding.setHome.isEnabled = false
        binding.homeStatus.setText(R.string.home_looking)
        lifecycleScope.launch {
            val found = nudge.setHome()
            binding.setHome.isEnabled = true
            showHome(nudge.home.state.value)
            if (!found) binding.homeStatus.setText(R.string.home_not_found)
        }
    }

    private fun showRide(ride: RideState) {
        binding.rideStatus.setText(if (ride.riding) R.string.ride_now else if (ride.isOn) R.string.ride_on else R.string.ride_off)
        binding.noticeRides.setText(if (ride.isOn) R.string.ride_turn_off else R.string.ride_turn_on)
    }

    private fun noticeRides() {
        binding.noticeRides.isEnabled = false
        lifecycleScope.launch {
            val on = NudgeApp.nudge(this@SettingsActivity).noticeRides()
            binding.noticeRides.isEnabled = true
            if (!on) binding.rideStatus.setText(R.string.ride_not_on)
        }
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
