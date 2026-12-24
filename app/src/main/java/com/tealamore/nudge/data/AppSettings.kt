package com.tealamore.nudge.data

import com.tealamore.nudge.breaks.BreakSettings
import kotlinx.serialization.Serializable

@Serializable
data class AppSettings(
    val breaks: BreakSettings = BreakSettings(),
    /** Off means the ring screen says "Time for a break" until the phone is unlocked. */
    val showOnLockScreen: Boolean = false
)
