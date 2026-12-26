package com.tealamore.nudge.phone

import com.tealamore.nudge.assistant.HomeNews
import com.tealamore.nudge.assistant.KeyVault
import com.tealamore.nudge.contract.Time
import com.tealamore.nudge.contract.Whereabouts
import com.tealamore.nudge.data.JsonFile
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import java.time.Duration
import java.time.Instant

/** Whether you're home, and nothing about where that is. */
@Serializable
data class HomeState(
    /** You've said where home is. */
    val isSet: Boolean = false,
    /** Null when the phone can't tell. */
    val atHome: Boolean? = null,
    /** Since when. Null until there's something to tell. */
    val since: Time? = null,
    /** When Android last made sure of it. */
    val checkedAt: Time? = null
) {
    val isOut get() = atHome == false
}

/** A spot on the map. It never says which one, so it can't end up in a log. */
class Place(val latitude: Double, val longitude: Double) {
    override fun toString() = "a place"
}

/** Android's watch on the way around home. */
interface Fence {
    /** Whether you allow the app to know where the phone is, also while it's closed. */
    val allowed: Boolean

    /** Where the phone is now, or null when it can't tell well enough. Blocks. */
    fun here(): Place?

    /** Says through [FenceReceiver] whether you're home: once now, and from then on when you leave or come back. */
    fun watch(home: Place, onFailure: () -> Unit)

    fun stop()
}

/**
 * Works out whether you're home. Where home is stays on this phone, sealed like the assistant's key.
 * It's never shown, logged or sent.
 */
class Home(
    private val saved: JsonFile<HomeState>,
    private val vault: () -> KeyVault,
    private val fence: () -> Fence,
    private val now: () -> Instant,
    private val onChange: () -> Unit
) {
    private val _state = MutableStateFlow(saved.read())
    val state: StateFlow<HomeState> = _state.asStateFlow()

    val allowed get() = fence().allowed

    /** What the assistant hears. */
    val news: HomeNews?
        get() = state.value.run { since?.let { HomeNews(Whereabouts(atHome, it), checkedAt ?: it) } }

    /** You're home now. Returns whether the phone could tell where that is. Blocks. */
    fun setHere(): Boolean {
        val here = fence().here() ?: return false
        vault().save("${here.latitude},${here.longitude}")
        change { HomeState(isSet = true, atHome = true, since = now(), checkedAt = now()) }
        check()
        return true
    }

    fun forget() {
        fence().stop()
        vault().save(null)
        change { HomeState(since = now()) }
    }

    /**
     * Asks Android again. It forgets the watch in a restart, and when location is turned off for a
     * while, and doesn't say so.
     */
    fun check() {
        if (!state.value.isSet) return
        val home = place() ?: return forget()   // the phone can't open it any more, so it has to be set again
        if (fence().allowed) fence().watch(home) { heard(null) } else heard(null)
    }

    /** When you open the app, if it's been a while or the phone couldn't tell. */
    fun checkIfOld() {
        val checkedAt = state.value.checkedAt
        if (state.value.atHome == null || checkedAt == null || Duration.between(checkedAt, now()) > OLD) check()
    }

    /** Android says that you're home, or out, or that it can't tell any more. */
    fun heard(atHome: Boolean?) {
        if (!state.value.isSet) return
        change { it.copy(atHome = atHome, since = if (it.atHome == atHome) it.since else now(), checkedAt = now()) }
    }

    private fun place(): Place? {
        val numbers = vault().read()?.split(",")?.mapNotNull { it.toDoubleOrNull() }
        return if (numbers?.size == 2) Place(numbers[0], numbers[1]) else null
    }

    @Synchronized
    private fun change(edit: (HomeState) -> HomeState) {
        val after = edit(_state.value)
        saved.write(after)
        _state.value = after
        onChange()
    }

    private companion object {
        val OLD: Duration = Duration.ofMinutes(30)
    }
}
