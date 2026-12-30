package com.tealamore.nudge.ui

import android.Manifest
import android.app.KeyguardManager
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.core.view.children
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import com.google.android.material.textfield.TextInputLayout
import com.tealamore.nudge.NudgeApp
import com.tealamore.nudge.R
import com.tealamore.nudge.contract.Kind
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import org.robolectric.shadows.ShadowToast
import java.time.Duration
import java.time.Instant

/** Taps through the real screens. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = PIXEL_7A)
class ScreensTest {

    private val app = ApplicationProvider.getApplicationContext<NudgeApp>()
    private val nudge get() = app.nudge
    private var now = Instant.parse("2026-12-24T01:00:00Z")

    @Before
    fun setUp() {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        app.now = { now }
        nudge.addChore("Laundry", 10)
        nudge.addChore("Mow the lawn", 45)
    }

    /** 30 minutes into a game. */
    private fun play() {
        nudge.startPlaying()
        now += Duration.ofMinutes(30)
        runBlocking { nudge.onAlarm()!!.join() }
    }

    private fun questionScreen() = ActivityScenario.launch<QuestionActivity>(
        QuestionActivity.intent(app, nudge.state.value.question!!.id)
    )

    private fun ActivityScenario<QuestionActivity>.tap(label: String) = onActivity { activity ->
        val button = activity.window.decorView.texts().first { it.text.toString() == label && it.isClickable }
        button.performClick()
        ShadowLooper.idleMainLooper()
    }

    private fun ActivityScenario<QuestionActivity>.reads(): List<String> {
        var texts = emptyList<String>()
        onActivity { activity -> texts = activity.window.decorView.texts().map { it.text.toString() } }
        return texts
    }

    @Test
    fun `Doing it from the screen closes it and leaves the chore waiting for Done`() {
        play()
        questionScreen().use { screen ->
            assertTrue("You've been playing for 30 minutes. Start laundry?" in screen.reads())
            screen.tap("Doing it")
            assertEquals("Doing: Laundry", nudge.state.value.question?.text)
            assertEquals("Doing: Laundry", ShadowToast.getTextOfLatestToast())
            screen.onActivity { assertTrue(it.isFinishing) }
        }
    }

    @Test
    fun `Dismiss on the screen is the end of it`() {
        play()
        questionScreen().use { screen ->
            screen.tap("Dismiss")
            screen.onActivity { assertTrue(it.isFinishing) }
        }
        assertNull(nudge.state.value.question)
        assertNull(nudge.state.value.session)
    }

    @Test
    fun `a locked phone asks without saying which chore`() {
        play()
        shadowOf(app.getSystemService(KeyguardManager::class.java)).setKeyguardLocked(true)
        questionScreen().use { screen ->
            val texts = screen.reads()
            assertFalse(texts.any { it.contains("laundry", ignoreCase = true) })
            assertTrue(texts.any { it.startsWith("Time for a check-in") })
            assertTrue("Doing it" in texts)
            screen.tap("Doing it")
            assertEquals(Kind.IN_PROGRESS, nudge.state.value.question?.kind)
            assertNull("no message naming the chore either", ShadowToast.getLatestToast())
        }
    }

    @Test
    fun `the lock screen shows the chore once you allow it`() {
        nudge.saveSettings(nudge.settings.copy(showOnLockScreen = true))
        play()
        shadowOf(app.getSystemService(KeyguardManager::class.java)).setKeyguardLocked(true)
        questionScreen().use { screen -> assertTrue(screen.reads().any { it.contains("laundry", ignoreCase = true) }) }
    }

    @Test
    fun `every example opens and answering one changes nothing`() {
        val before = nudge.state.value
        Examples.names.keys.forEach { kind ->
            ActivityScenario.launch<QuestionActivity>(QuestionActivity.example(app, kind)).use { screen ->
                assertTrue(kind, Examples.of(kind)!!.text in screen.reads())
                val last = Examples.of(kind)!!.options.last().label
                screen.tap(last)
            }
        }
        assertEquals(before, nudge.state.value)
    }

    @Test
    fun `Settings at the top isn't in capitals`() {
        ActivityScenario.launch(MainActivity::class.java).use { screen ->
            screen.onActivity { assertFalse(it.findViewById<TextView>(R.id.settings).isAllCaps) }
        }
    }

    @Test
    fun `without an assistant, what you add is a chore on this phone`() {
        ActivityScenario.launch(MainActivity::class.java).use { screen ->
            screen.onActivity {
                assertEquals("Chore", it.findViewById<TextInputLayout>(R.id.choreField).hint)
                it.findViewById<TextView>(R.id.choreName).text = "Dishes"
                it.findViewById<TextView>(R.id.choreMinutes).text = "10"
                it.findViewById<View>(R.id.addChore).performClick()
                ShadowLooper.idleMainLooper()
                val texts = it.window.decorView.texts().map { view -> view.text.toString() }
                assertTrue("$texts", "Your chores" in texts && "Dishes, 10 min" in texts)
            }
        }
        assertTrue(nudge.openChores().any { it.name == "Dishes" })
        assertTrue(nudge.assistant.state.value.unsent.isEmpty())
    }

    @Test
    fun `the main button starts a session, then stops it`() {
        ActivityScenario.launch(MainActivity::class.java).use { screen ->
            screen.onActivity { it.findViewById<View>(R.id.mainButton).performClick() }
            assertNull("nothing is asked", nudge.state.value.question)
            ShadowLooper.idleMainLooper()
            screen.onActivity {
                val button = it.findViewById<TextView>(R.id.mainButton)
                assertEquals("I've stopped playing", button.text.toString())
                assertTrue(it.findViewById<TextView>(R.id.status).text.startsWith("You'll hear from Nudge once, at"))
                button.performClick()
            }
            assertNull(nudge.state.value.session)
            ShadowLooper.idleMainLooper()
            screen.onActivity { assertFalse(it.findViewById<View>(R.id.status).isShown) }
        }
    }

    @Test
    fun `settings save a number and refuse a bad one`() {
        ActivityScenario.launch(SettingsActivity::class.java).use { screen ->
            screen.onActivity { activity ->
                val fields = activity.window.decorView.all().filter { it.id == R.id.value }.map { it as TextView }
                fields.first().text = "0"
                activity.findViewById<View>(R.id.save).performClick()
                assertEquals(30, nudge.settings.breaks.playMinutes)
                fields.first().text = "45"
                activity.findViewById<View>(R.id.save).performClick()
                assertEquals(45, nudge.settings.breaks.playMinutes)
            }
        }
    }
}

/** 1080 x 2400 pixels at 420 dpi. */
const val PIXEL_7A = "w411dp-h914dp-420dpi"

fun View.all(): List<View> =
    listOf(this) + ((this as? ViewGroup)?.children?.toList().orEmpty().flatMap { it.all() })

fun View.texts(): List<TextView> = all().filterIsInstance<TextView>().filter { it.isShown }
