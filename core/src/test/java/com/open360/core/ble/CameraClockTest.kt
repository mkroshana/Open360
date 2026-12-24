package com.open360.core.ble

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CameraClockTest {

    private val base = 1_792_180_000_000L

    /** Option 12 as a camera whose clip clock is [offsetMs] ahead of the times given would answer. */
    private fun reading(askedMs: Long, answeredMs: Long, offsetMs: Long): CameraClock.Reading {
        val handled = (askedMs + answeredMs) / 2
        val seconds = Math.floorDiv(handled + offsetMs - CameraClock.READING_BEHIND_CLIP_CLOCK_MS, 1000L)
        return CameraClock.Reading(askedMs, answeredMs, seconds)
    }

    @Test
    fun readingsAcrossTicksPinTheOffset() {
        // As polled: one request every 150 ms for 3.5 s, each answered 100 ms later
        for (offset in listOf(3110L, -9890L, 110L, 6080L)) {
            val readings = (0 until 24).map { reading(base + it * 150L, base + it * 150L + 100, offset) }
            val measured = CameraClock.offset(readings)!!
            assertTrue("$offset in ${measured.lowMs}..${measured.highMs}", offset >= measured.lowMs && offset < measured.highMs)
            assertTrue(measured.uncertaintyMs <= 75)
        }
    }

    @Test
    fun readingsTimedOnThePhonesRunningClockGiveWhatTheCamerasReadAtItsStart() {
        // The phone has been up for five hours, and has no GPS fix
        val up = 5 * 3_600_000L
        val measured = CameraClock.offset((0 until 24).map { reading(up + it * 150L, up + it * 150L + 100, base) })!!
        assertTrue("$base in ${measured.lowMs}..${measured.highMs}", base >= measured.lowMs && base < measured.highMs)
        assertTrue(measured.uncertaintyMs <= 75)
    }

    @Test
    fun oneReadingOnlyBoundsTheOffsetToASecond() {
        val measured = CameraClock.offset(listOf(reading(base, base + 100, 3110L)))!!
        assertTrue(measured.highMs - measured.lowMs in 900..1100)
    }

    @Test
    fun noReadingsOrDisagreeingOnesGiveNothing() {
        assertNull(CameraClock.offset(emptyList()))
        val a = reading(base, base + 100, 3110L)
        val b = reading(base + 150, base + 250, 7110L)
        assertNull(CameraClock.offset(listOf(a, b)))
    }

    @Test
    fun aSetLandsWithinHalfASecondOfGpsTime() {
        // A clock 3.11 s fast ticks at x.890 s of GPS time. It is set halfway between ticks,
        // with the second whose start is nearest its last tick, and so lands 0.11 s fast.
        val set = CameraClock.planSet(base + 123, 3110L, 300L)
        assertEquals(base + 1390, set.handleAtUtcMs)
        assertEquals(1_792_180_001L, set.utcSeconds)
        assertEquals(110L, set.expectedOffsetMs)

        // Whatever the offset and the moment, the plan is halfway between ticks, at least the
        // lead away, and lands within half a second
        for (offset in listOf(-9890L, -500L, 0L, 499L, 4110L, 6080L)) {
            for (now in listOf(base, base + 1, base + 499, base + 999)) {
                val plan = CameraClock.planSet(now, offset, 300L)
                assertTrue(plan.handleAtUtcMs >= now + 300 && plan.handleAtUtcMs < now + 1300)
                assertEquals(500L, Math.floorMod(plan.handleAtUtcMs + offset, 1000L))
                assertTrue(plan.expectedOffsetMs in -500L..500L)
                assertEquals(plan.expectedOffsetMs, plan.utcSeconds * 1000 - (plan.handleAtUtcMs - 500))
            }
        }
    }

    @Test
    fun stampsAllowForWhenTheClockIsRead() {
        // Video reads the clock about 0.85 s before the first frame, Slow Motion 0.3 s, PRO Video
        // and the rest 0.2 s
        fun stamp(captureState: Int?) = RecordStamps(base, captureState) { error("no time needed") }.of(5_000) - base
        assertEquals(4_150L, stamp(captureState = 1))
        assertEquals(4_700L, stamp(captureState = 7))
        assertEquals(4_800L, stamp(captureState = 17))
        assertEquals(4_800L, stamp(captureState = null))
    }

    @Test
    fun aFirstFixDuringTheRecordingLeavesTheStampsAsTheyAre() {
        // The phone's own time, 3 s ahead, until a fix 15 s in shows GPS time
        val timeAt = { moment: Long -> base + moment + if (moment < 15_000) 3_000 else 0 }
        val moments = (0L..30_000L step 100).toList()
        val stamps = RecordStamps(base + 110, captureState = 17, timeAt)
        assertEquals(moments.map { base + 110 - 200 + it }, moments.map(stamps::of))

        // With the camera's clock not read there is only that time to go by
        val unread = RecordStamps(null, captureState = 17, timeAt)
        assertEquals(base + 3_000 - 200, unread.of(0))
        assertEquals(base + 30_000 - 200, unread.of(30_000))
    }
}
