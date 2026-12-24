package com.tealamore.nudge.ui

import android.Manifest
import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import com.tealamore.nudge.NudgeApp
import com.tealamore.nudge.contract.Kind
import com.tealamore.nudge.contract.Opt
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowLooper
import java.io.File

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
    fun ringAtNight() {
        ActivityScenario.launch<QuestionActivity>(QuestionActivity.example(app, Kind.TIME_UP)).use { it.save("ring-night") }
    }

    @Test
    fun mainScreen() {
        ActivityScenario.launch(MainActivity::class.java).use { it.save("main-idle") }
        app.nudge.startPlaying()
        app.nudge.answer(app.nudge.state.value.question!!.id, "60")
        app.nudge.answer(app.nudge.state.value.question!!.id, Opt.TASK, taskGid = app.nudge.openChores().first().id)
        ActivityScenario.launch(MainActivity::class.java).use { it.save("main-planned") }
    }

    @Test
    fun settings() {
        ActivityScenario.launch(SettingsActivity::class.java).use { it.save("settings") }
    }

    private fun <A : Activity> ActivityScenario<A>.save(name: String) {
        onActivity { activity ->
            ShadowLooper.idleMainLooper()
            val view = activity.window.decorView
            val picture = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
            view.draw(Canvas(picture))
            val file = File("build/screenshots/$name.png").apply { parentFile?.mkdirs() }
            file.outputStream().use { picture.compress(Bitmap.CompressFormat.PNG, 90, it) }
        }
    }
}
