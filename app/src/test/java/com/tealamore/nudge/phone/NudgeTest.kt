package com.tealamore.nudge.phone

import android.Manifest
import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.provider.Settings
import androidx.test.core.app.ApplicationProvider
import com.tealamore.nudge.NudgeApp
import com.tealamore.nudge.assistant.TestSealer
import com.tealamore.nudge.contract.Kind
import com.tealamore.nudge.contract.Opt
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
        Settings.System.putString(app.contentResolver, Settings.System.ALARM_ALERT, "content://media/alarm/1")
        nudge.addChore("Laundry", 10)
    }

    private fun pass(minutes: Long) {
        now += Duration.ofMinutes(minutes)
        AlarmReceiver().onReceive(app, Intent(Alarms.RING))
    }

    private fun tap(option: String) = nudge.answer(nudge.state.value.question!!.id, option)

    private fun playUntilRing() {
        nudge.startPlaying()
        tap("60")
        pass(60)
    }

    private fun shown(id: Int): Notification? = shadowOf(notifications).getNotification(id)

    private fun Notification.title() = extras.getCharSequence(Notification.EXTRA_TITLE).toString()

    private fun Notification.press(label: String) {
        val intent = shadowOf(actions.first { it.title == label }.actionIntent).savedIntent
        AnswerReceiver().onReceive(app, intent)
    }

    @Test
    fun `a plan sets the kind of alarm that rings in deep sleep`() {
        nudge.startPlaying()
        tap("60")
        val clock = app.getSystemService(AlarmManager::class.java).nextAlarmClock
        assertEquals((now + Duration.ofMinutes(60)).toEpochMilli(), clock.triggerTime)
    }

    @Test
    fun `the ring repeats, plays as an alarm and opens over the lock screen`() {
        playUntilRing()
        val ring = shown(Notifications.QUESTION)!!
        assertTrue(ring.flags and Notification.FLAG_INSISTENT != 0)
        assertEquals(Notification.CATEGORY_ALARM, ring.category)
        assertNotNull(ring.fullScreenIntent)
        val channel = notifications.getNotificationChannel(ring.channelId)
        assertEquals(AudioAttributes.USAGE_ALARM, channel.audioAttributes.usage)
        assertEquals(NotificationManager.IMPORTANCE_HIGH, channel.importance)
        assertEquals(listOf("Doing it", "Snooze 15 min", "Not this"), ring.actions.map { it.title })
    }

    @Test
    fun `the heads-up is silent and goes away when it rings`() {
        nudge.startPlaying()
        tap("60")
        pass(50)
        val note = shown(Notifications.NOTE)!!
        assertEquals(Notifications.SILENT_CHANNEL, note.channelId)
        pass(10)
        assertNull(shown(Notifications.NOTE))
    }

    @Test
    fun `Snooze on the notification stops the ring and sets the next alarm`() {
        playUntilRing()
        shown(Notifications.QUESTION)!!.press("Snooze 15 min")
        assertNull(shown(Notifications.QUESTION))
        val clock = app.getSystemService(AlarmManager::class.java).nextAlarmClock
        assertEquals((now + Duration.ofMinutes(15)).toEpochMilli(), clock.triggerTime)
    }

    @Test
    fun `a double tap and an old notification do nothing`() {
        playUntilRing()
        val ring = shown(Notifications.QUESTION)!!
        ring.press("Snooze 15 min")
        val after = nudge.state.value
        ring.press("Snooze 15 min")
        ring.press("Doing it")
        assertEquals(after, nudge.state.value)
    }

    @Test
    fun `stopping clears the alarms and the question`() {
        playUntilRing()
        nudge.stopPlaying()
        assertNull(shown(Notifications.QUESTION))
        assertTrue(alarms.scheduledAlarms.isEmpty())
    }

    @Test
    fun `a restart sets the alarm again from what was saved`() {
        nudge.startPlaying()
        tap("60")
        val ringAt = nudge.state.value.session!!.ringAt!!
        // What a restart does: the alarms are gone and the app starts from its files.
        alarms.scheduledAlarms.clear()
        val restarted = Nudge(app, { TestSealer() }, { NoPushes }) { now }
        restarted.restore()
        assertEquals(ringAt.toEpochMilli(), alarms.scheduledAlarms.maxOf { it.triggerAtMs })
        assertEquals("Laundry", restarted.state.value.session?.chore?.name)
    }

    @Test
    fun `a restart while it was ringing rings again`() {
        playUntilRing()
        notifications.cancelAll()
        val restarted = Nudge(app, { TestSealer() }, { NoPushes }) { now + Duration.ofMinutes(1) }
        restarted.restore()
        assertEquals(Notification.CATEGORY_ALARM, shown(Notifications.QUESTION)?.category)
    }

    @Test
    fun `an update or a restart reaches the app through its receiver`() {
        playUntilRing()
        notifications.cancelAll()
        RestartReceiver().onReceive(app, Intent(Intent.ACTION_BOOT_COMPLETED))
        assertNotNull(shown(Notifications.QUESTION))
    }

    @Test
    fun `a new time zone keeps the alarm at the same moment`() {
        nudge.startPlaying()
        tap("120")
        val before = alarms.scheduledAlarms.map { it.triggerAtMs }.toSet()
        RestartReceiver().onReceive(app, Intent(Intent.ACTION_TIMEZONE_CHANGED))
        assertEquals(before, alarms.scheduledAlarms.map { it.triggerAtMs }.toSet())
    }

    @Test
    fun `with notifications off nothing crashes, the question waits, and the app says so`() {
        shadowOf(app).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        shadowOf(notifications).setNotificationsEnabled(false)
        playUntilRing()
        assertNull(shown(Notifications.QUESTION))
        assertEquals(Kind.TIME_UP, nudge.state.value.question?.kind)
        assertTrue(Problem.NOTIFICATIONS_OFF in Problem.find(app))
    }

    @Test
    fun `without exact alarms it still sets one, and the app says it may be late`() {
        ShadowAlarmManager.setCanScheduleExactAlarms(false)
        nudge.startPlaying()
        tap("60")
        assertFalse(alarms.scheduledAlarms.isEmpty())
        assertTrue(Problem.ALARMS_OFF in Problem.find(app))
    }

    @Test
    fun `on a phone that shows notifications in full while locked, none of them names a chore`() {
        hideSensitive(app, false)
        playUntilRing()
        val ring = shown(Notifications.QUESTION)!!
        assertEquals("Time for a break", ring.title())
        assertEquals(listOf("Doing it", "Snooze 15 min", "Not this"), ring.actions.map { it.title })
        assertFalse(ring.extras.toString().contains("Laundry"))
        tap("doing")
        assertEquals("Time for a check-in", shown(Notifications.QUESTION)!!.title())
        assertNull(shown(Notifications.QUESTION)!!.actions)
        nudge.stopPlaying()
        assertEquals("When you're ready: Laundry", nudge.state.value.note)
        assertEquals("Open Nudge for a note", shown(Notifications.NOTE)!!.title())

        nudge.saveSettings(nudge.settings.copy(showOnLockScreen = true))
        assertEquals("what's up already changes too", "When you're ready: Laundry", shown(Notifications.NOTE)!!.title())
        playUntilRing()
        assertEquals("Pause for this, then come back: Laundry", shown(Notifications.QUESTION)!!.title())
    }

    @Test
    fun `the heads-up names nothing, so it always shows`() {
        hideSensitive(app, false)
        nudge.startPlaying()
        tap("60")
        pass(50)
        assertEquals("10 minutes left, find a place to save.", shown(Notifications.NOTE)!!.title())
    }

    @Test
    fun `an alarm sound set to none is a problem the app names`() {
        assertFalse(Problem.ALARM_SOUND_NONE in Problem.find(app))
        Settings.System.putString(app.contentResolver, Settings.System.ALARM_ALERT, null)
        assertTrue(Problem.ALARM_SOUND_NONE in Problem.find(app))
    }

    @Test
    fun `a locked screen that hides private notifications shows no chore`() {
        playUntilRing()
        val public = shown(Notifications.QUESTION)!!.publicVersion
        assertEquals(Notification.VISIBILITY_PRIVATE, shown(Notifications.QUESTION)!!.visibility)
        assertEquals("Time for a break", public.extras.getCharSequence(Notification.EXTRA_TITLE).toString())
        assertFalse(public.extras.toString().contains("Laundry"))
    }

    @Test
    fun `no other app can change what a button does`() {
        playUntilRing()
        val ring = shown(Notifications.QUESTION)!!
        val intents = ring.actions.map { it.actionIntent } + ring.contentIntent + ring.fullScreenIntent
        intents.forEach { pending ->
            assertTrue(pending.isImmutable)
            assertEquals(app.packageName, shadowOf(pending).savedIntent.component?.packageName)
        }
        assertTrue("Not this lists chores", ring.actions.last().isAuthenticationRequired)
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
    fun `Done on something typed asks how long again with a normal notification`() {
        playUntilRing()
        tap(Opt.DOING)
        assertEquals(Notifications.SILENT_CHANNEL, shown(Notifications.QUESTION)?.channelId)
        tap(Opt.COMPLETED)
        assertEquals(Notifications.QUESTION_CHANNEL, shown(Notifications.QUESTION)?.channelId)
    }
}

/** The phone's own setting for what its lock screen shows of a notification. */
fun hideSensitive(context: Context, hide: Boolean) {
    Settings.Secure.putInt(context.contentResolver, "lock_screen_allow_private_notifications", if (hide) 0 else 1)
}
