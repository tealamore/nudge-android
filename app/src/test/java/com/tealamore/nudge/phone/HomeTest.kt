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
