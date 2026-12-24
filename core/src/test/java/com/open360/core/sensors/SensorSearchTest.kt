package com.open360.core.sensors

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SensorSearchTest {

    private val strap = "C4:11:22:33:44:01"
    private val pod = "A0:11:22:33:44:03"

    private fun search() = SensorSearch(apartMs = 30_000L)

    @Test
    fun testTheSearchIsOverOnceEachSensorHasBeenSeen() {
        val search = search()
        assertTrue(search.isOver)
        search.add(strap)
        search.add(pod)
        search.drop(strap)
        assertFalse(strap in search)
        assertTrue(pod in search)
        assertFalse(search.isOver)
        search.drop(pod)
        assertTrue(search.isOver)
    }

    @Test
    fun testASensorAskedForTwiceIsLookedForOnce() {
        val search = search()
        search.add(strap)
        search.add(strap)
        search.drop(strap)
        assertTrue(search.isOver)
    }

    @Test
    fun testDroppingASensorThatIsNotLookedForLeavesTheOthers() {
        val search = search()
        search.add(strap)
        search.drop(pod)
        assertTrue(strap in search)
    }

    @Test
    fun testNoneIsLeftOnceCleared() {
        val search = search()
        search.add(strap)
        search.add(pod)
        search.clear()
        assertTrue(search.isOver)
    }

    @Test
    fun testTheFirstSearchStartsAtOnceAndTheNextOneLater() {
        val search = search()
        assertEquals(0L, search.waitMs(100_000L))
        search.onStart(100_000L)
        assertEquals(30_000L, search.waitMs(100_000L))
        assertEquals(26_000L, search.waitMs(104_000L))
        assertEquals(0L, search.waitMs(130_000L))
        assertEquals(0L, search.waitMs(500_000L))
    }

    @Test
    fun testClearingDoesNotLetTheNextSearchStartEarlier() {
        // Bluetooth off and on again 3 s into a search
        val search = search()
        search.add(strap)
        search.onStart(100_000L)
        search.clear()
        search.add(strap)
        assertEquals(27_000L, search.waitMs(103_000L))
    }

    @Test
    fun testNoMoreThanOneSearchStartsInAnyThirtySeconds() {
        // Asked for all the time, as with Bluetooth switched off and on over and over
        val search = search()
        val starts = (0L..180_000L step 100L).filter { now ->
            (search.waitMs(now) == 0L).also { if (it) search.onStart(now) }
        }
        // Android allows an app five, and the camera is looked for as well
        assertEquals(1, starts.maxOf { from -> starts.count { it in from until from + 30_000L } })
    }
}
