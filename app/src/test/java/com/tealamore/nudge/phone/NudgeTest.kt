package com.tealamore.nudge.phone

import android.Manifest
import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.provider.Settings
import androidx.test.core.app.ApplicationProvider
import com.tealamore.nudge.NudgeApp
import com.tealamore.nudge.assistant.TestSealer
import com.tealamore.nudge.contract.Kind
import com.tealamore.nudge.contract.Opt
import kotlinx.coroutines.runBlocking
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
import java.time.Duration
import java.time.Instant

/** The rules joined to Android's alarms and notifications, with a clock the test moves. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33, 36])
class NudgeTest {

    private val app = ApplicationProvider.getApplicationContext<NudgeApp>()
    private val notifications = app.getSystemService(NotificationManager::class.java)
    private val alarms = shadowOf(app.getSystemService(AlarmManager::class.java))
    private var now = Instant.parse("2026-12-24T01:00:00Z")
    private val nudge get() = app.nudge

    @Before
    fun setUp() {
        ShadowAlarmManager.setCanScheduleExactAlarms(true)
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        app.now = { now }
        hideSensitive(app, true)
        nudge.addChore("Laundry", 10)
    }

    private fun pass(minutes: Long) {
        now += Duration.ofMinutes(minutes)
        runBlocking { nudge.onAlarm()?.join() }
    }

    private fun tap(option: String) = nudge.answer(nudge.state.value.question!!.id, option)

    private fun playUntilTold() {
        nudge.startPlaying()
        pass(30)
    }

    private fun shown(id: Int): Notification? = shadowOf(notifications).getNotification(id)

    private fun Notification.title() = extras.getCharSequence(Notification.EXTRA_TITLE).toString()

    private fun Notification.press(label: String) {
        val intent = shadowOf(actions.first { it.title == label }.actionIntent).savedIntent
        AnswerReceiver().onReceive(app, intent)
    }

    @Test
    fun `I'm starting to play shows nothing and sets one alarm, also for a phone that's asleep`() {
        nudge.startPlaying()
        assertNull(shown(Notifications.QUESTION))
        val alarm = alarms.scheduledAlarms.single()
        assertEquals((now + Duration.ofMinutes(30)).toEpochMilli(), alarm.triggerAtMs)
        assertTrue(alarm.isAllowWhileIdle)
        assertNull("it isn't an alarm clock", app.getSystemService(AlarmManager::class.java).nextAlarmClock)
    }

    @Test
    fun `30 minutes in it's an ordinary notification, not a ring`() {
        playUntilTold()
        val told = shown(Notifications.QUESTION)!!
        assertEquals("You've been playing for 30 minutes. Start laundry?", told.title())
        assertEquals(listOf("Doing it", "Dismiss"), told.actions.map { it.title })
        assertEquals(Notifications.QUESTION_CHANNEL, told.channelId)
        assertEquals(0, told.flags and Notification.FLAG_INSISTENT)
        assertNull(told.fullScreenIntent)
        assertNull(notifications.getNotificationChannel("ring"))
        assertNull(nudge.state.value.session)
    }

    @Test
    fun `the alarm reaches the app through its receiver`() {
        nudge.startPlaying()
        now += Duration.ofMinutes(30)
        AlarmReceiver().onReceive(app, Intent(Alarms.TICK))
        val end = System.nanoTime() + Duration.ofSeconds(10).toNanos()
        while (shown(Notifications.QUESTION) == null && System.nanoTime() < end) Thread.sleep(10)
        assertNotNull(shown(Notifications.QUESTION))
    }

    @Test
    fun `Dismiss is the end of it, with no other alarm`() {
        playUntilTold()
        shown(Notifications.QUESTION)!!.press("Dismiss")
        assertNull(shown(Notifications.QUESTION))
        assertTrue(alarms.scheduledAlarms.isEmpty())
    }

    @Test
    fun `an alarm that goes off twice tells you once`() {
        nudge.startPlaying()
        now += Duration.ofMinutes(30)
        val first = nudge.onAlarm()
        val second = nudge.onAlarm()
        runBlocking { first?.join(); second?.join() }
        val told = nudge.state.value.question!!.id
        pass(0)
        assertEquals(told, nudge.state.value.question?.id)
    }

    @Test
    fun `a double tap and an old notification do nothing`() {
        playUntilTold()
        val told = shown(Notifications.QUESTION)!!
        told.press("Doing it")
        val after = nudge.state.value
        told.press("Doing it")
        told.press("Dismiss")
        assertEquals(after, nudge.state.value)
    }

    @Test
    fun `stopping clears the alarm`() {
        nudge.startPlaying()
        nudge.stopPlaying()
        assertTrue(alarms.scheduledAlarms.isEmpty())
        pass(30)
        assertNull(shown(Notifications.QUESTION))
    }

    @Test
    fun `a restart sets the alarm again from what was saved`() {
        nudge.startPlaying()
        val tellAt = nudge.state.value.session!!.tellAt!!
        // What a restart does: the alarms are gone and the app starts from its files.
        alarms.scheduledAlarms.clear()
        val restarted = Nudge(app, { TestSealer() }, { NoPushes }) { now }
        restarted.restore()
        assertEquals(tellAt.toEpochMilli(), alarms.scheduledAlarms.single().triggerAtMs)
    }

    @Test
    fun `a restart brings the notification back, without a sound`() {
        playUntilTold()
        notifications.cancelAll()
        val restarted = Nudge(app, { TestSealer() }, { NoPushes }) { now + Duration.ofMinutes(1) }
        restarted.restore()
        assertEquals("You've been playing for 30 minutes. Start laundry?", shown(Notifications.QUESTION)?.title())
    }

    @Test
    fun `an update or a restart reaches the app through its receiver`() {
        playUntilTold()
        notifications.cancelAll()
        RestartReceiver().onReceive(app, Intent(Intent.ACTION_BOOT_COMPLETED))
        assertNotNull(shown(Notifications.QUESTION))
    }

    @Test
    fun `a new time zone keeps the alarm at the same moment`() {
        nudge.startPlaying()
        val before = alarms.scheduledAlarms.map { it.triggerAtMs }.toSet()
        RestartReceiver().onReceive(app, Intent(Intent.ACTION_TIMEZONE_CHANGED))
        assertEquals(before, alarms.scheduledAlarms.map { it.triggerAtMs }.toSet())
    }

    @Test
    fun `with notifications off nothing crashes, the question waits, and the app says so`() {
        shadowOf(app).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        shadowOf(notifications).setNotificationsEnabled(false)
        playUntilTold()
        assertNull(shown(Notifications.QUESTION))
        assertEquals(Kind.NUDGE, nudge.state.value.question?.kind)
        assertTrue(Problem.NOTIFICATIONS_OFF in Problem.find(app))
    }

    @Test
    fun `without exact alarms it still sets one`() {
        ShadowAlarmManager.setCanScheduleExactAlarms(false)
        nudge.startPlaying()
        assertEquals((now + Duration.ofMinutes(30)).toEpochMilli(), alarms.scheduledAlarms.single().triggerAtMs)
    }

    @Test
    fun `on a phone that shows notifications in full while locked, none of them names a chore`() {
        hideSensitive(app, false)
        playUntilTold()
        assertEquals("Time for a check-in", shown(Notifications.QUESTION)!!.title())
        assertNull(shown(Notifications.QUESTION)!!.actions)
        assertFalse(shown(Notifications.QUESTION)!!.extras.toString().contains("laundry", ignoreCase = true))
        tap("doing")
        assertEquals("Time for a check-in", shown(Notifications.QUESTION)!!.title())

        nudge.saveSettings(nudge.settings.copy(showOnLockScreen = true))
        assertEquals("what's up already changes too", "Doing: Laundry", shown(Notifications.QUESTION)!!.title())
    }

    @Test
    fun `a locked screen that hides private notifications shows no chore`() {
        playUntilTold()
        val public = shown(Notifications.QUESTION)!!.publicVersion
        assertEquals(Notification.VISIBILITY_PRIVATE, shown(Notifications.QUESTION)!!.visibility)
        assertEquals("Time for a check-in", public.extras.getCharSequence(Notification.EXTRA_TITLE).toString())
        assertFalse(public.extras.toString().contains("laundry", ignoreCase = true))
    }

    @Test
    fun `no other app can change what a button does`() {
        playUntilTold()
        val told = shown(Notifications.QUESTION)!!
        val intents = told.actions.map { it.actionIntent } + told.contentIntent
        intents.forEach { pending ->
            assertTrue(pending.isImmutable)
            assertEquals(app.packageName, shadowOf(pending).savedIntent.component?.packageName)
        }
    }

    @Test
    fun `a chore already on the list isn't added twice`() {
        nudge.addChore(" laundry ", 20)
        nudge.addChore("  ", 20)
        assertEquals(1, nudge.state.value.chores.size)
        nudge.removeChore(nudge.state.value.chores.single().id)
        assertTrue(nudge.state.value.chores.isEmpty())
    }

    @Test
    fun `Doing it goes on without a sound, and Done is the end of it`() {
        playUntilTold()
        tap(Opt.DOING)
        assertEquals(Notifications.SILENT_CHANNEL, shown(Notifications.QUESTION)?.channelId)
        tap(Opt.COMPLETED)
        assertNull(shown(Notifications.QUESTION))
        assertFalse(nudge.openChores().any { it.name == "Laundry" })
    }
}

/** The phone's own setting for what its lock screen shows of a notification. */
fun hideSensitive(context: Context, hide: Boolean) {
    Settings.Secure.putInt(context.contentResolver, "lock_screen_allow_private_notifications", if (hide) 0 else 1)
}
