package com.tealamore.nudge.ui

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.util.Log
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
import com.tealamore.nudge.NudgeApp
import com.tealamore.nudge.R
import com.tealamore.nudge.assistant.FakeAssistant
import com.tealamore.nudge.assistant.Link
import com.tealamore.nudge.assistant.TestSealer
import com.tealamore.nudge.phone.AnswerReceiver
import com.tealamore.nudge.phone.Notifications
import com.tealamore.nudge.phone.SendWorker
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
import org.robolectric.shadows.ShadowLog
import org.robolectric.shadows.ShadowLooper
import java.time.Instant
import java.util.concurrent.Executors

/** The whole app against a fake assistant over real HTTP: settings, screens, notifications, retries. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = PIXEL_7A)
class ConnectedTest {

    private val app = ApplicationProvider.getApplicationContext<NudgeApp>()
    private val notifications = app.getSystemService(NotificationManager::class.java)
    private val fake = FakeAssistant()
    private val nudge get() = app.nudge
    private val asked get() = nudge.assistant.state.value.question

    @Before
    fun setUp() {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        hideSensitive(app, true)
        app.sealer = TestSealer()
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

    private fun shown(): Notification? = shadowOf(notifications).getNotification(Notifications.ASSISTANT_QUESTION)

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
            fake.ask("q2", "blocked_by", "shower", "hungry", "tired", "other", "not_today", "out")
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
        eventually { asked?.id == "q2" && shown() != null }
        assertEquals(300_000L, shown()!!.timeoutAfter)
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
}
