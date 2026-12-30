package com.tealamore.nudge.phone

import android.content.Context
import android.os.SystemClock
import android.provider.Settings
import com.tealamore.nudge.contract.Riding
import com.tealamore.nudge.contract.Time
import com.tealamore.nudge.data.JsonFile
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import java.time.Duration
import java.time.Instant

/** A clock that nobody can set: how often the phone has started, and how long ago the last time was. */
@Serializable
data class Uptime(val start: Int, val millis: Long) {
    companion object {
        fun of(context: Context) =
            Uptime(Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, 0), SystemClock.elapsedRealtime())
    }
}

@Serializable
data class RideState(
    val isOn: Boolean = false,
    /** Whether Android took the last request to watch. */
    val watched: Boolean = false,
    val riding: Boolean = false,
    /** Since when it is or isn't so. Null until the first ride. */
    val since: Time? = null,
    /** The same moment in [Uptime], in case someone sets the clock. */
    val sinceUp: Uptime? = null,
    /** Which start of the phone it was when Android began to watch. */
    val watchedStart: Int? = null,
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
 * Android can miss that you got out. So a ride is also over once you've been home for [AT_HOME], when you say so, when you
 * take back the permission, and after [LONGEST] in any case.
 */
class Ride(
    private val saved: JsonFile<RideState>,
    private val motion: () -> Motion,
    private val now: () -> Instant,
    private val uptime: () -> Uptime,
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
        get() = state.value.onTime().run { since?.let { Riding(riding, it) } }

    /** When the ride is over if nobody says so before. */
    val endsAt: Instant?
        get() {
            val ride = state.value.onTime()
            val since = ride.since?.takeIf { ride.riding } ?: return null
            return listOfNotNull(since + LONGEST, homeSince()?.takeIf { it > since }?.plus(AT_HOME)).min()
        }

    /** Returns whether Android can watch. Blocks. */
    fun turnOn(): Boolean {
        val watched = motion().allowed && motion().watch()
        if (watched) change { it.copy(isOn = true, watched = true, watchedStart = uptime().start) }
        return watched
    }

    /** Blocks. */
    fun turnOff() {
        motion().stop()
        change { it.over().run { RideState(since = since, sinceUp = sinceUp, held = held) } }
    }

    /**
     * Android forgets the watch in a restart. One that still runs is left alone during a ride, or the end of that could be
     * missed. Blocks.
     */
    fun check() {
        val ride = state.value
        val start = uptime().start
        if (!ride.isOn || allowed && isRiding && ride.watched && ride.watchedStart == start) return
        val watched = allowed && motion().watch()
        change { it.copy(watched = watched, watchedStart = start) }
        tick()
    }

    /** When you open the app. Blocks. */
    fun checkIfLost() {
        if (!state.value.watched || !allowed) check()
    }

    /** Something from before the last word is old news. */
    fun heard(riding: Boolean, at: Instant) = change {
        val old = it.since != null && at < it.since
        if (!it.isOn || old || it.riding == riding || (riding && at + LONGEST <= now())) it else it.from(riding, at)
    }

    /** You say that it can ask, whatever the phone thinks. */
    fun stopped() = change { it.over() }

    /** Ends a ride whose time is up, or that nobody watches any more, and notices that the clock was set. */
    fun tick() = change {
        val end = endsAt
        if (end != null && end <= now()) it.from(false, end) else if (it.riding && !allowed) it.over() else it
    }

    private fun RideState.over() = if (riding) from(false, now()) else this

    private fun RideState.from(riding: Boolean, at: Instant): RideState {
        val up = uptime()
        return copy(riding = riding, since = at, sinceUp = up.copy(millis = up.millis - Duration.between(at, now()).toMillis()))
    }

    /** With [RideState.since] by the clock as it is now. After a restart all that's known is that it isn't in the future. */
    private fun RideState.onTime(): RideState {
        val since = since ?: return this
        val (up, now) = uptime() to now()
        val meant = if (sinceUp?.start == up.start) now - Duration.ofMillis(up.millis - sinceUp.millis) else minOf(since, now)
        return if (since <= now && Duration.between(since, meant).abs() < CLOCK_WAS_SET) this else from(riding, meant)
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
        val after = synchronized(this) { edit(state.value.onTime()).also { if (it != state.value) write(it) } }
        if (after != before) onChange()
    }

    private fun write(after: RideState) {
        saved.write(after)
        _state.value = after
    }

    private companion object {
        val LONGEST: Duration = Duration.ofHours(4)
        val AT_HOME: Duration = Duration.ofMinutes(10)
        val CLOCK_WAS_SET: Duration = Duration.ofSeconds(5)
    }
}
