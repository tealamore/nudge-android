package com.tealamore.nudge.data

import com.tealamore.nudge.breaks.BreakSettings
import kotlinx.serialization.Serializable

@Serializable
data class AppSettings(
    val breaks: BreakSettings = BreakSettings(),
    /** Off means a question says only "Time for a check-in" until the phone is unlocked. */
    val showOnLockScreen: Boolean = false,
    /** Empty until the app is connected. The key is kept apart, in [com.tealamore.nudge.assistant.KeyVault]. */
    val assistantAddress: String = ""
)
