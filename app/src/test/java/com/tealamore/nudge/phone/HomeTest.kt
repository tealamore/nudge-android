package com.tealamore.nudge.phone

import com.tealamore.nudge.assistant.KeyVault
import com.tealamore.nudge.assistant.Sealer
import com.tealamore.nudge.assistant.TestSealer
import com.tealamore.nudge.data.JsonFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.time.Duration
import java.time.Instant
import kotlin.concurrent.thread

/** Home or out, from what Android says about it, and where home is staying put. */
class HomeTest {

    @get:Rule
    val folder = TemporaryFolder()

    private var now = Instant.parse("2026-12-24T01:30:00Z")
    private val fence = FakeFence()
    private var sealer: Sealer = TestSealer()
    private var changes = 0
    private lateinit var home: Home

    @Before
    fun start() {
        home = open()
    }

    private fun open() = Home(
        saved = JsonFile(File(folder.root, "home.json"), HomeState.serializer()) { HomeState() },
        vault = { KeyVault(File(folder.root, "home.place"), sealer) },
        fence = { fence },
        now = { now },
        onChange = { changes++ }
    )

    private val state get() = home.state.value

    private fun pass(minutes: Long) {
        now += Duration.ofMinutes(minutes)
    }

    @Test
    fun `before you set it, nothing is watched or told`() {
        home.check()
        home.checkIfOld()
        home.heard(false)
        assertEquals(HomeState(), state)
        assertNull(home.news)
        assertEquals(0, fence.watched + changes)
    }

    @Test
    fun `setting it means you're home, and from then on Android says`() {
        assertTrue(home.setHere())
        assertEquals(listOf(true, now), listOf(state.atHome, state.since))
        assertEquals(12.345678, fence.last!!.latitude, 0.0)
        pass(30)
        home.heard(true)
        assertEquals("since then, not since it was checked", now - Duration.ofMinutes(30), state.since)
        assertEquals(now, home.news!!.checkedAt)
        pass(10)
        home.heard(false)
        assertTrue(state.isOut)
        assertEquals(now, home.news!!.whereabouts.since)
    }

    @Test
    fun `where home is can't be found in any file or text, only by the watch`() {
        home.setHere()
        home.heard(false)
        folder.root.listFiles()!!.forEach { file ->
            val bytes = String(file.readBytes(), Charsets.ISO_8859_1)
            listOf("12.34", "98.76").forEach { assertFalse("${file.name} holds it", it in bytes) }
        }
        assertFalse("12.3" in "${fence.last} $state ${home.news}")
    }

    @Test
    fun `it stays set after a restart, and is watched again`() {
        home.setHere()
        home.heard(false)
        home = open()
        assertTrue(state.isSet && state.isOut)
        home.check()
        assertEquals(2, fence.watched)
        assertEquals(-98.765432, fence.last!!.longitude, 0.0)
    }

    @Test
    fun `an out is only said again when the phone really is out`() {
        home.setHere()
        pass(60)
        home.heard(false)
        val left = now
        pass(180)
        fence.here = Place(12.355678, -98.765432)   // about a kilometer from there
        home.check()
        assertEquals("since you left, and made sure of just now", listOf(left, now), listOf(state.since, state.checkedAt))
        pass(180)
        fence.here = null
        home.check()
        assertTrue(state.isOut)
        assertEquals("it couldn't tell, so there's nothing new", now - Duration.ofMinutes(180), home.news!!.checkedAt)
        fence.here = Place(12.3475, -98.765432)   // 200 meters, where the watch could say either
        home.check()
        assertTrue(state.isOut)
        fence.here = Place(12.346, -98.765432)
        home.check()   // the phone never said that you came back
        assertEquals(listOf(true, now), listOf(state.atHome, state.since))
    }

    @Test
    fun `it makes do with a place from a while ago, but none from before you left`() {
        fun looksBack(): List<Duration> = fence.asked.also { fence.asked.clear(); home.check() }.toList()
        val now = Duration.ofSeconds(30)
        home.setHere()
        val there = fence.here
        fence.here = null   // it's in the background, and Android doesn't look anew
        fence.recently = there
        pass(60)
        assertEquals(listOf(now, Duration.ofMinutes(10)), looksBack())
        assertEquals("that's as good as looking", this.now, state.checkedAt)
        home.heard(false)
        pass(4)
        assertEquals(listOf(now, Duration.ofMinutes(4)), looksBack())
        home.heard(false)
        this.now -= Duration.ofMinutes(60)   // the phone's clock was put back
        assertEquals("nothing to go by", listOf(Duration.ZERO), looksBack())
        assertTrue(state.isOut)
    }

    @Test
    fun `a watch that says you're home during a look isn't put right by where you were`() {
        home.setHere()
        home.heard(false)
        pass(180)
        fence.recently = Place(13.0, -98.0)   // where you were a few minutes ago
        fence.asked.clear()
        for (found in listOf(null, Place(13.0, -98.0))) {   // the look finds nothing new, or is slower than the watch
            fence.here = found
            fence.whileLooking = {
                fence.whileLooking = {}
                pass(1)
                home.heard(true)
            }
            home.check()
            assertFalse(state.isOut)
            assertEquals("no need to look back", 1, fence.asked.size)
            fence.asked.clear()
            pass(5)
            home.heard(false)
            pass(180)
        }
    }

    @Test
    fun `when the watch only repeats itself, the look counts, but not an older place`() {
        home.setHere()
        val there = fence.here
        home.heard(false)
        pass(180)
        fence.whileLooking = { home.heard(false) }
        fence.here = null
        fence.recently = there
        home.check()
        assertTrue(state.isOut)
        pass(180)
        fence.here = there
        home.check()
        assertFalse(state.isOut)
    }

    @Test
    fun `where the phone is now counts for more than where it was`() {
        home.setHere()
        fence.recently = fence.here
        fence.here = Place(13.0, -98.0)   // the watch missed that you left
        pass(5)
        home.check()
        assertTrue(state.isOut)
    }

    @Test
    fun `how far it is, across the date line too`() {
        assertEquals(1112.0, Place(12.0, 10.0).metersTo(Place(12.01, 10.0)), 1.0)
        assertEquals(556.0, Place(60.0, 10.0).metersTo(Place(60.0, 10.01)), 1.0)
        assertEquals(222.4, Place(0.0, 179.999).metersTo(Place(0.0, -179.999)), 1.0)
    }

    @Test
    fun `you can put a wrong one right, and hear whether the phone agrees`() {
        home.setHere()
        home.heard(false)
        pass(5)
        assertTrue(home.correct())
        assertEquals(listOf(true, now), listOf(state.atHome, state.since))
        home.heard(false)
        fence.here = Place(13.0, -98.0)
        assertFalse(home.correct())
        assertFalse("your word counts", state.isOut)
        fence.here = null
        assertFalse(home.correct())
    }

    @Test
    fun `when you came home stays the same over a restart`() {
        home.setHere()
        home.heard(false)
        pass(120)
        home.heard(true)
        val back = now
        pass(200)
        home = open()
        home.check()
        home.heard(true)
        assertEquals(back, home.news!!.whereabouts.since)
    }

    @Test
    fun `a phone that can't tell where it is sets nothing`() {
        fence.here = null
        assertFalse(home.setHere())
        assertEquals(HomeState(), state)
        fence.here = Place(1.0, 2.0)
        home.setHere()
        fence.here = null
        assertFalse(home.setHere())
        assertTrue("what was set stays", state.isSet)
    }

    @Test
    fun `with the permission gone or location off it doesn't know, until it does again`() {
        home.setHere()
        home.heard(false)
        fence.allowed = false
        home.check()
        assertNull(state.atHome)
        assertFalse(state.isOut)
        fence.allowed = true
        fence.fails = true
        home.check()
        assertNull(state.atHome)
        fence.fails = false
        home.checkIfOld()
        home.heard(false)
        assertTrue(state.isOut)
    }

    @Test
    fun `forgetting it takes the place away, and tells the assistant that it's unknown`() {
        home.setHere()
        home.forget()
        assertNull(fence.last)
        assertFalse(File(folder.root, "home.place").exists())
        assertFalse(state.isSet)
        assertNull(home.news!!.whereabouts.atHome)
        home.heard(true)   // one that was on its way
        assertNull(state.atHome)
    }

    @Test
    fun `forgetting it in the middle of a check leaves no watch behind`() {
        home.setHere()
        val forgetting = thread(start = false) { home.forget() }
        fence.whileWatching = {
            forgetting.start()
            forgetting.join(200)   // it can't be done before the check is
            assertTrue(state.isSet)
        }
        home.check()
        forgetting.join()
        assertNull(fence.last)
        assertFalse(state.isSet)
    }

    @Test
    fun `a place that can't be opened any more has to be set again`() {
        home.setHere()
        sealer = TestSealer()   // another key, like after the phone's lock screen was reset
        home.check()
        assertFalse(state.isSet)
        assertNull(fence.last)
    }

    @Test
    fun `opening the app checks again only after a while`() {
        home.setHere()
        home.checkIfOld()
        assertEquals(1, fence.watched)
        pass(31)
        home.checkIfOld()
        assertEquals(2, fence.watched)
    }
}
