package com.tealamore.nudge.ui

import android.Manifest
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import com.tealamore.nudge.NudgeApp
import com.tealamore.nudge.contract.Kind
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Draws each screen at the Pixel 7a's size into build/screenshots, to see a layout change without
 * a phone. Download them from the run on GitHub. Nothing is compared, so a new look can't fail it.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = PIXEL_7A)
class ScreenshotTest {

    private val app = ApplicationProvider.getApplicationContext<NudgeApp>()

    @Before
    fun setUp() {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        app.nudge.addChore("Laundry", 10)
        app.nudge.addChore("Take out the bins", 5)
        app.nudge.addChore("Mow the lawn", 45)
    }

    @Test
    fun questions() {
        Examples.names.keys.forEach { kind ->
            ActivityScenario.launch<QuestionActivity>(QuestionActivity.example(app, kind)).use { it.save("question-$kind") }
        }
    }

    @Test
    @Config(qualifiers = "+night")
    fun questionAtNight() {
        ActivityScenario.launch<QuestionActivity>(QuestionActivity.example(app, Kind.NUDGE)).use { it.save("question-night") }
    }

    @Test
    fun mainScreen() {
        ActivityScenario.launch(MainActivity::class.java).use { it.save("main-idle") }
        app.nudge.startPlaying()
        ActivityScenario.launch(MainActivity::class.java).use { it.save("main-playing") }
    }

    @Test
    fun settings() {
        ActivityScenario.launch(SettingsActivity::class.java).use { it.save("settings") }
    }
}
