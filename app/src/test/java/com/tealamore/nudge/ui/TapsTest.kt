package com.tealamore.nudge.ui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TapsTest {

    private val taps = Taps()
    private val list = "the list"
    private val laundry = "the bar with Start laundry"

    @Test
    fun `a tap counts when nothing has moved`() {
        taps.pressed(at = 5_000)
        assertTrue(taps.wasMeant(list, now = 5_080))
    }

    @Test
    fun `a tap right after a move doesn't count, and a later one does`() {
        taps.moved(list, at = 5_000)
        taps.pressed(at = 5_000)
        assertFalse(taps.wasMeant(list, now = 5_080))
        taps.pressed(at = 5_399)
        assertFalse(taps.wasMeant(list, now = 5_480))
        taps.pressed(at = 5_400)
        assertTrue(taps.wasMeant(list, now = 5_480))
    }

    @Test
    fun `the second half of a double tap doesn't count`() {
        taps.pressed(at = 5_000)
        assertTrue(taps.wasMeant(list, now = 5_060))
        taps.moved(list, at = 5_070)
        taps.pressed(at = 5_200)
        assertFalse(taps.wasMeant(list, now = 5_260))
    }

    @Test
    fun `a press that began before the move counts`() {
        taps.pressed(at = 5_000)
        taps.moved(list, at = 5_050)
        assertTrue(taps.wasMeant(list, now = 5_100))
    }

    @Test
    fun `a button pressed without a touch always counts`() {
        taps.moved(list, at = 5_000)
        taps.pressed(at = 5_100)
        assertTrue(taps.wasMeant(list, now = 5_700))
        taps.moved(list, at = 9_000)
        assertTrue(taps.wasMeant(list, now = 9_010))
    }

    @Test
    fun `a button that stayed where it was always counts`() {
        taps.moved(list, at = 5_000)
        taps.pressed(at = 5_100)
        assertFalse(taps.wasMeant(list, now = 5_160))
        assertTrue(taps.wasMeant(laundry, now = 5_160))
        taps.moved(laundry, at = 9_000)
        taps.pressed(at = 9_100)
        assertFalse(taps.wasMeant(laundry, now = 9_160))
    }
}
