package com.tealamore.nudge.assistant

import com.tealamore.nudge.breaks.BreakSession
import com.tealamore.nudge.breaks.BreakState
import com.tealamore.nudge.contract.Alert
import com.tealamore.nudge.contract.PartVersion
import com.tealamore.nudge.contract.Question
import com.tealamore.nudge.contract.Session
import com.tealamore.nudge.contract.SettingsRequest
import com.tealamore.nudge.contract.Update
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.time.Duration
import java.time.Instant

/** Which builds the app takes from the assistant, when, and that it gets exactly what was offered. */
class UpdateTest {

    @get:Rule
    val folder = TemporaryFolder()

    private val fake = FakeAssistant()
    private val client = AssistantClient(AssistantClient.http(), fake.server.url("/"), fake.key)
    private val now = Instant.parse("2026-12-24T01:30:00Z")
    private val bytes = ByteArray(300_000) { (it * 31).toByte() }
    private val to by lazy { File(folder.root, "42.apk") }

    @After
    fun close() = fake.close()

    private fun offered() = Offer.of(client.update(have = 41), have = 41)

    @Test
    fun `a newer build arrives whole`() {
        fake.offer(42, bytes)
        client.download(offered()!!, to)
        assertArrayEquals(bytes, to.readBytes())
        assertEquals("/v1/updates/app?have=41", fake.server.takeRequest().path)
        assertEquals("Bearer ${fake.key}", fake.server.takeRequest().getHeader("Authorization"))
        assertEquals(listOf("42.apk"), folder.root.list()!!.toList())
    }

    @Test
    fun `nothing newer, the same or an older build is no offer`() {
        assertNull(offered())
        fake.offer(41, bytes)
        assertNull(offered())
        fake.offer(40, bytes)
        assertNull(offered())
    }

    @Test
    fun `an offer that makes no sense is no offer`() {
        val good = Update(42, "a".repeat(64), 10)
        assertNotNull(Offer.of(good, 41))
        listOf(
            good.copy(sha256 = null), good.copy(sha256 = "../../x"), good.copy(size = null),
            good.copy(size = 0), good.copy(size = Long.MAX_VALUE)
        ).forEach { assertNull(it.toString(), Offer.of(it, 41)) }
    }

    @Test
    fun `a build that isn't what was offered is never kept`() {
        fake.offer(42, bytes) { it.copy(sha256 = "0".repeat(64)) }
        assertThrows(WrongBuild::class.java) { client.download(offered()!!, to) }
        fake.offer(42, bytes) { it.copy(size = bytes.size - 1L) }
        assertThrows(WrongBuild::class.java) { client.download(offered()!!, to) }
        fake.offer(42, bytes) { it.copy(size = bytes.size + 1L) }
        assertThrows(WrongBuild::class.java) { client.download(offered()!!, to) }
        assertEquals(0, folder.root.list()!!.size)
    }

    @Test
    fun `a download that breaks off leaves nothing, and the next one works`() {
        fake.offer(42, bytes)
        val offer = offered()!!
        fake.loseNextReply = true
        assertThrows(Unreachable::class.java) { client.download(offer, to) }
        assertEquals(0, folder.root.list()!!.size)
        client.download(offer, to)
        assertTrue(to.exists())
    }

    @Test
    fun `an assistant that can't hand out updates says no`() {
        fake.hasTaskCalls = false
        assertThrows(Rejected::class.java) { client.update(41) }
    }

    @Test
    fun `reads the versions and pauses updates`() {
        val before = client.status()
        assertEquals("on", before.updates)
        assertEquals(PartVersion("assistant", version = 40), before.versions.first())
        assertEquals(listOf("laptop", "main"), before.versions.filter { it.part == "watcher" }.map { it.device })
        assertEquals("paused", client.change(SettingsRequest(updates = "paused")).updates)
        assertEquals("""{"updates":"paused"}""", fake.controls.last().second)
    }

    @Test
    fun `never while it rings, or within 15 minutes of a ring`() {
        val ring = Question("q", "time_up", alert = Alert.RING, text = "Pause")
        fun rings(minutes: Long) = BreakState(session = BreakSession("s", now, ringAt = now + Duration.ofMinutes(minutes)))
        assertTrue(UpdateRules.isQuiet(BreakState(), AssistantState(), now))
        assertTrue(UpdateRules.isQuiet(rings(16), AssistantState(), now))
        assertFalse(UpdateRules.isQuiet(rings(14), AssistantState(), now))
        assertFalse(UpdateRules.isQuiet(BreakState(question = ring), AssistantState(), now))
        assertFalse(UpdateRules.isQuiet(BreakState(), AssistantState(questions = listOf(ring)), now))
        val game = Session("s", "game", "playing", ringAt = now + Duration.ofMinutes(5))
        assertFalse(UpdateRules.isQuiet(BreakState(), AssistantState(session = game), now))
        val question = ring.copy(alert = Alert.NORMAL)
        assertTrue(UpdateRules.isQuiet(BreakState(), AssistantState(questions = listOf(question)), now))
    }

    @Test
    fun `it looks at most once an hour, and tries a version once a day`() {
        val state = UpdateState(checkedAt = now, tried = 42, triedAt = now)
        assertFalse(UpdateRules.mayCheck(state, now + Duration.ofMinutes(59)))
        assertTrue(UpdateRules.mayCheck(state, now + Duration.ofMinutes(60)))
        assertFalse(UpdateRules.mayTry(state, 42, now + Duration.ofHours(22)))
        assertTrue(UpdateRules.mayTry(state, 42, now + Duration.ofHours(24)))
        assertTrue(UpdateRules.mayTry(state, 43, now))
        assertTrue("the clock was set back", UpdateRules.mayTry(state, 42, now - Duration.ofDays(1)))
    }
}
