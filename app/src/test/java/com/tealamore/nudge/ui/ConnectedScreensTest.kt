package com.tealamore.nudge.ui

import android.Manifest
import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Canvas
import android.media.AudioManager
import android.provider.Settings
import android.view.View
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.work.testing.WorkManagerTestInitHelper
import com.tealamore.nudge.NudgeApp
import com.tealamore.nudge.R
import com.tealamore.nudge.assistant.FakeAssistant
import com.tealamore.nudge.assistant.Link
import com.tealamore.nudge.assistant.TestSealer
import com.tealamore.nudge.contract.ContractJson
import com.tealamore.nudge.contract.HouseTimer
import com.tealamore.nudge.contract.Pick
import com.tealamore.nudge.contract.Question
import com.tealamore.nudge.contract.Session
import com.tealamore.nudge.contract.SessionChore
import com.tealamore.nudge.contract.SessionState
import com.tealamore.nudge.contract.Task
import com.tealamore.nudge.contract.Workflow
import com.tealamore.nudge.phone.FakeFence
import com.tealamore.nudge.phone.FakeMotion
import com.tealamore.nudge.phone.FakePushAddress
import com.tealamore.nudge.phone.Uptime
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowAlarmManager
import org.robolectric.shadows.ShadowLooper
import java.io.File
import java.time.Duration
import java.time.Instant
import java.time.LocalDate

/**
 * Draws a day with the assistant at the Pixel 7a's size into build/screenshots: connecting, the
 * main screen at different moments, the assistant's own screen, and every kind of question the way
 * the real assistant words it. Nothing is compared, so a new look can't fail it.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = PIXEL_7A)
class ConnectedScreensTest {

    private val app = ApplicationProvider.getApplicationContext<NudgeApp>()
    private val fake = FakeAssistant()
    private val today = LocalDate.now().toString()
    private val assistant get() = app.nudge.assistant.state.value

    @Before
    fun setUp() {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        // The way a phone comes: nothing in the way of a ring.
        ShadowAlarmManager.setCanScheduleExactAlarms(true)
        app.getSystemService(AudioManager::class.java).setStreamVolume(AudioManager.STREAM_ALARM, 5, 0)
        Settings.System.putString(app.contentResolver, Settings.System.ALARM_ALERT, "content://media/alarm/1")
        fake.undoUntil = Instant.now().plusSeconds(30).toString()
        app.sealer = TestSealer()
        app.pushAddress = FakePushAddress()
        app.fence = FakeFence()
        WorkManagerTestInitHelper.initializeTestWorkManager(app)
        fake.day = today
        fake.tasks = listOf(
            Task("101", "Laundry", 10, dueOn = today, firstDueOn = today, url = "https://app.asana.com/0/0/101"),
            Task(
                "102", "Research", 120, dueOn = today, firstDueOn = LocalDate.now().minusDays(2).toString(),
                pick = Pick("study", 30, "study (30x2)"), url = "https://app.asana.com/0/0/102"
            ),
            Task("103", "Vacuum the litter room and take the bags out to the bin", 20, dueOn = LocalDate.now().minusDays(1).toString()),
            Task("104", "Gym", 60, dueOn = today, firstDueOn = today)
        )
        fake.others = listOf(
            Task("105", "Call mom", dueOn = today, firstDueOn = today),
            Task("106", "Hang the shelf", 45, dueOn = LocalDate.now().minusDays(1).toString(), blocked = true)
        )
    }

    @After
    fun tearDown() = fake.close()

    @Test
    fun aDay() {
        ActivityScenario.launch(MainActivity::class.java).use { it.save("day-1-first-open") }
        connect(key = "not-the-key")
        ActivityScenario.launch(MainActivity::class.java).use { it.save("day-2-wrong-key") }
        connect()
        eventually { assistant.list != null }
        ActivityScenario.launch(MainActivity::class.java).use { it.save("day-3-connected") }

        fake.workflows += Workflow("7", "laundry", "Washing", Instant.now().plusSeconds(1800))
        fake.timers["t1"] = HouseTimer("t1", "Water the plants", Instant.now().plusSeconds(600))
        fake.questions["nudge"] = recorded.first { it.kind == "nudge" }
        fake.session = Session(
            "s1", "game", SessionState.PLAYING, startedAt = Instant.now(), headsUpAt = Instant.now().plusSeconds(3000),
            ringAt = Instant.now().plusSeconds(3600), ringQuestionId = "ring-1", chore = SessionChore("101", "Laundry"), snoozesLeft = 2
        )
        app.nudge.sync()
        eventually { assistant.session != null && assistant.activity.timers.isNotEmpty() }
        ActivityScenario.launch(MainActivity::class.java).use { screen ->
            screen.save("day-4-playing")
            app.nudge.complete(fake.tasks[1])
            eventually { assistant.undo?.until != null }
            screen.save("day-5-completed")
            fake.dropNext = 1000
            app.nudge.complete(fake.tasks[0])
            eventually { assistant.link == Link.UNREACHABLE }
            screen.save("day-6-no-signal")
        }
    }

    @Test
    @Config(qualifiers = "+h1800dp")
    fun wholeScreens() {
        connect()
        fake.questions["over"] = recorded.first { it.kind == "notice" }
        ActivityScenario.launch(HouseActivity::class.java).use { screen ->
            eventually { screen.reads().any { it.startsWith("Nudges today") } }
            screen.save("whole-assistant")
        }
        ActivityScenario.launch(SettingsActivity::class.java).use { it.save("whole-settings") }
    }

    @Test
    @Config(qualifiers = "+h1800dp")
    fun addingATask() {
        app.nudge.addChore("Sweep the porch", 10)
        connect()
        app.nudge.add("Vacuum", 15)
        eventually { fake.added.size == 1 && assistant.adding.isEmpty() }
        fake.dropNext = 1000
        app.nudge.add("Call the plumber about the leak under the kitchen sink", null)
        eventually { assistant.link == Link.UNREACHABLE }
        ActivityScenario.launch(MainActivity::class.java).use { it.save("added-no-signal") }
        fake.dropNext = 0
        fake.canAdd = false
        app.nudge.sync()
        eventually { assistant.notAdded != null && assistant.link == Link.OK }
        ActivityScenario.launch(MainActivity::class.java).use { it.save("added-kept-here") }
    }

    @Test
    fun startingATask() {
        fake.tasks = fake.tasks.mapIndexed { i, task -> task.copy(canStart = true, atHome = i == 0) }
        connect()
        eventually { assistant.list != null }
        app.nudge.start(fake.tasks[1])
        eventually { fake.started.isNotEmpty() && assistant.unsent.isEmpty() }
        ActivityScenario.launch(MainActivity::class.java).use { it.save("start-1-doing") }
        ActivityScenario.launch(SettingsActivity::class.java).use { screen ->
            screen.onActivity { it.findViewById<View>(R.id.setHome).performClick() }
            eventually { app.nudge.home.state.value.isSet }
            screen.save("start-2-home-set")
        }
        eventually { fake.home.size == 1 }
        app.nudge.onFence(false)
        eventually { fake.home.size == 2 }
        ActivityScenario.launch(MainActivity::class.java).use { it.save("start-3-out") }
    }

    @Test
    fun inTheCar() {
        app.motion = FakeMotion()
        app.uptime = { Uptime(start = 1, millis = app.now().toEpochMilli()) }
        connect()
        ActivityScenario.launch(SettingsActivity::class.java).use { screen ->
            screen.onActivity { it.findViewById<View>(R.id.noticeRides).performClick() }
            eventually { app.nudge.ride.state.value.isOn }
            eventually { var done = false; screen.onActivity { done = it.findViewById<View>(R.id.noticeRides).isEnabled }; done }
            screen.onActivity { it.findViewById<View>(R.id.noticeRides).let { button -> button.parent.requestChildFocus(button, button) } }
            screen.save("ride-1-on")
        }
        app.nudge.onMotion(listOf(true to Duration.ZERO))
        ActivityScenario.launch(MainActivity::class.java).use { it.save("ride-2-in-the-car") }
    }

    @Test
    fun everyQuestion() {
        connect()
        recorded.distinctBy { it.kind to it.options }.forEachIndexed { number, question ->
            fake.questions.clear()
            fake.questions[question.id] = question.copy(status = "open", expiresAt = null)
            app.nudge.sync()
            eventually { assistant.questions.singleOrNull()?.id == question.id }
            ActivityScenario.launch<QuestionActivity>(QuestionActivity.intent(app, question.id)).use {
                assertTrue("no way out of ${question.text}", "Dismiss" in it.reads())
                it.save("asked-${question.kind}-$number")
            }
        }
    }

    /** Every question in the replies recorded from the real assistant. */
    private val recorded: List<Question> by lazy {
        val replies = javaClass.getResource("/assistant_replies.json")!!.readText()
        buildList { addQuestions(Json.parseToJsonElement(replies)) }
    }

    private fun MutableList<Question>.addQuestions(from: JsonElement) {
        if (from is JsonArray) from.forEach { addQuestions(it) }
        if (from is JsonObject) {
            if ("options" in from && from["id"]?.jsonPrimitive != null) add(ContractJson.decodeFromJsonElement(Question.serializer(), from))
            from.values.forEach { addQuestions(it) }
        }
    }

    private fun connect(key: String = fake.key) {
        ActivityScenario.launch(SettingsActivity::class.java).use { screen ->
            screen.onActivity {
                it.findViewById<TextView>(R.id.address).text = fake.server.url("/").toString()
                it.findViewById<TextView>(R.id.key).text = key
                it.findViewById<View>(R.id.save).performClick()
            }
        }
        eventually { assistant.link == if (key == fake.key) Link.OK else Link.KEY_REFUSED }
    }

    private fun eventually(what: () -> Boolean) {
        repeat(200) {
            ShadowLooper.idleMainLooper()
            if (what()) return
            Thread.sleep(25)
        }
        throw AssertionError("It never happened: $assistant")
    }

    private fun <A : Activity> ActivityScenario<A>.reads(): List<String> {
        var found = emptyList<String>()
        onActivity { a -> found = a.window.decorView.texts().map { it.text.toString() } }
        return found
    }
}

/** Draws the screen as it is now into build/screenshots. */
fun <A : Activity> ActivityScenario<A>.save(name: String) = onActivity { activity ->
    ShadowLooper.idleMainLooper()
    val view = activity.window.decorView
    val picture = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
    view.draw(Canvas(picture))
    val file = File("build/screenshots/$name.png").apply { parentFile?.mkdirs() }
    file.outputStream().use { picture.compress(Bitmap.CompressFormat.PNG, 90, it) }
}
