package com.open360.ui.camera

import org.junit.Assert.assertEquals
import org.junit.Test

class ModeRowScrollTargetTest {
    // A 1000 px row whose chips run to 2200 px, so it scrolls up to 1200
    private fun target(chipStart: Int, chipWidth: Int = 300, viewportWidth: Int = 1000, maxScroll: Int = 1200) =
        modeRowScrollTarget(chipStart, chipWidth, viewportWidth, maxScroll)

    @Test
    fun `a chip in the middle of the content is centred`() {
        assertEquals(550, target(chipStart = 900))
    }

    @Test
    fun `a chip near either end stops at that end`() {
        assertEquals(0, target(chipStart = 0))
        assertEquals(0, target(chipStart = 320))
        assertEquals(1200, target(chipStart = 1600))
        assertEquals(1200, target(chipStart = 1900))
    }

    @Test
    fun `a row that fits does not scroll`() {
        assertEquals(0, target(chipStart = 600, maxScroll = 0))
    }

    @Test
    fun `a chip wider than the row is centred on its middle`() {
        assertEquals(700, target(chipStart = 600, chipWidth = 1200))
    }

    @Test
    fun `unknown sizes do not scroll`() {
        assertEquals(0, target(chipStart = 900, chipWidth = 0))
        assertEquals(0, target(chipStart = 900, viewportWidth = 0))
        // ScrollState reports Int.MAX_VALUE before the first layout
        assertEquals(0, target(chipStart = 0, chipWidth = 0, viewportWidth = 0, maxScroll = Int.MAX_VALUE))
    }
}
