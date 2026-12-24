package com.tealamore.nudge.phone

import android.Manifest
import android.app.NotificationManager
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageInstaller
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.work.WorkManager
import androidx.work.testing.WorkManagerTestInitHelper
import com.tealamore.nudge.NudgeApp
import com.tealamore.nudge.assistant.FakeAssistant
import com.tealamore.nudge.assistant.TestSealer
import com.tealamore.nudge.ui.MainActivity
import com.tealamore.nudge.ui.PIXEL_7A
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.time.Duration
import java.time.Instant
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** The app updating itself, against a fake assistant over real HTTP, up to handing Android the build. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = PIXEL_7A)
class UpdaterTest {

    private val app = ApplicationProvider.getApplicationContext<NudgeApp>()
    private val fake = FakeAssistant()
    private val nudge get() = app.nudge
    private var now = Instant.parse("2026-12-24T01:00:00Z")
    private val sessions get() = app.packageManager.packageInstaller.allSessions
    private val notice
        get() = shadowOf(app.getSystemService(NotificationManager::class.java)).getNotification(Notifications.UPDATE)

    @Before
    fun setUp() {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        app.now = { now }
        app.sealer = TestSealer()
        app.pushAddress = NoPushes
        app.buildNumber = 41
        WorkManagerTestInitHelper.initializeTestWorkManager(app)
        nudge.saveSettings(nudge.settings.copy(assistantAddress = fake.server.url("/").toString()), fake.key)
        offer(42)
    }

    @After
    fun tearDown() = fake.close()

    private fun offer(version: Int, name: String = app.packageName, inside: Int = version) {
        val bytes = "build $version".toByteArray()
        fake.offer(version, bytes)
        val file = File(app.cacheDir, "updates/$version-${fake.build!!.second.sha256!!.take(12)}.apk")
        val info = PackageInfo().apply { packageName = name; longVersionCode = inside.toLong() }
        shadowOf(app.packageManager).setPackageArchiveInfo(file.path, info)
    }

    /** Off the main thread, as Android runs it. */
    private fun run(): Boolean {
        var again: Boolean? = null
        thread { again = nudge.updater.run() }.join(20_000)
        return again!!
    }

    private fun tell(status: Int, confirm: Intent? = null) = UpdateReceiver().onReceive(
        app, Intent().putExtra(PackageInstaller.EXTRA_STATUS, status).putExtra(Intent.EXTRA_INTENT, confirm)
    )

    @Test
    fun `a newer build is handed to Android once`() {
        assertFalse(run())
        assertEquals(1, sessions.size)
        assertEquals(app.packageName, sessions.single().appPackageName)
        assertFalse(run())
        assertEquals("not again the same day", 1, sessions.size)
    }

    @Test
    fun `it waits until after a ring, and never downloads it twice`() {
        nudge.startPlaying()
        nudge.answer(nudge.state.value.question!!.id, "60")
        now += Duration.ofMinutes(50)
        assertTrue(run())
        assertEquals(0, sessions.size)
        nudge.stopPlaying()
        assertFalse(run())
        assertEquals(1, sessions.size)
        val paths = generateSequence { fake.server.takeRequest(10, TimeUnit.MILLISECONDS) }.map { it.path!! }
        assertEquals(1, paths.count { it.endsWith("/file") })
    }

    @Test
    fun `it waits while you're looking at the app`() {
        ActivityScenario.launch(MainActivity::class.java).use { assertTrue(run()) }
        assertFalse(run())
        assertEquals(1, sessions.size)
    }

    @Test
    fun `another app, or another version than it says, is never installed`() {
        offer(42, name = "com.example.other")
        run()
        assertTrue(nudge.updater.refused)
        offer(43, inside = 40)
        run()
        assertEquals(0, sessions.size)
        assertTrue(nudge.updater.refused)
    }

    @Test
    fun `an update doesn't depend on a status it can't read`() {
        fake.status = """{"versions": "new"}"""
        assertFalse(run())
        assertEquals(1, sessions.size)
    }

    @Test
    fun `a build that changed on the way is refused, and not fetched again the same day`() {
        fake.build = fake.build!!.copy(first = "something else".toByteArray())
        repeat(2) { assertFalse(run()) }
        assertTrue(nudge.updater.refused)
        assertEquals(0, sessions.size)
        val paths = generateSequence { fake.server.takeRequest(10, TimeUnit.MILLISECONDS) }.map { it.path!! }
        assertEquals(1, paths.count { it.endsWith("/file") })
    }

    @Test
    fun `a file that was damaged while it waited is not installed`() {
        ActivityScenario.launch(MainActivity::class.java).use { assertTrue(run()) }
        File(app.cacheDir, "updates").listFiles()!!.single().writeText("something")
        assertFalse(run())
        assertEquals(0, sessions.size)
        assertTrue(nudge.updater.refused)
    }

    @Test
    fun `paused, a test copy or nothing connected means no update`() {
        fake.status = fake.status.replace(""""updates": "on"""", """"updates": "paused"""")
        assertFalse(run())
        fake.status = fake.status.replace("paused", "on")
        app.buildNumber = Updater.TEST_COPY
        assertFalse(run())
        app.buildNumber = 41
        nudge.saveSettings(nudge.settings.copy(assistantAddress = ""))
        assertFalse(run())
        assertEquals(0, sessions.size)
    }

    @Test
    fun `when Android wants a tap, a silent notification opens its screen`() {
        val confirm = Intent("android.content.pm.action.CONFIRM_INSTALL").setPackage("com.android.packageinstaller")
        tell(PackageInstaller.STATUS_PENDING_USER_ACTION, confirm)
        assertEquals(Notifications.SILENT_CHANNEL, notice.channelId)
        assertEquals(confirm.action, shadowOf(notice.contentIntent).savedIntent.action)
        assertTrue(notice.contentIntent.isImmutable)
    }

    @Test
    fun `saying no isn't a problem, and Android refusing it is`() {
        run()
        tell(PackageInstaller.STATUS_FAILURE_ABORTED)
        assertFalse(nudge.updater.refused)
        tell(PackageInstaller.STATUS_FAILURE_CONFLICT)
        assertTrue(nudge.updater.refused)
        assertNull(notice)
    }

    @Test
    fun `opening the app looks for an update, then once a day`() {
        ActivityScenario.launch(MainActivity::class.java).use { }
        val work = WorkManager.getInstance(app)
        assertEquals(1, work.getWorkInfosForUniqueWork(Updater.NOW).get().size)
        assertNotNull(work.getWorkInfosForUniqueWork(Updater.DAILY).get().single().periodicityInfo)
    }

    @Test
    fun `an earlier check that's still waiting for its turn doesn't hold up a new one`() {
        fun waiting() = WorkManager.getInstance(app).getWorkInfosForUniqueWork(Updater.NOW).get()
            .single { !it.state.isFinished }.id
        ActivityScenario.launch(MainActivity::class.java).use { }
        val stuck = waiting()
        ActivityScenario.launch(MainActivity::class.java).use { }
        assertEquals("not each time you come back to it", stuck, waiting())
        now += Duration.ofHours(1)
        ActivityScenario.launch(MainActivity::class.java).use { }
        assertNotEquals(stuck, waiting())
    }
}
