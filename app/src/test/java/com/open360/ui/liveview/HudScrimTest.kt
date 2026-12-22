package com.open360.ui.liveview

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HudScrimTest {

    private val solid = 40f
    private val fade = 52f
    private fun alpha(fromEdge: Int) = hudScrimAlpha(fromEdge.toFloat(), solid, fade)

    @Test
    fun neverRisesOnTheWayInFromTheEdge() {
        for (d in 1..92) assertTrue("at $d", alpha(d) <= alpha(d - 1))
    }

    @Test
    fun staysDarkEnoughAcrossTheBarAndEndsAtNothing() {
        for (d in 0..40) assertTrue("at $d", alpha(d) >= 0.63f)
        assertEquals(0f, alpha(92), 0f)
    }

    /** A bar no taller than its own fade, as on a first measure, is all fade. */
    @Test
    fun aBarWithNoSolidPartStillFades() {
        assertEquals(0.63f, hudScrimAlpha(0f, 0f, fade), 0f)
        assertEquals(0f, hudScrimAlpha(fade, 0f, fade), 0f)
    }
}
