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
import com.tealamore.nudge.phone.AlarmReceiver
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

    private fun ring() {
        nudge.startPlaying()
        nudge.answer(nudge.state.value.question!!.id, "60")
        now += Duration.ofMinutes(60)
        AlarmReceiver().onReceive(app, android.content.Intent())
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
    fun `from the ring, through What's blocking you, to a shower`() {
        ring()
        questionScreen().use { screen ->
            assertTrue("Pause for this, then come back: Laundry" in screen.reads())
            screen.tap("Not this")
            assertEquals(Kind.BLOCKED_BY, nudge.state.value.question?.kind)
            assertTrue("What's blocking you?" in screen.reads())
            screen.tap("I want to shower")
            assertEquals("Shower first. Then: Laundry", nudge.state.value.question?.text)
        }
    }

    @Test
    fun `another chore first can be picked from the list`() {
        ring()
        questionScreen().use { screen ->
            screen.tap("Not this")
            screen.tap("Another chore first")
            screen.tap("Mow the lawn, 45 min")
            assertEquals("Mow the lawn first. Then: Laundry", nudge.state.value.question?.text)
        }
    }

    @Test
    fun `another chore first can be typed, and an empty one isn't taken`() {
        ring()
        questionScreen().use { screen ->
            screen.tap("Not this")
            screen.tap("Another chore first")
            screen.tap("Use what I typed")
            assertEquals(Kind.BLOCKED_BY, nudge.state.value.question?.kind)
            screen.onActivity { it.findViewById<TextView>(R.id.typed).text = "Vacuum the litter room" }
            screen.tap("Use what I typed")
            assertEquals("Vacuum the litter room first. Then: Laundry", nudge.state.value.question?.text)
        }
    }

    @Test
    fun `a locked phone rings without saying which chore`() {
        ring()
        shadowOf(app.getSystemService(KeyguardManager::class.java)).setKeyguardLocked(true)
        questionScreen().use { screen ->
            val texts = screen.reads()
            assertFalse(texts.any { "Laundry" in it })
            assertTrue(texts.any { it.startsWith("Time for a break") })
            assertTrue("Doing it" in texts)
            screen.tap("Doing it")
            assertEquals(Kind.IN_PROGRESS, nudge.state.value.question?.kind)
            assertNull("no message naming the chore either", ShadowToast.getLatestToast())
        }
    }

    @Test
    fun `the lock screen shows the chore once you allow it`() {
        nudge.saveSettings(nudge.settings.copy(showOnLockScreen = true))
        ring()
        shadowOf(app.getSystemService(KeyguardManager::class.java)).setKeyguardLocked(true)
        questionScreen().use { screen -> assertTrue(screen.reads().any { "Laundry" in it }) }
    }

    @Test
    fun `every example opens and answering one changes nothing`() {
        val before = nudge.state.value
        Examples.names.keys.forEach { kind ->
            ActivityScenario.launch<QuestionActivity>(QuestionActivity.example(app, kind)).use { screen ->
                assertTrue(kind, Examples.of(kind)!!.text in screen.reads())
                val last = Examples.of(kind)!!.options.last { it.id != "undo" }.label
                if (kind != Kind.PICK_CHORE) screen.tap(last)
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
            assertEquals(Kind.HOW_LONG, nudge.state.value.question?.kind)
            nudge.answer(nudge.state.value.question!!.id, "60")
            nudge.answer(nudge.state.value.question!!.id, "task", taskGid = nudge.openChores().first().id)
            ShadowLooper.idleMainLooper()
            screen.onActivity {
                val button = it.findViewById<TextView>(R.id.mainButton)
                assertEquals("I've stopped playing", button.text.toString())
                button.performClick()
            }
            assertEquals(null, nudge.state.value.session)
        }
    }

    @Test
    fun `settings save a number and refuse a bad one`() {
        ActivityScenario.launch(SettingsActivity::class.java).use { screen ->
            screen.onActivity { activity ->
                val fields = activity.window.decorView.all().filter { it.id == R.id.value }.map { it as TextView }
                fields.first().text = "0"
                activity.findViewById<View>(R.id.save).performClick()
                assertEquals(60, nudge.settings.breaks.shortPlayMinutes)
                fields.first().text = "45"
                activity.findViewById<View>(R.id.save).performClick()
                assertEquals(45, nudge.settings.breaks.shortPlayMinutes)
            }
        }
    }
}

/** 1080 x 2400 pixels at 420 dpi. */
const val PIXEL_7A = "w411dp-h914dp-420dpi"

fun View.all(): List<View> =
    listOf(this) + ((this as? ViewGroup)?.children?.toList().orEmpty().flatMap { it.all() })

fun View.texts(): List<TextView> = all().filterIsInstance<TextView>().filter { it.isShown }
