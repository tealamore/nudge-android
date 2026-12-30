package com.tealamore.nudge.phone

import com.tealamore.nudge.contract.Riding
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

/** In a car or not, from what Android says, and what happens when it says nothing. */
class RideTest {

    @get:Rule
    val folder = TemporaryFolder()

    private val start = Instant.parse("2026-12-24T01:30:00Z")
    private var now = start
    private var homeSince: Instant? = null
    private val motion = FakeMotion()
    private var changes = 0
    private lateinit var ride: Ride

    @Before
    fun begin() {
        ride = open()
    }

    private fun open() = Ride(
        saved = JsonFile(File(folder.root, "ride.json"), RideState.serializer()) { RideState() },
        motion = { motion },
        now = { now },
        homeSince = { homeSince },
        onChange = { changes++ }
    )

    private fun pass(minutes: Long) {
        now += Duration.ofMinutes(minutes)
    }

    @Test
    fun `until you turn it on, nothing is watched, told or held`() {
        ride.check()
        ride.checkIfLost()
        ride.heard(true, now)
        ride.tick()
        assertEquals(RideState(), ride.state.value)
        assertNull(ride.news)
        assertFalse(ride.holds("q1"))
        assertEquals(0, motion.watched + changes)
    }

    @Test
    fun `in and out`() {
        assertTrue(ride.turnOn())
        assertNull("nothing to tell yet", ride.news)
        ride.heard(true, now)
        assertEquals(Riding(true, start), ride.news)
        pass(30)
        assertTrue(ride.isRiding)
        ride.heard(false, now)
        assertFalse(ride.isRiding)
        assertEquals(Riding(false, now), ride.news)
    }

    @Test
    fun `without the permission, or when Google can't, it stays off`() {
        motion.allowed = false
        assertFalse(ride.turnOn())
        motion.allowed = true
        motion.fails = true
        assertFalse(ride.turnOn())
        assertFalse(ride.state.value.isOn)
    }

    @Test
    fun `a ride counts from when it began, not from when Android noticed`() {
        ride.turnOn()
        ride.heard(true, now - Duration.ofMinutes(3))
        assertEquals(start - Duration.ofMinutes(3), ride.news!!.since)
        ride.heard(true, now)
        assertEquals("the same ride", start - Duration.ofMinutes(3), ride.news!!.since)
    }

    @Test
    fun `old news changes nothing`() {
        ride.turnOn()
        ride.heard(true, now)
        pass(20)
        ride.stopped()
        ride.heard(true, now - Duration.ofMinutes(5))
        assertFalse("you said so after that", ride.isRiding)
        pass(300)
        ride.heard(true, now - Duration.ofMinutes(241))
        assertFalse("that one is over", ride.state.value.riding)
        ride.heard(true, now)
        assertTrue(ride.isRiding)
        ride.heard(false, now - Duration.ofMinutes(30))
        assertTrue("getting out of the last car", ride.isRiding)
    }

    @Test
    fun `when Android never says that you got out, it's over after 4 hours`() {
        ride.turnOn()
        ride.heard(true, now)
        pass(239)
        ride.tick()
        assertTrue(ride.state.value.riding)
        pass(1)
        assertFalse(ride.isRiding)
        ride.tick()
        assertEquals(Riding(false, now), ride.news)
        pass(60)
        ride.tick()
        assertEquals("told once", now - Duration.ofMinutes(60), ride.news!!.since)
    }

    @Test
    fun `or once you've been home for 10 minutes`() {
        ride.turnOn()
        homeSince = now - Duration.ofHours(12)
        ride.heard(true, now)
        pass(20)
        assertTrue("you left from there", ride.isRiding)
        homeSince = null
        assertTrue(ride.isRiding)
        homeSince = now
        pass(9)
        assertTrue("it may still be moving", ride.isRiding)
        homeSince = null
        pass(5)
        assertTrue("you only drove past", ride.isRiding)
        homeSince = now
        pass(10)
        assertFalse(ride.isRiding)
        ride.tick()
        assertEquals(now, ride.news!!.since)
    }

    @Test
    fun `it goes on after a restart, and what was held is still held`() {
        ride.turnOn()
        ride.heard(true, now)
        assertTrue(ride.holds("q1"))
        ride = open()
        assertTrue(ride.isRiding)
        assertTrue(ride.holds("q2"))
        ride.heard(false, now)
        assertFalse(ride.holds("q3"))
        assertEquals(setOf("q1", "q2"), ride.takeHeld())
        assertEquals(emptySet<String>(), ride.takeHeld())
    }

    @Test
    fun `the watch is renewed now and then, but never during a ride`() {
        ride.turnOn()
        ride.check()
        assertEquals(2, motion.watched)
        ride.heard(true, now)
        ride.check()
        assertEquals(2, motion.watched)
        pass(240)
        ride.check()
        assertEquals("a ride whose time is up doesn't count", 3, motion.watched)
    }

    @Test
    fun `opening the app only renews a watch that was lost`() {
        ride.turnOn()
        ride.checkIfLost()
        assertEquals(1, motion.watched)
        motion.allowed = false
        ride.checkIfLost()
        assertFalse(ride.state.value.watched)
        motion.allowed = true
        ride.checkIfLost()
        assertTrue(ride.state.value.watched)
        assertEquals(2, motion.watched)
    }

    @Test
    fun `turning it off on the way ends the ride`() {
        ride.turnOn()
        ride.heard(true, now)
        ride.holds("q1")
        pass(5)
        ride.turnOff()
        assertFalse(motion.watching || ride.isRiding || ride.state.value.isOn)
        assertEquals(Riding(false, now), ride.news)
        assertEquals(setOf("q1"), ride.takeHeld())
        ride.heard(true, now)
        assertFalse("one that was on its way", ride.isRiding)
    }
}
