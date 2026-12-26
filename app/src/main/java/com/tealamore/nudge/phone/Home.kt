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
import kotlin.math.cos
import kotlin.math.hypot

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

    /** Good to a meter or so at the few hundred that matter here. */
    fun metersTo(other: Place): Double {
        val north = Math.toRadians(other.latitude - latitude)
        val east = Math.toRadians(Math.IEEEremainder(other.longitude - longitude, 360.0)) *
            cos(Math.toRadians((latitude + other.latitude) / 2))
        return EARTH_RADIUS * hypot(north, east)
    }

    private companion object {
        const val EARTH_RADIUS = 6_371_000.0
    }
}

/** Android's watch on the way around home. */
interface Fence {
    /** Whether you allow the app to know where the phone is, also while it's closed. */
    val allowed: Boolean

    /** Where the phone is, or was at most [ago], or null when it can't tell well enough. Blocks. */
    fun here(ago: Duration = NOW): Place?

    /**
     * Says through [FenceReceiver] whether you're home: once now, and from then on when you leave or
     * come back. Returns false when nothing can watch. Blocks.
     */
    fun watch(home: Place): Boolean

    fun stop()

    companion object {
        val NOW: Duration = Duration.ofSeconds(30)
    }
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
        synchronized(checking) {
            val here = fence().here() ?: return false
            vault().save("${here.latitude},${here.longitude}")
            change { HomeState(isSet = true, atHome = true, since = now(), checkedAt = now()) }
            watch(here)
            return true
        }
    }

    /** Waits for a check that's under way, so that it can't start a watch after this. Blocks. */
    fun forget() {
        synchronized(checking) {
            fence().stop()
            vault().save(null)
            change { HomeState(since = now()) }
        }
    }

    /**
     * Watches again, because Android forgets it in a restart, and when location is turned off for a
     * while, and doesn't say so. It also looks where the phone is now: an "out" that's only repeated
     * would hide what's done at home for good. When it can't tell, nothing is said again. Blocks.
     */
    fun check() {
        synchronized(checking) {
            if (!state.value.isSet) return
            val home = place() ?: return forget()   // the phone can't open it any more, so it has to be set again
            // In the background Android rarely looks anew. Then a place from a while ago is good enough.
            if (watch(home) && !look(home, Fence.NOW)) look(home, RECENT)
        }
    }

    /**
     * Goes by where the phone was at most [ago], but not by a place from before anyone last said whether you're home.
     * Returns whether there's no need to look further back. Blocks.
     */
    private fun look(home: Place, ago: Duration): Boolean {
        val since = state.value.since
        val atHome = near(home, minOf(ago, quiet()))
        // It can take a while. If Android's watch, or you, said meanwhile that you left or came back, that's newer.
        if (atHome != null) heard(atHome) { it.since == since }
        return atHome != null || quiet() <= ago
    }

    /** How long nobody has said whether you're home. */
    private fun quiet(): Duration =
        state.value.run { checkedAt ?: since }?.let { Duration.between(it, now()) }?.coerceAtLeast(Duration.ZERO) ?: RECENT

    /** When you open the app, if it's been a while or the phone couldn't tell. Blocks. */
    fun checkIfOld() {
        val checkedAt = state.value.checkedAt
        if (state.value.atHome == null || checkedAt == null || Duration.between(checkedAt, now()) > OLD) check()
    }

    /** You say you're home, and that counts. Returns whether the phone sees it too. Blocks. */
    fun correct(): Boolean {
        heard(true)
        return place()?.let { near(it, Fence.NOW) } == true
    }

    private fun watch(home: Place): Boolean =
        (fence().allowed && fence().watch(home)).also { if (!it) heard(null) }

    /** Whether the phone is at home now, or null when it's hard to say. */
    private fun near(home: Place, ago: Duration): Boolean? {
        val meters = fence().here(ago)?.metersTo(home) ?: return null
        return if (meters <= NEAR_METERS) true else if (meters >= FAR_METERS) false else null
    }

    /** Android says that you're home, or out, or that it can't tell any more. It only counts while [asLongAs] holds. */
    fun heard(atHome: Boolean?, asLongAs: (HomeState) -> Boolean = { true }) {
        if (!state.value.isSet) return
        change {
            if (!asLongAs(it)) it
            else it.copy(atHome = atHome, since = if (it.atHome == atHome) it.since else now(), checkedAt = now())
        }
    }

    private fun place(): Place? {
        val numbers = vault().read()?.split(",")?.mapNotNull { it.toDoubleOrNull() }
        return if (numbers?.size == 2) Place(numbers[0], numbers[1]) else null
    }

    @Synchronized
    private fun change(edit: (HomeState) -> HomeState) {
        val after = edit(_state.value)
        if (after == _state.value) return
        saved.write(after)
        _state.value = after
        onChange()
    }

    private val checking = Any()

    companion object {
        /** Smaller, and a phone that only sees Wi-Fi would think that you leave now and then. */
        const val NEAR_METERS = 150.0
        private const val FAR_METERS = 300.0
        private val OLD: Duration = Duration.ofMinutes(30)
        private val RECENT: Duration = Duration.ofMinutes(10)
    }
}
