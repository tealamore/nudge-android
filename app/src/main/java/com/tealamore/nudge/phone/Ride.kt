package com.tealamore.nudge.phone

import com.tealamore.nudge.contract.Riding
import com.tealamore.nudge.contract.Time
import com.tealamore.nudge.data.JsonFile
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import java.time.Duration
import java.time.Instant

@Serializable
data class RideState(
    val isOn: Boolean = false,
    /** Whether Android took the last request to watch. */
    val watched: Boolean = false,
    val riding: Boolean = false,
    /** Since when it is or isn't so. Null until the first ride. */
    val since: Time? = null,
    /** Questions that came up on the way and haven't been shown. */
    val held: Set<String> = emptySet()
)

/** Android's own sense of how you're moving. */
interface Motion {
    val allowed: Boolean

    /** From now on [MotionReceiver] hears when you get into a car and out of it. Returns false when nothing can watch. Blocks. */
    fun watch(): Boolean

    fun stop()
}

/**
 * Whether you're in a moving car, bus or train. A phone can't tell driving from riding along.
 *
 * Android can miss that you got out. So a ride is also over once you've been home for [AT_HOME], when you say so, and after
 * [LONGEST] in any case.
 */
class Ride(
    private val saved: JsonFile<RideState>,
    private val motion: () -> Motion,
    private val now: () -> Instant,
    /** Since when you're home, if you are. */
    private val homeSince: () -> Instant?,
    private val onChange: () -> Unit
) {
    private val _state = MutableStateFlow(saved.read())
    val state: StateFlow<RideState> = _state.asStateFlow()

    val allowed get() = motion().allowed

    val isRiding get() = endsAt?.let { now() < it } == true

    /** What the assistant hears. */
    val news: Riding?
        get() = state.value.run { since?.let { Riding(riding, it) } }

    /** When the ride is over if nobody says so before. */
    val endsAt: Instant?
        get() {
            val ride = state.value
            val since = ride.since?.takeIf { ride.riding } ?: return null
            return listOfNotNull(since + LONGEST, homeSince()?.takeIf { it > since }?.plus(AT_HOME)).min()
        }

    /** Returns whether Android can watch. Blocks. */
    fun turnOn(): Boolean {
        val watched = motion().allowed && motion().watch()
        if (watched) change { it.copy(isOn = true, watched = true) }
        return watched
    }

    /** Blocks. */
    fun turnOff() {
        motion().stop()
        change { RideState(riding = false, since = if (it.riding) now() else it.since, held = it.held) }
    }

    /** Android forgets the watch in a restart. It's left alone during a ride, or the end of that could be missed. Blocks. */
    fun check() {
        if (!state.value.isOn || isRiding) return
        val watched = motion().allowed && motion().watch()
        change { it.copy(watched = watched) }
    }

    /** When you open the app. Blocks. */
    fun checkIfLost() {
        if (!state.value.watched || !allowed) check()
    }

    /** Something from before the last word is old news. */
    fun heard(riding: Boolean, at: Instant) = change {
        val old = it.since != null && at < it.since
        if (!it.isOn || old || it.riding == riding || (riding && at + LONGEST <= now())) it else it.copy(riding = riding, since = at)
    }

    /** You say that it can ask, whatever the phone thinks. */
    fun stopped() = heard(false, now())

    /** Ends a ride whose time is up. */
    fun tick() {
        endsAt?.takeIf { it <= now() }?.let { heard(false, it) }
    }

    /** Whether this question has to wait until you've stopped. If so, it's in [takeHeld] then. */
    @Synchronized
    fun holds(questionId: String): Boolean {
        if (!isRiding) return false
        if (questionId !in state.value.held) write(state.value.copy(held = state.value.held + questionId))
        return true
    }

    @Synchronized
    fun takeHeld(): Set<String> = state.value.held.also { if (it.isNotEmpty()) write(state.value.copy(held = emptySet())) }

    private fun change(edit: (RideState) -> RideState) {
        val before = state.value
        val after = synchronized(this) { edit(state.value).also { if (it != state.value) write(it) } }
        if (after != before) onChange()
    }

    private fun write(after: RideState) {
        saved.write(after)
        _state.value = after
    }

    private companion object {
        val LONGEST: Duration = Duration.ofHours(4)
        val AT_HOME: Duration = Duration.ofMinutes(10)
    }
}
