package com.tealamore.nudge.ui

import android.Manifest
import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationManager
import android.content.Intent
import android.location.LocationManager
import android.os.SystemClock
import android.util.Log
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.work.ListenableWorker
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.TestWorkerBuilder
import androidx.work.testing.WorkManagerTestInitHelper
import com.google.android.gms.common.internal.safeparcel.SafeParcelableSerializer
import com.google.android.gms.location.ActivityTransition
import com.google.android.gms.location.ActivityTransitionEvent
import com.google.android.gms.location.ActivityTransitionResult
import com.google.android.gms.location.DetectedActivity
import com.google.android.material.textfield.TextInputLayout
import com.tealamore.nudge.NudgeApp
import com.tealamore.nudge.R
import com.tealamore.nudge.assistant.FakeAssistant
import com.tealamore.nudge.assistant.Link
import com.tealamore.nudge.assistant.TestSealer
import com.tealamore.nudge.assistant.nextRing
import com.tealamore.nudge.contract.HouseTimer
import com.tealamore.nudge.contract.Pick
import com.tealamore.nudge.contract.Session
import com.tealamore.nudge.contract.SessionChore
import com.tealamore.nudge.contract.SessionState
import com.tealamore.nudge.contract.Task
import com.tealamore.nudge.contract.Workflow
import com.tealamore.nudge.phone.AlarmReceiver
import com.tealamore.nudge.phone.Alarms
import com.tealamore.nudge.phone.AnswerReceiver
import com.tealamore.nudge.phone.FakeFence
import com.tealamore.nudge.phone.FakeMotion
import com.tealamore.nudge.phone.FakePushAddress
import com.tealamore.nudge.phone.HomeWorker
import com.tealamore.nudge.phone.MotionReceiver
import com.tealamore.nudge.phone.Notifications
import com.tealamore.nudge.phone.RestartReceiver
import com.tealamore.nudge.phone.SendWorker
import com.tealamore.nudge.phone.Uptime
import com.tealamore.nudge.phone.hideSensitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAlarmManager
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowLog
import org.robolectric.shadows.ShadowLooper
import org.robolectric.shadows.ShadowSystemClock
import org.robolectric.shadows.ShadowToast
import java.time.Duration
import java.time.Instant
import java.util.concurrent.Executors
import kotlin.concurrent.thread

/** The whole app against a fake assistant over real HTTP: settings, screens, notifications, retries. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = PIXEL_7A)
class ConnectedTest {

    private val app = ApplicationProvider.getApplicationContext<NudgeApp>()
    private val notifications = app.getSystemService(NotificationManager::class.java)
    private val fake = FakeAssistant()
    private val pushes = FakePushAddress()
    private val fence = FakeFence()
    private val motion = FakeMotion()
    private val nudge get() = app.nudge
    private val asked get() = nudge.assistant.state.value.questions.firstOrNull()

    @Before
    fun setUp() {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        hideSensitive(app, true)
        app.sealer = TestSealer()
        app.pushAddress = pushes
        app.fence = fence
        app.motion = motion
        app.uptime = { Uptime(start = 1, millis = app.now().toEpochMilli()) }
        WorkManagerTestInitHelper.initializeTestWorkManager(app)
    }

    @After
    fun tearDown() = fake.close()

    private fun connect(key: String = fake.key) {
        ActivityScenario.launch(SettingsActivity::class.java).use { screen ->
            screen.onActivity {
                it.findViewById<TextView>(R.id.address).text = fake.server.url("/").toString()
                it.findViewById<TextView>(R.id.key).text = key
                it.findViewById<View>(R.id.save).performClick()
            }
        }
        eventually { nudge.assistant.state.value.link != Link.UNKNOWN }
    }

    private fun eventually(what: () -> Boolean) {
        repeat(200) {
            ShadowLooper.idleMainLooper()
            if (what()) return
            Thread.sleep(25)
        }
        throw AssertionError("It never happened: ${nudge.assistant.state.value}")
    }

    private fun shown(id: String = "q1"): Notification? =
        shadowOf(notifications).getNotification(id, Notifications.ASSISTANT_QUESTION)
            ?: shadowOf(notifications).getNotification(Notifications.PLAIN_CHECK_IN)

    private fun press(label: String) {
        val intent = shadowOf(shown()!!.actions.first { it.title == label }.actionIntent).savedIntent
        AnswerReceiver().onReceive(app, intent)
    }

    @Test
    fun `typing the address and key connects and shows the question`() {
        fake.ask("q1")
        connect()
        eventually { shown() != null }
        assertEquals(Link.OK, nudge.assistant.state.value.link)
        assertEquals("Question q1", shown()!!.extras.getCharSequence(Notification.EXTRA_TITLE).toString())
    }

    @Test
    fun `Not this on the screen shows What's blocking you as soon as it arrives`() {
        fake.ask("q1")
        connect()
        eventually { asked != null }
        ActivityScenario.launch<QuestionActivity>(QuestionActivity.intent(app, "q1")).use { screen ->
            fake.onAnswer = { fake.ask("q2", "blocked_by", "shower", "hungry", "tired", "other", "not_today", "out") }
            screen.onActivity { activity ->
                activity.window.decorView.texts().first { it.text.toString() == "not_this" }.performClick()
            }
            eventually {
                var texts = emptyList<String>()
                screen.onActivity { a -> texts = a.window.decorView.texts().map { it.text.toString() } }
                "Question q2" in texts && "out" in texts
            }
        }
        assertEquals("not_this", fake.answers.single().second.option)
    }

    @Test
    fun `an answer the assistant can't use brings the question back and says so`() {
        fake.ask("q1", "morning", "keep")
        connect()
        eventually { asked != null }
        fake.refuseAnswers = 400
        val why = app.getString(R.string.not_taken)
        ActivityScenario.launch<QuestionActivity>(QuestionActivity.intent(app, "q1")).use { screen ->
            screen.tap("keep")
            eventually { ShadowToast.getTextOfLatestToast() == why && "keep" in screen.reads() }
            assertTrue("Question q1" in screen.reads())
        }
        ActivityScenario.launch(MainActivity::class.java).use { screen -> eventually { why in screen.reads() } }
    }

    @Test
    fun `an answer with the PC off is saved, and Android sends it later by itself`() {
        fake.ask("q1")
        connect()
        eventually { shown() != null }
        fake.dropNext = 1000
        press("doing")
        assertNull(shown())
        eventually { nudge.assistant.state.value.link == Link.UNREACHABLE }
        assertEquals(1, nudge.assistant.state.value.unsent.size)
        val planned = WorkManager.getInstance(app).getWorkInfosForUniqueWork(SendWorker.NAME).get().single()
        assertEquals(WorkInfo.State.ENQUEUED, planned.state)

        assertEquals(ListenableWorker.Result.retry(), work())
        fake.dropNext = 0
        assertEquals(ListenableWorker.Result.success(), work())
        assertEquals("doing", fake.answers.single().second.option)
        assertEquals(ListenableWorker.Result.success(), work())
        assertEquals(1, fake.answers.size)
    }

    private fun work(): ListenableWorker.Result =
        Executors.newSingleThreadExecutor().let { executor ->
            try {
                executor.submit<ListenableWorker.Result> {
                    TestWorkerBuilder.from(app, SendWorker::class.java, executor).build().doWork()
                }.get()
            } finally {
                executor.shutdown()
            }
        }

    @Test
    fun `a ring from the assistant always ends, even when it gives no end`() {
        fun ring(id: String, end: Instant?) {
            fake.ask(id, "time_up", "doing", "snooze", "not_this")
            fake.questions[id] = fake.questions.getValue(id).copy(alert = "ring", expiresAt = end)
        }
        ring("q1", end = null)
        connect()
        eventually { shown() != null }
        assertTrue(shown()!!.flags and Notification.FLAG_INSISTENT != 0)
        assertEquals(300_000L, shown()!!.timeoutAfter)
        fake.questions.remove("q1")
        ring("q2", end = Instant.now().plusSeconds(7200))
        nudge.sync()
        eventually { asked?.id == "q2" && shown("q2") != null }
        assertEquals(300_000L, shown("q2")!!.timeoutAfter)
    }

    @Test
    fun `tapping a notification button twice answers once`() {
        fake.ask("q1")
        connect()
        eventually { shown() != null }
        val old = shown()!!
        press("snooze")
        val again = shadowOf(old.actions.first { it.title == "doing" }.actionIntent).savedIntent
        AnswerReceiver().onReceive(app, again)
        eventually { nudge.assistant.state.value.unsent.isEmpty() }
        assertEquals(listOf("snooze"), fake.answers.map { it.second.option })
    }

    @Test
    fun `the key is never shown again, logged or left in a file, and its screen can't be captured`() {
        val secret = "very-secret-key-123"
        fake.ask("q1")
        connect(secret)
        eventually { nudge.assistant.state.value.link == Link.KEY_REFUSED }
        ActivityScenario.launch(SettingsActivity::class.java).use { screen ->
            screen.onActivity { activity ->
                assertFalse(activity.window.decorView.all().filterIsInstance<TextView>().any { secret in it.text })
                assertTrue(activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0)
            }
        }
        app.filesDir.walk().filter { it.isFile }.forEach { file ->
            assertFalse(file.name, String(file.readBytes(), Charsets.ISO_8859_1).contains(secret))
        }
        assertFalse(ShadowLog.getLogs().filter { it.type >= Log.VERBOSE }.any { secret in it.msg.orEmpty() })
    }

    @Test
    fun `settings refuse an address or key that can't be right`() {
        ActivityScenario.launch(SettingsActivity::class.java).use { screen ->
            screen.onActivity {
                it.findViewById<TextView>(R.id.address).text = "my pc"
                it.findViewById<View>(R.id.save).performClick()
                assertEquals("", nudge.settings.assistantAddress)
                it.findViewById<TextView>(R.id.address).text = "https://pc.example.ts.net"
                it.findViewById<View>(R.id.save).performClick()
                assertEquals("a key is needed too", "", nudge.settings.assistantAddress)
            }
        }
    }

    @Test
    fun `clearing the address disconnects and forgets the key`() {
        connect()
        assertTrue(nudge.hasKey)
        nudge.saveSettings(nudge.settings.copy(assistantAddress = ""))
        assertFalse(nudge.hasKey)
        eventually { nudge.assistant.state.value.link == Link.NOT_SET_UP }
    }

    @Test
    fun `playing can start while the assistant's question waits on the main screen`() {
        fake.ask("q1")
        connect()
        eventually { shown() != null }
        ActivityScenario.launch(MainActivity::class.java).use { screen ->
            ShadowLooper.idleMainLooper()
            screen.onActivity { a ->
                assertEquals(app.getString(R.string.start_playing), a.findViewById<TextView>(R.id.mainButton).text)
                val answer = a.window.decorView.texts().single { it.text.toString() == "Answer" }
                assertEquals("Answer: Question q1", answer.contentDescription)
                answer.performClick()
            }
            assertEquals(QuestionActivity::class.java.name, shadowOf(app).nextStartedActivity.component!!.className)
            screen.onActivity { it.findViewById<View>(R.id.mainButton).performClick() }
            assertNotNull(nudge.state.value.session)
        }
    }

    @Test
    fun `the break timer still works by itself while a question waits`() {
        fake.ask("q1")
        connect()
        eventually { shown() != null }
        nudge.startPlaying()
        assertNotNull(shown())
        assertNotNull(shadowOf(notifications).getNotification(Notifications.QUESTION))
        nudge.stopPlaying()
        assertNotNull(shown())
    }

    // ---- Pushes, tasks and undo ----

    private val gym = Task("1", "Gym", 60, dueOn = "2026-12-23", firstDueOn = "2026-12-21")
    private val study = Task("2", "Research", 120, dueOn = "2026-12-23", firstDueOn = "2026-12-23", pick = Pick("study", 30, "study (30x2)"))

    /** Pushes arrive on a thread of their own, never the main one. */
    private fun push(type: String) {
        thread { nudge.onPush(type) }.join()
        ShadowLooper.idleMainLooper()
    }

    @Test
    fun `a push brings the question itself, not the words Google saw`() {
        connect()
        fake.ask("q1")
        push("question")
        assertEquals("Question q1", title())
        assertEquals(listOf("token-1"), fake.devices.map { it.pushToken })
    }

    @Test
    fun `a push with the assistant out of reach shows plain words, and opening the app fills them in`() {
        connect()
        fake.ask("q1")
        fake.dropNext = 1000
        push("question")
        assertEquals("Time for a check-in", title())
        fake.dropNext = 0
        ActivityScenario.launch(MainActivity::class.java).use { eventually { title() == "Question q1" } }
    }

    @Test
    fun `a late push shows nothing old`() {
        connect()
        fake.ask("q1")
        fake.questions["q1"] = fake.questions.getValue("q1").copy(status = "expired")
        push("question")
        assertNull(shown())
        push("something this version doesn't know")
        assertNull(shown())
    }

    @Test
    fun `plain words go away once the assistant is back with nothing to ask`() {
        connect()
        fake.dropNext = 1000
        push("question")
        assertNotNull(shown())
        fake.dropNext = 0
        push("session")
        assertNull(shown())
    }

    @Test
    fun `complete and undo from today's list`() {
        fake.tasks = listOf(gym, study)
        fake.undoUntil = Instant.now().plusSeconds(30).toString()
        connect()
        ActivityScenario.launch(MainActivity::class.java).use { screen ->
            fun texts(): List<String> {
                var found = emptyList<String>()
                screen.onActivity { a -> found = a.window.decorView.texts().map { it.text.toString() } }
                return found
            }
            eventually { "Gym, 60 min" in texts() }
            assertTrue(texts().toString(), "late since Dec 21" in texts())
            assertTrue("study, 30 min" in texts() && "Research" in texts())
            screen.onActivity { a ->
                a.window.decorView.all().first { it.contentDescription == "Complete study" }.performClick()
            }
            eventually { fake.completed.size == 1 && "Completed: study" in texts() }
            assertFalse("study, 30 min" in texts())
            assertEquals("study (30x2)", fake.completed.values.single().subtask)
            screen.onActivity { it.findViewById<View>(R.id.undo).performClick() }
            eventually { fake.completed.isEmpty() }
        }
    }

    @Test
    fun `a blocked task and one with no estimate can be completed, and a break never asks for them`() {
        val rent = Task("3", "Pay rent", 10, dueOn = "2026-12-22", firstDueOn = "2026-12-20", blocked = true)
        val call = Task("4", "Call mom", dueOn = "2026-12-23", firstDueOn = "2026-12-23")
        val essay = Task("5", "Essay", 90, dueOn = "2026-12-22", firstDueOn = "2026-12-22", subtasks = listOf("outline (30)", "draft (60)"))
        fake.tasks = listOf(study)
        fake.others = listOf(rent, call, essay)
        fake.undoUntil = Instant.now().plusSeconds(30).toString()
        connect()
        ActivityScenario.launch(MainActivity::class.java).use { screen ->
            eventually { "Pay rent, 10 min" in screen.reads() }
            val seen = screen.reads()
            assertTrue(
                "$seen",
                seen.containsAll(
                    listOf("blocked, late since Dec 20", "Call mom", "Essay, 90 min", "late since Dec 22, with outline (30), draft (60) still open")
                )
            )
            assertEquals(listOf("study"), nudge.openChores().map { it.name })
            listOf("Pay rent" to rent, "Call mom" to call).forEach { (name, task) ->
                ShadowSystemClock.advanceBy(Duration.ofSeconds(1))
                screen.touch("Complete $name")
                eventually { fake.completed.size == 1 && "Completed: $name" in screen.reads() }
                val sent = fake.completed.values.single()
                assertEquals(listOf(task.gid, null, null), listOf(sent.taskGid, sent.subtask, sent.blockMinutes))
                assertFalse("${screen.reads()}", screen.reads().any { it.startsWith(name) })
                ShadowSystemClock.advanceBy(Duration.ofSeconds(1))
                screen.touch("Undo")
                eventually { fake.completed.isEmpty() && screen.reads().any { it.startsWith(name) } }
            }
        }
    }

    @Test
    fun `nothing is left on the list only when neither part has anything`() {
        fake.others = listOf(Task("4", "Call mom", dueOn = "2026-12-23"))
        connect()
        ActivityScenario.launch(MainActivity::class.java).use { screen ->
            fun nothingLeft(): Boolean {
                var shown = false
                screen.onActivity { shown = it.findViewById<View>(R.id.noTasks).isShown }
                return shown
            }
            eventually { "Call mom" in screen.reads() }
            assertFalse(nothingLeft())
            ShadowSystemClock.advanceBy(Duration.ofSeconds(1))
            screen.touch("Complete Call mom")
            eventually { fake.completed.size == 1 && nothingLeft() }
        }
    }

    // ---- Starting a task ----

    private fun ActivityScenario<MainActivity>.touchNext(name: String) {
        ShadowSystemClock.advanceBy(Duration.ofSeconds(1))
        touch(name)
    }

    @Test
    fun `Start on a task, and Done when it's finished`() {
        fake.tasks = listOf(gym.copy(canStart = true), study.copy(canStart = true))
        fake.undoUntil = Instant.now().plusSeconds(30).toString()
        connect()
        ActivityScenario.launch(MainActivity::class.java).use { screen ->
            eventually { screen.reads().count { it == "Start" } == 2 }
            assertFalse("Complete" in screen.reads())
            screen.touchNext("Start study")
            // The second tap of two lands on Done, which mustn't finish it.
            screen.touch("Done with study")
            eventually { fake.started.size == 1 && nudge.assistant.state.value.unsent.isEmpty() }
            val seen = screen.reads()
            assertTrue("$seen", "Research, doing it now" in seen && "Done" in seen && seen.count { it == "Start" } == 1)
            assertTrue(fake.completed.isEmpty() && fake.answers.isEmpty())
            val note = nudge.assistant.state.value.questions.single()
            assertEquals("a quiet note stays up meanwhile", Notifications.SILENT_CHANNEL, shown(note.id)!!.channelId)
            screen.touchNext("Done with study")
            eventually { fake.answers.isNotEmpty() && "Completed: study" in screen.reads() }
            assertEquals("completed", fake.answers.single().second.option)
            assertFalse("study, 30 min" in screen.reads())
            assertNull(shown(note.id))
        }
    }

    @Test
    fun `one that's done already is ticked without starting it`() {
        fake.tasks = listOf(gym.copy(canStart = true))
        fake.others = listOf(study.copy(gid = "9", blocked = true))
        connect()
        ActivityScenario.launch(MainActivity::class.java).use { screen ->
            eventually { "Start" in screen.reads() }
            assertEquals("a blocked one can't be started", 1, screen.reads().count { it == "Complete" })
            screen.touchNext("Complete Gym")
            eventually { fake.completed.size == 1 }
            assertTrue(fake.started.isEmpty())
        }
    }

    @Test
    fun `started with the PC off, it's sent once it's back, and one that's gone says so`() {
        fake.tasks = listOf(gym.copy(canStart = true))
        connect()
        ActivityScenario.launch(MainActivity::class.java).use { screen ->
            eventually { "Start" in screen.reads() }
            fake.dropNext = 1000
            screen.touchNext("Start Gym")
            eventually { nudge.assistant.state.value.link == Link.UNREACHABLE }
            assertTrue("${screen.reads()}", "Done" in screen.reads() && "Doing: Gym" in screen.reads())
            assertEquals(ListenableWorker.Result.retry(), work())
            fake.tasks = emptyList()
            fake.dropNext = 0
            assertEquals(ListenableWorker.Result.success(), work())
            eventually { screen.reads().any { it.startsWith("Your assistant couldn't start Gym") } }
            assertFalse("Doing: Gym" in screen.reads())
        }
    }

    @Test
    fun `while the phone's own timer runs, starting one is the break`() {
        fake.tasks = listOf(gym.copy(canStart = true), study.copy(canStart = true))
        connect()
        nudge.startPlaying()
        nudge.answer(nudge.state.value.question!!.id, "60")
        ActivityScenario.launch(MainActivity::class.java).use { screen ->
            eventually { "Start" in screen.reads() }
            screen.touchNext("Start study")
            assertEquals("Paused for: study", nudge.state.value.question?.text)
            assertNull(nudge.state.value.session?.ringAt)
            assertTrue("${screen.reads()}", "Research, doing it now" in screen.reads())
            screen.touchNext("Done with study")
            eventually { fake.completed.size == 1 }
            assertEquals("study (30x2)", fake.completed.values.single().subtask)
            assertEquals("how_long", nudge.state.value.question?.kind)
            assertTrue(fake.started.isEmpty())
        }
    }

    // ---- Home or out ----

    private fun setHome() = ActivityScenario.launch(SettingsActivity::class.java).use { screen ->
        assertTrue("${screen.reads()}", "Not set" in screen.reads())
        screen.onActivity { it.findViewById<View>(R.id.setHome).performClick() }
        eventually { "Home is set, and you're there." in screen.reads() }
        // It can be tapped again once the phone watches too.
        eventually { var done = false; screen.onActivity { done = it.findViewById<View>(R.id.setHome).isEnabled }; done }
    }

    @Test
    fun `out of the house, what's done at home says so and no break asks for it`() {
        fake.tasks = listOf(gym, study.copy(atHome = true, canStart = true))
        connect()
        setHome()
        eventually { fake.home.size == 1 }
        assertTrue("\"at_home\":true" in fake.home.single())
        eventually { nudge.openChores().size == 2 }
        nudge.onFence(false)
        eventually { fake.home.size == 2 }
        assertTrue("\"at_home\":false" in fake.home.last())
        assertEquals(listOf("Gym"), nudge.openChores().map { it.name })
        ActivityScenario.launch(MainActivity::class.java).use { screen ->
            eventually { "Research, for when you're home" in screen.reads() }
            assertTrue("it can still be started by hand", "Start" in screen.reads())
            nudge.onFence(true)
            eventually { "Research" in screen.reads() && nudge.openChores().size == 2 }
        }
    }

    @Test
    fun `when it's wrong about you being out, you can say so`() {
        connect()
        setHome()
        nudge.onFence(false)
        val out = "You're out, so what's done at home isn't suggested."
        ShadowToast.reset()   // "Saved", from connecting
        ActivityScenario.launch(MainActivity::class.java).use { screen ->
            eventually { out in screen.reads() }
            screen.onActivity { it.findViewById<View>(R.id.imHome).performClick() }
            eventually { out !in screen.reads() && "\"at_home\":true" in fake.home.lastOrNull().orEmpty() }
            assertNull("the phone agrees", ShadowToast.getTextOfLatestToast())
            fence.here = null
            nudge.onFence(false)
            eventually { out in screen.reads() }
            screen.onActivity { it.findViewById<View>(R.id.imHome).performClick() }
            eventually { out !in screen.reads() && ShadowToast.getTextOfLatestToast() != null }
            assertTrue("set home again in Settings" in ShadowToast.getTextOfLatestToast())
        }
    }

    @Test
    fun `it looks again after a restart and every few hours, so an old out doesn't stay`() {
        connect()
        setHome()
        nudge.onFence(false)
        nudge.restore()
        eventually { nudge.home.state.value.atHome == true && "\"at_home\":true" in fake.home.lastOrNull().orEmpty() }
    }

    @Test
    fun `leaving with no signal is told later by itself`() {
        connect()
        setHome()
        eventually { fake.home.size == 1 }
        fake.dropNext = 1000
        nudge.onFence(false)
        eventually { nudge.assistant.state.value.link == Link.UNREACHABLE }
        assertEquals(ListenableWorker.Result.retry(), work())
        fake.dropNext = 0
        assertEquals(ListenableWorker.Result.success(), work())
        assertTrue("\"at_home\":false" in fake.home.single { "true" !in it })
    }

    @Test
    fun `where home is isn't in a file, a log or a call`() {
        connect()
        setHome()
        eventually { fake.home.size == 1 }
        nudge.onFence(false)
        eventually { fake.home.size == 2 }
        val secret = listOf("12.34", "98.76")
        app.filesDir.walk().filter { it.isFile }.forEach { file ->
            val text = String(file.readBytes(), Charsets.ISO_8859_1)
            assertTrue(file.name, secret.none { it in text })
        }
        assertTrue(ShadowLog.getLogs().none { log -> secret.any { it in "${log.msg}" } })
        repeat(fake.server.requestCount) {
            val request = fake.server.takeRequest()
            assertTrue(secret.none { it in "${request.requestLine} ${request.headers}" })
        }
        assertTrue(fake.home.all { it.length < 70 })
    }

    @Test
    fun `it's looked at every few hours until you make it forget`() {
        connect()
        setHome()
        fun planned() = WorkManager.getInstance(app).getWorkInfosForUniqueWork(HomeWorker.NAME).get().map { it.state }
        assertEquals(listOf(WorkInfo.State.ENQUEUED), planned())
        val before = fence.watched
        assertEquals(ListenableWorker.Result.success(), TestWorkerBuilder.from(app, HomeWorker::class.java, Executors.newSingleThreadExecutor()).build().doWork())
        assertEquals(before + 1, fence.watched)
        ActivityScenario.launch(SettingsActivity::class.java).use { screen ->
            screen.onActivity { it.findViewById<View>(R.id.forgetHome).performClick() }
            eventually { "Not set" in screen.reads() && "Forget where home is" !in screen.reads() }
        }
        eventually { planned() == listOf(WorkInfo.State.CANCELLED) }
        eventually { "\"at_home\":null" in fake.home.last() }
    }

    @Test
    fun `without the permission it explains first, and later says what's wrong`() {
        connect()
        fence.allowed = false
        ActivityScenario.launch(SettingsActivity::class.java).use { screen ->
            screen.onActivity { it.findViewById<View>(R.id.setHome).performClick() }
            ShadowLooper.idleMainLooper()
            assertTrue(ShadowDialog.getLatestDialog().isShowing)
            assertFalse(nudge.home.state.value.isSet)
        }
        fence.allowed = true
        setHome()
        fence.allowed = false
        ActivityScenario.launch(MainActivity::class.java).use { screen ->
            eventually { screen.reads().any { it.startsWith("Nudge can't tell whether you're home. Under Permissions") } }
        }
        fence.allowed = true
        app.getSystemService(LocationManager::class.java).let { shadowOf(it).setLocationEnabled(true) }
        ActivityScenario.launch(MainActivity::class.java).use { screen ->
            assertFalse("all is well", screen.reads().any { "whether you're home" in it })
        }
        fence.fails = true   // Google's Location Accuracy is off
        nudge.home.check()
        ActivityScenario.launch(MainActivity::class.java).use { screen ->
            eventually { screen.reads().any { it.startsWith("Nudge can't tell whether you're home. Turn on Location") } }
        }
    }

    @Test
    fun `a phone that can't find itself says what to do`() {
        connect()
        fence.here = null
        ActivityScenario.launch(SettingsActivity::class.java).use { screen ->
            screen.onActivity { it.findViewById<View>(R.id.setHome).performClick() }
            eventually { screen.reads().any { it.startsWith("The phone can't tell well enough where you are") } }
            screen.onActivity { assertTrue(it.findViewById<View>(R.id.setHome).isEnabled) }
        }
        assertTrue(fake.home.isEmpty())
    }

    // ---- In the car ----

    private fun noticeRides() = ActivityScenario.launch(SettingsActivity::class.java).use { screen ->
        assertTrue("${screen.reads()}", "Off" in screen.reads())
        screen.onActivity { it.findViewById<View>(R.id.noticeRides).performClick() }
        eventually { "Don't keep quiet in the car" in screen.reads() }
    }

    private fun getsIn() = nudge.onMotion(listOf(true to Duration.ZERO))

    private fun getsOut() = nudge.onMotion(listOf(false to Duration.ZERO))

    private fun up(id: String): Notification? = shadowOf(notifications).getNotification(id, Notifications.ASSISTANT_QUESTION)

    private fun Notification.isQuiet() = channelId == Notifications.SILENT_CHANNEL && fullScreenIntent == null &&
        flags and Notification.FLAG_INSISTENT == 0

    @Test
    fun `in the car nothing is shown that makes a sound, and afterwards one of them does`() {
        connect()
        noticeRides()
        getsIn()
        eventually { fake.rides.map { it.riding } == listOf(true) }
        fake.ask("q1")
        fake.ask("q2")
        fake.ask("q3", "time_up", "doing", "snooze", alert = "ring")
        nudge.onPush("question")
        assertEquals(3, nudge.assistant.state.value.questions.size)
        assertTrue(listOf("q1", "q2", "q3").all { up(it) == null })
        getsOut()
        eventually { fake.rides.map { it.riding } == listOf(true, false) }
        assertTrue("no alarm", up("q3")!!.isQuiet())
        assertEquals("one sound", 1, listOf("q1", "q2").count { !up(it)!!.isQuiet() })
        nudge.sync()
        fake.ask("q4")
        nudge.onPush("question")
        assertFalse("from then on as usual", up("q4")!!.isQuiet())
    }

    @Test
    fun `a question that's over by then isn't shown any more`() {
        connect()
        noticeRides()
        getsIn()
        fake.ask("q1")
        nudge.onPush("question")
        assertNotNull(asked)
        fake.questions.clear()
        nudge.onPush("question")
        getsOut()
        assertNull(up("q1"))
    }

    @Test
    fun `getting into a car stops a ring, and it doesn't ring again`() {
        connect()
        noticeRides()
        fake.ask("q1", "time_up", "doing", "snooze", alert = "ring")
        nudge.onPush("question")
        assertTrue(up("q1")!!.flags and Notification.FLAG_INSISTENT != 0)
        getsIn()
        assertNull(up("q1"))
        getsOut()
        assertTrue(up("q1")!!.isQuiet())
    }

    @Test
    fun `the phone's own break timer is quiet too`() {
        noticeRides()
        nudge.startPlaying()
        nudge.answer(nudge.state.value.question!!.id, "60")
        getsIn()
        var later = Instant.now() + Duration.ofMinutes(61)
        app.now = { later }
        AlarmReceiver().onReceive(app, Intent(Alarms.RING))
        assertEquals("time_up", nudge.state.value.question?.kind)
        val ring = { shadowOf(notifications).getNotification(Notifications.QUESTION) }
        assertNull(ring())
        later += Duration.ofMinutes(1)
        getsOut()
        assertTrue(ring()!!.isQuiet())
    }

    @Test
    fun `a quiet note still shows in the car`() {
        connect()
        noticeRides()
        getsIn()
        fake.ask("q1", "in_progress", "completed", alert = "silent")
        nudge.onPush("question")
        assertTrue(up("q1")!!.isQuiet())
    }

    @Test
    fun `an older assistant doesn't know of rides, and the phone keeps quiet by itself`() {
        fake.knowsRides = false
        connect()
        noticeRides()
        getsIn()
        fake.ask("q1")
        nudge.onPush("question")
        assertEquals(Link.OK, nudge.assistant.state.value.link)
        assertNotNull(asked)
        assertNull(up("q1"))
        assertEquals("there's no use in trying again", ListenableWorker.Result.success(), work())
        getsOut()
        assertFalse(up("q1")!!.isQuiet())
        fake.knowsRides = true
        nudge.sync()
        eventually { fake.rides.map { it.riding } == listOf(false) }
    }

    @Test
    fun `with no signal the phone keeps quiet, and the assistant hears of it later`() {
        connect()
        noticeRides()
        fake.dropNext = 1000
        getsIn()
        eventually { nudge.assistant.state.value.link == Link.UNREACHABLE }
        nudge.onPush("question")
        assertNull("not even a plain one", shown())
        assertEquals(ListenableWorker.Result.retry(), work())
        getsOut()
        fake.dropNext = 0
        assertEquals(ListenableWorker.Result.success(), work())
        assertEquals(listOf(false), fake.rides.map { it.riding })
    }

    @Test
    fun `when you aren't driving, you can say so`() {
        connect()
        noticeRides()
        getsIn()
        val quiet = "You're in the car, so nothing makes a sound until you've stopped."
        ActivityScenario.launch(MainActivity::class.java).use { screen ->
            eventually { quiet in screen.reads() }
            screen.onActivity { it.findViewById<View>(R.id.notDriving).performClick() }
            eventually { quiet !in screen.reads() && fake.rides.lastOrNull()?.riding == false }
        }
        fake.ask("q1")
        nudge.onPush("question")
        assertFalse(up("q1")!!.isQuiet())
    }

    @Test
    fun `a ride that Android never ends has an alarm for when it's over`() {
        connect()
        noticeRides()
        getsIn()
        fake.ask("q1")
        nudge.onPush("question")
        val alarms = shadowOf(app.getSystemService(AlarmManager::class.java))
        val over = nudge.ride.endsAt!!
        assertTrue(alarms.scheduledAlarms.any { it.triggerAtMs == over.toEpochMilli() })
        app.now = { over }
        AlarmReceiver().onReceive(app, Intent(Alarms.TICK))
        assertFalse(nudge.ride.state.value.riding)
        assertFalse(up("q1")!!.isQuiet())
    }

    @Test
    fun `when the phone's clock is put right on the way, you can still say that you aren't driving`() {
        connect()
        noticeRides()
        app.now = { Instant.now() + Duration.ofDays(2) }
        app.uptime = { Uptime(start = 1, millis = Instant.now().toEpochMilli()) }
        getsIn()
        eventually { fake.rides.map { it.riding } == listOf(true) }
        app.now = Instant::now
        RestartReceiver().onReceive(app, Intent(Intent.ACTION_TIME_CHANGED))
        eventually { fake.rides.size == 2 }
        assertTrue(fake.rides.last().riding && fake.rides.last().since <= Instant.now())
        assertTrue(nudge.ride.endsAt!! <= Instant.now() + Duration.ofHours(4))
        ActivityScenario.launch(MainActivity::class.java).use { screen ->
            screen.onActivity { it.findViewById<View>(R.id.notDriving).performClick() }
            eventually { !nudge.ride.isRiding && fake.rides.last().run { !riding && since <= Instant.now() } }
        }
        fake.ask("q1")
        nudge.onPush("question")
        assertFalse(up("q1")!!.isQuiet())
    }

    @Test
    fun `after a restart on the way it watches again, and what was held still comes`() {
        connect()
        noticeRides()
        getsIn()
        fake.ask("q1")
        nudge.onPush("question")
        app.uptime = { Uptime(start = 2, millis = 5_000) }
        RestartReceiver().onReceive(app, Intent(Intent.ACTION_BOOT_COMPLETED))
        eventually { nudge.ride.state.value.watchedStart == 2 }
        assertTrue(nudge.ride.isRiding)
        assertNull(up("q1"))
        getsOut()
        assertFalse(up("q1")!!.isQuiet())
    }

    @Test
    fun `without the permission it says so, and a refusal leaves it off`() {
        noticeRides()
        motion.allowed = false
        val problem = "Nudge can't tell whether you're in the car. Under Permissions, allow Physical activity."
        ActivityScenario.launch(MainActivity::class.java).use { screen -> eventually { problem in screen.reads() } }
        motion.allowed = true
        ActivityScenario.launch(MainActivity::class.java).use { screen -> assertFalse(problem in screen.reads()) }
        ActivityScenario.launch(SettingsActivity::class.java).use { screen ->
            screen.onActivity { it.findViewById<View>(R.id.noticeRides).performClick() }
            eventually { "Off" in screen.reads() }
            assertFalse(motion.watching)
            motion.fails = true
            screen.onActivity { it.findViewById<View>(R.id.noticeRides).performClick() }
            eventually { screen.reads().any { it.startsWith("That didn't work.") } }
            assertFalse(nudge.ride.state.value.isOn)
        }
    }

    @Test
    fun `it's looked after every few hours, also when home isn't set`() {
        fun planned() = WorkManager.getInstance(app).getWorkInfosForUniqueWork(HomeWorker.NAME).get().map { it.state }
        noticeRides()
        assertEquals(listOf(WorkInfo.State.ENQUEUED), planned())
        nudge.forgetRides()
        eventually { planned() == listOf(WorkInfo.State.CANCELLED) }
    }

    @Test
    fun `what Google sends is read, in the order it happened`() {
        connect()
        noticeRides()
        val now = SystemClock.elapsedRealtimeNanos()
        val minute = Duration.ofMinutes(1).toNanos()
        fun send(vararg changes: Triple<Int, Int, Long>) = MotionReceiver().onReceive(app, Intent().also { intent ->
            SafeParcelableSerializer.serializeToIntentExtra(
                ActivityTransitionResult(changes.map { (activity, change, ago) -> ActivityTransitionEvent(activity, change, now - ago * minute) }),
                intent, "com.google.android.location.internal.EXTRA_ACTIVITY_TRANSITION_RESULT"
            )
        })
        val (enter, exit) = ActivityTransition.ACTIVITY_TRANSITION_ENTER to ActivityTransition.ACTIVITY_TRANSITION_EXIT
        send(Triple(DetectedActivity.IN_VEHICLE, enter, 0L))
        assertTrue(nudge.ride.isRiding)
        send(Triple(DetectedActivity.WALKING, enter, 0L))
        assertFalse("walking means you got out", nudge.ride.isRiding)
        send(Triple(DetectedActivity.IN_VEHICLE, enter, 0L), Triple(DetectedActivity.IN_VEHICLE, exit, 0L))
        assertFalse(nudge.ride.isRiding)
        MotionReceiver().onReceive(app, Intent())
        assertFalse(nudge.ride.isRiding)
    }

    // ---- Adding a task ----

    private fun ActivityScenario<MainActivity>.add(name: String, minutes: String = "") = onActivity {
        assertEquals("New task for today", it.findViewById<TextInputLayout>(R.id.choreField).hint)
        it.findViewById<TextView>(R.id.choreName).text = name
        it.findViewById<TextView>(R.id.choreMinutes).text = minutes
        it.findViewById<View>(R.id.addChore).performClick()
        ShadowLooper.idleMainLooper()
        assertEquals("", it.findViewById<TextView>(R.id.choreName).text.toString())
    }

    @Test
    fun `connected, what you add goes to Asana and onto today's list`() {
        nudge.addChore("Dishes", 10)
        connect()
        ActivityScenario.launch(MainActivity::class.java).use { screen ->
            eventually { "Only on this phone" in screen.reads() && "Dishes, 10 min" in screen.reads() }
            screen.add("Vacuum", "15")
            screen.add("Call the plumber", "0")
            nudge.add("  ", 5)
            eventually { fake.added.size == 2 && screen.reads().count { it == "Complete" } == 2 }
            assertEquals(listOf("Vacuum" to 15, "Call the plumber" to null), fake.added.values.map { it.name to it.minutes })
            assertTrue("${screen.reads()}", "Vacuum, 15 min" in screen.reads() && "not in Asana yet" !in screen.reads())
            assertEquals("a break can ask for it", setOf("Dishes", "Vacuum"), nudge.openChores().map { it.name }.toSet())
            nudge.removeChore(nudge.state.value.chores.first { it.name == "Dishes" }.id)
            eventually { "Only on this phone" !in screen.reads() }
            assertFalse("Your chores" in screen.reads())
        }
    }

    @Test
    fun `added with the PC off, it waits in sight and Android sends it later`() {
        connect()
        ActivityScenario.launch(MainActivity::class.java).use { screen ->
            eventually { "Nothing left on today's list." in screen.reads() }
            fake.dropNext = 1000
            screen.add("Vacuum", "15")
            eventually { screen.reads().any { "1 thing you did is saved" in it } }
            assertTrue("${screen.reads()}", screen.reads().containsAll(listOf("Vacuum, 15 min", "not in Asana yet")))
            assertFalse("Complete" in screen.reads())
            assertEquals(ListenableWorker.Result.retry(), work())
            fake.dropNext = 0
            assertEquals(ListenableWorker.Result.success(), work())
            eventually { "Complete" in screen.reads() && "not in Asana yet" !in screen.reads() }
            assertEquals(1, fake.added.size)
        }
    }

    @Test
    fun `an assistant that can't add it leaves it on the phone, and says so`() {
        fake.canAdd = false
        connect()
        ActivityScenario.launch(MainActivity::class.java).use { screen ->
            screen.add("Vacuum", "15")
            eventually { "Your assistant couldn't add this to Asana, so it's kept on this phone: Vacuum" in screen.reads() }
            assertTrue("${screen.reads()}", "Only on this phone" in screen.reads() && "Vacuum, 15 min" in screen.reads())
            assertEquals(listOf("Vacuum"), nudge.openChores().map { it.name })
            screen.add("vacuum")
            eventually { nudge.assistant.state.value.unsent.isEmpty() }
            assertEquals("not twice", 1, nudge.state.value.chores.size)
            nudge.removeChore(nudge.state.value.chores.single().id)
            eventually { screen.reads().none { "kept on this phone" in it } }
        }
    }

    @Test
    fun `disconnected while something waits, it's on the phone and a break can ask for it`() {
        connect()
        ActivityScenario.launch(MainActivity::class.java).use { screen ->
            fake.dropNext = 1000
            screen.add("Vacuum", "15")
            eventually { "not in Asana yet" in screen.reads() }
            nudge.saveSettings(nudge.settings.copy(assistantAddress = ""))
            eventually { "not in Asana yet" !in screen.reads() }
            assertTrue("${screen.reads()}", "Vacuum, 15 min" in screen.reads())
            assertEquals(listOf("Vacuum"), nudge.openChores().map { it.name })
        }
    }

    @Test
    fun `disconnected again, what you add stays on the phone`() {
        connect()
        nudge.saveSettings(nudge.settings.copy(assistantAddress = ""))
        nudge.add("Vacuum", 15)
        assertEquals(listOf("Vacuum"), nudge.state.value.chores.map { it.name })
        assertTrue(nudge.assistant.state.value.adding.isEmpty())
    }

    // ---- Taps while the list changes ----

    /** A finger comes down now, and the button under it gets the tap. */
    private fun ActivityScenario<MainActivity>.touch(button: String) = onActivity { a ->
        val now = SystemClock.uptimeMillis()
        a.dispatchTouchEvent(MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, 0f, 0f, 0))
        a.dispatchTouchEvent(MotionEvent.obtain(now, now, MotionEvent.ACTION_CANCEL, 0f, 0f, 0))
        a.window.decorView.all().first { it.contentDescription == button || (it is TextView && it.text.toString() == button) }.performClick()
        ShadowLooper.idleMainLooper()
    }

    @Test
    fun `a sync that brings nothing new leaves the rows alone`() {
        fake.tasks = listOf(gym, study)
        fake.ask("q1")
        connect()
        nudge.addChore("Dishes", 10)
        ActivityScenario.launch(MainActivity::class.java).use { screen ->
            val names = listOf("Complete study", "Answer: Question q1", "Remove Dishes")
            fun rows(): List<View?> {
                var found = emptyList<View?>()
                screen.onActivity { a -> found = names.map { name -> a.window.decorView.all().firstOrNull { it.contentDescription == name } } }
                return found
            }
            eventually { null !in rows() && nudge.openChores().size == 3 }   // your list comes a moment before its chores
            ShadowLooper.idleMainLooper()
            val before = rows()
            val reachedAt = nudge.assistant.state.value.reachedAt
            nudge.sync()
            eventually { nudge.assistant.state.value.reachedAt != reachedAt }
            ShadowLooper.idleMainLooper()
            assertTrue(before.zip(rows()).all { (old, new) -> old === new })
        }
    }

    @Test
    fun `a tap right after the list moved completes and removes nothing`() {
        fake.tasks = listOf(gym, study)
        connect()
        nudge.addChore("Dishes", 10)
        ActivityScenario.launch(MainActivity::class.java).use { screen ->
            eventually { "Question q1" !in screen.reads() && "study, 30 min" in screen.reads() }
            fake.ask("q1")
            nudge.sync()
            eventually { "Question q1" in screen.reads() }
            screen.touch("Complete study")
            screen.touch("Remove Dishes")
            // This one stayed where it was, so it counts at once.
            screen.touch("Start laundry")
            eventually { screen.reads().any { "Washing" in it } }
            assertTrue("study, 30 min" in screen.reads() && "Dishes, 10 min" in screen.reads())
            ShadowSystemClock.advanceBy(Duration.ofSeconds(1))
            screen.touch("Remove Dishes")
            assertFalse("Dishes, 10 min" in screen.reads())
            ShadowSystemClock.advanceBy(Duration.ofSeconds(1))
            screen.touch("Complete study")
            eventually { fake.completed.size == 1 }
        }
    }

    @Test
    fun `tapping Undo twice does nothing to the row that comes into view under it`() {
        fake.tasks = listOf(gym, study)
        fake.undoUntil = Instant.now().plusSeconds(30).toString()
        connect()
        nudge.addChore("Dishes", 10)
        ActivityScenario.launch(MainActivity::class.java).use { screen ->
            eventually { "study, 30 min" in screen.reads() }
            ShadowSystemClock.advanceBy(Duration.ofSeconds(1))
            screen.touch("Complete study")
            eventually { fake.completed.size == 1 && "Undo" in screen.reads() }
            ShadowSystemClock.advanceBy(Duration.ofSeconds(1))
            screen.touch("Undo")
            assertFalse("Undo" in screen.reads())
            screen.touch("Remove Dishes")
            screen.touch("Complete Gym")
            assertTrue("${screen.reads()}", "Dishes, 10 min" in screen.reads() && "Gym, 60 min" in screen.reads())
            eventually { fake.completed.isEmpty() }
        }
    }

    @Test
    fun `a question slides over the screen only when its place in the list isn't on it`() {
        connect()
        ActivityScenario.launch(MainActivity::class.java).use {
            fake.ask("q1")
            nudge.sync()
            eventually { shown() != null }
            assertEquals(Notifications.IN_VIEW_CHANNEL, shown()?.channelId)
            val channel = notifications.getNotificationChannel(Notifications.IN_VIEW_CHANNEL)
            assertEquals("a sound, and no banner", NotificationManager.IMPORTANCE_DEFAULT, channel.importance)
        }
        fake.ask("q2")
        nudge.sync()
        eventually { shown("q2") != null }
        assertEquals(Notifications.QUESTION_CHANNEL, shown("q2")?.channelId)
    }

    // ---- A break that the assistant planned for a game ----

    private fun playingOnThePc(ringIn: Long) {
        fake.session = Session(
            "s1", "game", SessionState.PLAYING, startedAt = Instant.now(), ringAt = Instant.now().plusSeconds(ringIn),
            ringQuestionId = "ring-1", chore = SessionChore("101", "Laundry"), snoozesLeft = 2
        )
    }

    @Test
    fun `it rings for the assistant's plan with the PC asleep`() {
        ShadowAlarmManager.setCanScheduleExactAlarms(true)
        playingOnThePc(ringIn = 3600)
        connect()
        eventually { nudge.assistant.state.value.session != null }
        val alarm = app.getSystemService(AlarmManager::class.java).nextAlarmClock
        assertEquals(fake.session!!.ringAt!!.toEpochMilli() / 1000, alarm.triggerTime / 1000)

        fake.dropNext = 1000
        app.now = { Instant.now().plusSeconds(3600) }
        AlarmReceiver().onReceive(app, Intent(Alarms.RING))
        eventually { shown("ring-1") != null }
        val ring = shown("ring-1")!!
        assertEquals(Notifications.RING_CHANNEL, ring.channelId)
        assertEquals(listOf("Doing it", "Snooze", "I've stopped"), ring.actions.map { it.title.toString() })
        AnswerReceiver().onReceive(app, shadowOf(ring.actions[1].actionIntent).savedIntent)
        eventually { shown("ring-1") == null }
        assertNotNull("it rings again in 15 minutes", nudge.assistant.state.value.nextRing)
    }

    @Test
    fun `a break that the assistant has moved by the time it's due rings at its new time`() {
        ShadowAlarmManager.setCanScheduleExactAlarms(true)
        playingOnThePc(ringIn = 600)
        connect()
        eventually { nudge.assistant.state.value.nextRing != null }
        playingOnThePc(ringIn = 7200)
        fake.session = fake.session!!.copy(ringQuestionId = "ring-2")
        app.now = { Instant.now().plusSeconds(600) }
        val checked = nudge.onAlarm()!!
        eventually { checked.isCompleted }
        assertNull(shown("ring-1"))
        val alarm = app.getSystemService(AlarmManager::class.java).nextAlarmClock
        assertEquals(fake.session!!.ringAt!!.toEpochMilli() / 1000, alarm.triggerTime / 1000)
    }

    @Test
    fun `a push that the game closed counts even if the PC is off by then`() {
        ShadowAlarmManager.setCanScheduleExactAlarms(true)
        playingOnThePc(ringIn = 3600)
        connect()
        eventually { nudge.assistant.state.value.nextRing != null }
        fake.dropNext = 1000
        push("session_closed")
        eventually { nudge.assistant.state.value.nextRing == null }
        assertEquals(
            "Game closed",
            shadowOf(notifications).getNotification(Notifications.PLAN_NOTE)!!.extras.getCharSequence(Notification.EXTRA_TITLE).toString()
        )
        assertNull(app.getSystemService(AlarmManager::class.java).nextAlarmClock)
    }

    @Test
    fun `the phone's own timer makes way for a game that the assistant sees`() {
        connect()
        nudge.startPlaying()
        nudge.answer(nudge.state.value.question!!.id, "60")
        playingOnThePc(ringIn = 1800)
        nudge.sync()
        eventually { nudge.state.value.session == null }
        ActivityScenario.launch(MainActivity::class.java).use { screen ->
            val seen = screen.reads()
            assertTrue("$seen", seen.any { it.startsWith("Next break at") && it.endsWith(": Laundry") })
            assertFalse("$seen", "I'm starting to play" in seen)
        }
    }

    @Test
    fun `a task finished in a break counts even if it has left the list since`() {
        fake.tasks = listOf(study)
        connect()
        eventually { nudge.openChores().isNotEmpty() }
        nudge.startPlaying()
        nudge.answer(nudge.state.value.question!!.id, "60")
        app.now = { Instant.now().plusSeconds(3600) }
        nudge.onAlarm()
        nudge.answer(nudge.state.value.question!!.id, "doing")
        fake.tasks = emptyList()
        nudge.sync()
        eventually { nudge.openChores().isEmpty() }
        fake.tasks = listOf(study)
        nudge.answer(nudge.state.value.question!!.id, "completed")
        eventually { fake.completed.isNotEmpty() }
        assertEquals("study (30x2)", fake.completed.values.single().subtask)
    }

    @Test
    fun `a task finished in a break is completed through the assistant`() {
        fake.tasks = listOf(study)
        connect()
        eventually { nudge.openChores().isNotEmpty() }
        nudge.startPlaying()
        nudge.answer(nudge.state.value.question!!.id, "60")
        app.now = { Instant.now().plusSeconds(3600) }
        nudge.onAlarm()
        nudge.answer(nudge.state.value.question!!.id, "doing")
        nudge.answer(nudge.state.value.question!!.id, "completed")
        eventually { fake.completed.isNotEmpty() }
        assertEquals("study (30x2)", fake.completed.values.single().subtask)
    }

    @Test
    fun `disconnecting takes the push address and the list away`() {
        fake.tasks = listOf(gym)
        connect()
        eventually { fake.devices.isNotEmpty() }
        nudge.saveSettings(nudge.settings.copy(assistantAddress = ""))
        eventually { pushes.token == null && nudge.assistant.state.value.list == null }
        assertTrue(nudge.state.value.chores.isEmpty())
    }

    // ---- Reminders ----

    private fun <A : android.app.Activity> ActivityScenario<A>.reads(): List<String> {
        var found = emptyList<String>()
        onActivity { a -> found = a.window.decorView.texts().map { it.text.toString() } }
        return found
    }

    private fun <A : android.app.Activity> ActivityScenario<A>.tap(label: String) = onActivity { a ->
        a.window.decorView.texts().first { it.isClickable && (it.text.toString() == label || it.contentDescription == label) }
            .performClick()
        ShadowLooper.idleMainLooper()
    }

    @Test
    fun `laundry and a deadline are two notifications, and each goes with its question`() {
        fake.ask("wash", "workflow", "dryer", "hang", "snooze")
        fake.ask("bill", "deadline", "completed", "snooze", "dismiss")
        connect()
        eventually { shown("wash") != null && shown("bill") != null }
        assertEquals(listOf("dryer", "hang", "snooze"), shown("wash")!!.actions.map { it.title })
        fake.questions["wash"] = fake.questions.getValue("wash").copy(status = "replaced")
        push("question")
        assertNull(shown("wash"))
        assertNotNull(shown("bill"))
    }

    @Test
    fun `a kind this version has never heard of still shows its buttons and takes the answer`() {
        fake.ask("dish", "dishwasher_tablet", "unload", "later", "broken", "ask_me_tomorrow")
        connect()
        eventually { shown("dish") != null }
        assertEquals(3, shown("dish")!!.actions.size)
        ActivityScenario.launch<QuestionActivity>(QuestionActivity.intent(app, "dish")).use { screen ->
            assertTrue(screen.reads().containsAll(listOf("Question dish", "unload", "later", "broken", "ask_me_tomorrow")))
            screen.tap("ask_me_tomorrow")
            eventually { fake.answers.isNotEmpty() }
        }
        assertEquals("ask_me_tomorrow", fake.answers.single().second.option)
    }

    @Test
    fun `a video asks the same way, with I'm working on the notification and the screen`() {
        fake.session = Session("s1", "video", SessionState.PLAYING, startedAt = Instant.now())
        fake.ask("video", "how_long", "60", "120", "working")
        connect()
        eventually { shown("video") != null }
        assertEquals(listOf("60", "120", "working"), shown("video")!!.actions.map { it.title })
        ActivityScenario.launch(MainActivity::class.java).use { screen ->
            eventually { "You're watching a video" in screen.reads() }
        }
        ActivityScenario.launch<QuestionActivity>(QuestionActivity.intent(app, "video")).use { screen ->
            assertTrue("${screen.reads()}", screen.reads().containsAll(listOf("60", "120", "working")))
            screen.tap("working")
            eventually { fake.answers.isNotEmpty() }
        }
        assertEquals("working", fake.answers.single().second.option)
        assertNull(nudge.assistant.state.value.nextRing)
    }

    @Test
    fun `I'm working ends the video, and its screen closes with nothing left to ask`() {
        fake.session = Session("s1", "video", SessionState.PLAYING, startedAt = Instant.now())
        fake.ask("video", "how_long", "60", "120", "working")
        connect()
        eventually { shown("video") != null && nudge.assistant.state.value.session != null }
        // What the assistant answers with: no session, and no question.
        fake.session = null
        ActivityScenario.launch<QuestionActivity>(QuestionActivity.intent(app, "video")).use { screen ->
            screen.onActivity { a ->
                a.window.decorView.texts().first { it.text.toString() == "working" }.performClick()
                eventually { a.isFinishing }
            }
        }
        eventually { nudge.assistant.state.value.session == null && shown("video") == null }
        val state = nudge.assistant.state.value
        assertTrue("$state", state.questions.isEmpty() && state.unsent.isEmpty() && !state.notTaken && state.plan.note == null)
        ActivityScenario.launch(MainActivity::class.java).use { screen ->
            eventually { "I'm starting to play" in screen.reads() }
            assertFalse("${screen.reads()}", screen.reads().any { "video" in it })
        }
    }

    @Test
    fun `a kind of session and a choice this version has never heard of don't get in the way`() {
        fake.session = Session("s1", "podcast", "buffering", startedAt = Instant.now(), ringAt = Instant.now().plusSeconds(600))
        fake.ask("long", "how_long", "60", "until_it_ends")
        connect()
        eventually { shown("long") != null }
        ActivityScenario.launch(MainActivity::class.java).use { screen -> eventually { "Question long" in screen.reads() } }
        assertNull("only a game or a video that's playing rings", nudge.assistant.state.value.nextRing)
        ActivityScenario.launch<QuestionActivity>(QuestionActivity.intent(app, "long")).use { screen ->
            screen.tap("until_it_ends")
            eventually { fake.answers.isNotEmpty() }
        }
        eventually { nudge.assistant.state.value.run { questions.isEmpty() && unsent.isEmpty() } && shown("long") == null }
        assertEquals("until_it_ends", fake.answers.single().second.option)
    }

    @Test
    fun `answering one question on its screen doesn't open another that's waiting`() {
        fake.ask("wash", "workflow", "dryer", "hang", "snooze")
        fake.ask("bill", "deadline", "completed", "snooze", "dismiss")
        connect()
        eventually { shown("wash") != null }
        ActivityScenario.launch<QuestionActivity>(QuestionActivity.intent(app, "wash")).use { screen ->
            assertTrue("Question wash" in screen.reads())
            screen.onActivity { a ->
                a.window.decorView.texts().first { it.text.toString() == "hang" }.performClick()
                eventually { a.isFinishing }
            }
        }
        assertEquals("wash", fake.answers.single().first)
        assertNotNull(shown("bill"))
    }

    @Test
    fun `an overfull day lets you move other tasks that are due today, not only the ones it suggests`() {
        val read = study.copy(pick = Pick("read", 30, "read (30)"))
        // The assistant only moves what's due today.
        val late = Task("3", "Vacuum", 20, dueOn = "2026-12-22")
        fake.tasks = listOf(gym, late, study, read)
        fake.others = listOf(Task("4", "Call mom", dueOn = "2026-12-23"), Task("5", "Paint", 30, dueOn = "2026-12-23", blocked = true))
        fake.ask("full", "morning", "move", "keep")
        // Moved to a later day in Asana since it asked, which doesn't make that day today.
        fake.questions["full"] = fake.questions.getValue("full").copy(tasks = listOf(gym.copy(dueOn = "2026-12-30")))
        connect()
        eventually { nudge.assistant.state.value.list != null && shown("full") != null }
        ActivityScenario.launch<QuestionActivity>(QuestionActivity.intent(app, "full")).use { screen ->
            val seen = screen.reads()
            assertEquals("$seen", listOf("Gym, 60 min", "Or pick others", "Research, 120 min", "Paint, 30 min"), seen.drop(1).take(4))
            assertFalse("$seen", seen.any { "Vacuum" in it || "Call mom" in it })
            screen.tap("Gym, 60 min")
            screen.tap("Research, 120 min")
            screen.tap("move")
        }
        eventually { fake.answers.isNotEmpty() }
        assertEquals(listOf(study.gid), fake.answers.single().second.taskGids)
    }

    @Test
    fun `the morning brief lists the day, and a deadline links to its task in Asana only`() {
        fake.ask("day", "brief", "ok")
        fake.questions["day"] = fake.questions.getValue("day").copy(tasks = listOf(gym, study))
        fake.ask("bill", "deadline", "completed")
        fake.questions["bill"] = fake.questions.getValue("bill").copy(tasks = listOf(gym.copy(url = "https://app.asana.com/0/1/1")))
        connect()
        eventually { shown("day") != null && nudge.assistant.state.value.list != null }
        ActivityScenario.launch<QuestionActivity>(QuestionActivity.intent(app, "day")).use { screen ->
            assertTrue(screen.reads().containsAll(listOf("Gym, 60 min, late since Dec 21", "Research: study, 30 min", "ok")))
            assertFalse("Open in Asana" in screen.reads())
        }
        ActivityScenario.launch<QuestionActivity>(QuestionActivity.intent(app, "bill")).use { screen ->
            screen.tap("Open in Asana")
            assertEquals("https://app.asana.com/0/1/1", shadowOf(app).nextStartedActivity.dataString)
        }
        listOf("http://app.asana.com/1", "https://app.asana.com.evil.example/1", "https://x@app.asana.com/1", "javascript:1", null)
            .forEach { assertNull(it, AsanaLink.of(it)) }
    }

    @Test
    fun `what finished while you're out says that it goes off once you're home`() {
        val done = Instant.now().minusSeconds(600)
        fake.workflows += Workflow("7", "laundry", "Washing", done, waitsForYou = true)
        fake.timers["t1"] = HouseTimer("t1", "Water", done, waitsForYou = true)
        fake.timers["t2"] = HouseTimer("t2", "Parking", done.plusSeconds(1200))
        connect()
        ActivityScenario.launch(MainActivity::class.java).use { screen ->
            eventually { "Washing, done. Goes off once you're home" in screen.reads() }
            assertTrue("Water, done. Goes off once you're home" in screen.reads())
            assertTrue(screen.reads().any { it.startsWith("Parking, until") })
        }
    }

    @Test
    fun `a washer you dismissed is still there, with when it reminds you again`() {
        fake.workflows += Workflow("7", "laundry", "Washer's done.", questionId = "washer")
        fake.ask("washer", "workflow", "dryer", "snooze", "Dismiss")
        fake.onAnswer = { fake.workflows[0] = fake.workflows[0].copy(dueAt = Instant.now().plusSeconds(7200), questionId = null) }
        connect()
        ActivityScenario.launch<QuestionActivity>(QuestionActivity.intent(app, "washer")).use { it.tap("Dismiss") }
        ActivityScenario.launch(MainActivity::class.java).use { screen ->
            eventually { screen.reads().any { it.startsWith("Washer's done. Reminds you again at") } }
            assertTrue(nudge.assistant.state.value.questions.isEmpty())
        }
    }

    /** The question that a tap opened. */
    private fun opened(): String? = shadowOf(app).peekNextStartedActivity()?.extras?.getString("question_id")

    @Test
    fun `a new load starts while the last one waits to be put away, and each can be updated`() {
        fake.workflows += Workflow("7", "laundry", "Waiting to be put away", Instant.now().plusSeconds(7200), canAsk = true)
        connect()
        ActivityScenario.launch(MainActivity::class.java).use { screen ->
            eventually { screen.reads().any { it.startsWith("Waiting to be put away, until") } }
            screen.tap("Start laundry")
            eventually { screen.reads().any { it.startsWith("Washing, until") } }
            assertEquals("Laundry started. You'll hear when it's time to move it.", ShadowToast.getTextOfLatestToast())
            assertEquals(2, screen.reads().count { it == "Update" })
            screen.touchNext("Update: Waiting to be put away")
            eventually { opened() == "load-7" }
        }
        fake.onAnswer = { fake.workflows.removeAt(0) }
        ActivityScenario.launch<QuestionActivity>(QuestionActivity.intent(app, "load-7")).use { it.tap("put_away") }
        ActivityScenario.launch(MainActivity::class.java).use { screen ->
            eventually { screen.reads().count { it == "Update" } == 1 }
            assertFalse(screen.reads().any { it.startsWith("Waiting to be put away") })
        }
    }

    @Test
    fun `Start laundry with the washer in use asks about the load that's in it`() {
        fake.workflows += Workflow("7", "laundry", "Washer's done.", questionId = "load-7", canAsk = true)
        fake.ask("load-7", "workflow", "dryer", "Dismiss")
        connect()
        ActivityScenario.launch(MainActivity::class.java).use { screen ->
            eventually { "Washer's done. Waiting for you" in screen.reads() }
            screen.tap("Start laundry")
            eventually { opened() == "load-7" }
            assertEquals(1, fake.workflows.size)
        }
    }

    @Test
    fun `an older assistant only says that a load is going, and a load that's gone changes nothing`() {
        fake.workflows += Workflow("7", "laundry", "Washing", Instant.now().plusSeconds(1800))
        connect()
        ActivityScenario.launch(MainActivity::class.java).use { screen ->
            eventually { screen.reads().any { it.startsWith("Washing, until") } }
            assertFalse("Update" in screen.reads())
            screen.tap("Start laundry")
            eventually { ShadowToast.getTextOfLatestToast() == "A load is already going: Washing" }
            fake.workflows[0] = fake.workflows[0].copy(canAsk = true)
            nudge.assistant.sync()
            eventually { "Update" in screen.reads() }
            fake.workflows.clear()
            screen.touchNext("Update: Washing")
            eventually { ShadowToast.getTextOfLatestToast() == "Your assistant didn't accept that." }
            eventually { screen.reads().none { it.startsWith("Washing") } }
        }
    }

    @Test
    fun `starting laundry shows it running, and with the PC off it says nothing was started`() {
        connect()
        ActivityScenario.launch(MainActivity::class.java).use { screen ->
            screen.tap("Start laundry")
            eventually { screen.reads().any { it.startsWith("Washing, until") } }
            assertEquals(1, fake.workflows.size)
            fake.dropNext = 1000
            screen.tap("Start laundry")
            eventually { ShadowToast.getTextOfLatestToast()?.startsWith("Your assistant can't be reached") == true }
            assertTrue("never saved for later", nudge.assistant.state.value.unsent.isEmpty())
        }
    }

    // ---- The controls ----

    @Test
    fun `I'm free opens a suggestion, and Something else brings the next one`() {
        connect()
        ActivityScenario.launch(MainActivity::class.java).use { screen ->
            fake.ask("idea", "nudge", "doing", "another")
            screen.tap("I'm free")
            eventually { shadowOf(app).peekNextStartedActivity()?.component?.className?.endsWith("QuestionActivity") == true }
        }
        ActivityScenario.launch<QuestionActivity>(QuestionActivity.intent(app, "idea")).use { screen ->
            fake.onAnswer = { fake.ask("idea-2", "nudge", "doing", "another") }
            screen.tap("another")
            eventually { "Question idea-2" in screen.reads() }
        }
    }

    @Test
    fun `the assistant's screen shows its status, rests, and shows what it kept after a change`() {
        fake.ask("old", "notice", "ok")
        connect()
        ActivityScenario.launch(HouseActivity::class.java).use { screen ->
            eventually { screen.reads().any { it.lines().first() == "Nudges today: 2" } }
            assertTrue("From 10:30 PM" in screen.reads())
            eventually { "Question old" in screen.reads() }
            screen.tap("Rest for 2 hours")
            eventually { screen.reads().any { it.startsWith("Resting until") } }
            screen.tap("What it has learned")
            eventually { fake.controls.any { it.second == """{"nudge_engine":"learned"}""" } }
            assertEquals("PUT /v1/rest" to """{"minutes":120}""", fake.controls.first())
        }
    }

    @Test
    fun `the assistant's screen says whether it is set up to wake the phone`() {
        val status = fake.status
        connect()
        mapOf("on" to "is set up to wake", "off" to "has no Firebase key", "refused" to "Google didn't accept", "later" to null).forEach { (pushes, line) ->
            fake.status = status.replace(""""pushes": "on"""", """"pushes": "$pushes"""")
            ActivityScenario.launch(HouseActivity::class.java).use { screen ->
                eventually { screen.reads().any { it.startsWith("Nudges today") } }
                val shown = screen.reads().first { it.startsWith("Nudges today") }
                assertEquals(shown, line, listOf("is set up to wake", "has no Firebase key", "Google didn't accept").firstOrNull { it in shown })
            }
        }
    }

    @Test
    fun `with the PC off the switches say so and stay as they were`() {
        connect()
        fake.dropNext = 1000
        ActivityScenario.launch(HouseActivity::class.java).use { screen ->
            eventually { ShadowToast.getTextOfLatestToast()?.startsWith("Your assistant can't be reached") == true }
            assertTrue(screen.reads().any { it == "Reached just now" })
            screen.onActivity { assertFalse(it.findViewById<View>(R.id.quietStart).isEnabled) }
        }
    }

    private fun title() = shown()?.extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString()
}
