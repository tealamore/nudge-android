package com.tealamore.nudge.assistant

import com.tealamore.nudge.breaks.BreakState
import com.tealamore.nudge.contract.Alert
import com.tealamore.nudge.contract.Time
import com.tealamore.nudge.contract.Update
import kotlinx.serialization.Serializable
import java.io.File
import java.security.MessageDigest
import java.time.Duration
import java.time.Instant

/** A build the assistant has for this app, once everything it says about it makes sense. */
data class Offer(val version: Int, val sha256: String, val size: Long) {
    /** Whether [build] is exactly what was offered. */
    fun isIn(build: File): Boolean {
        if (build.length() != size) return false
        val digest = MessageDigest.getInstance("SHA-256")
        build.inputStream().use { from ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = from.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) } == sha256
    }

    companion object {
        private val SHA_256 = Regex("[0-9a-f]{64}")
        private const val LARGEST = 200L * 1024 * 1024

        /** Null when there's nothing newer than [have]. An update never goes back to an older version. */
        fun of(update: Update, have: Int): Offer? {
            val version = update.version?.takeIf { it > have } ?: return null
            val sha256 = update.sha256?.lowercase()?.takeIf { it.matches(SHA_256) } ?: return null
            val size = update.size?.takeIf { it in 1..LARGEST } ?: return null
            return Offer(version, sha256, size)
        }
    }
}

/** What the app remembers about updating itself. */
@Serializable
data class UpdateState(
    val checkedAt: Time? = null,
    /** The last version it tried to install, and when. */
    val tried: Int? = null,
    val triedAt: Time? = null,
    /** Android or a check turned that version down. */
    val refused: Boolean = false
)

/** When to look for an update and when to install one. Installing stops the app for a moment. */
object UpdateRules {

    /** Opening the app looks again, but not each time you come back to it. */
    fun mayCheck(state: UpdateState, now: Instant) = isOver(state.checkedAt, BETWEEN_CHECKS, now)

    /** One try a day for each version, so a build that can't be installed doesn't keep asking. */
    fun mayTry(state: UpdateState, version: Int, now: Instant) =
        state.tried != version || isOver(state.triedAt, BETWEEN_TRIES, now)

    /** Never while it rings, or shortly before it will. */
    fun isQuiet(breaks: BreakState, assistant: AssistantState, now: Instant): Boolean {
        val ringing = (listOfNotNull(breaks.question) + assistant.questions).any { it.alert == Alert.RING }
        val soon = listOfNotNull(breaks.session?.ringAt, assistant.session?.ringAt)
            .any { it > now - BEFORE_A_RING && it < now + BEFORE_A_RING }
        return !ringing && !soon
    }

    /** A clock that was set back counts as over, or it could wait for years. */
    private fun isOver(since: Instant?, wait: Duration, now: Instant) =
        since == null || since > now || since + wait <= now

    private val BETWEEN_CHECKS: Duration = Duration.ofHours(1)
    private val BETWEEN_TRIES: Duration = Duration.ofHours(23)
    private val BEFORE_A_RING: Duration = Duration.ofMinutes(15)
}
